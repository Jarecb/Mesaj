# Mesaj Mama

`mesaj-mama` is the backend service for Mesaj. It accepts TLS clients, authenticates usernames, tracks active sessions, serves the registered user directory, and accepts messages into MongoDB before publishing them to Kafka.

Mama currently implements the server-side foundation and Stage 5 message acceptance/outbox publishing. Live MongoDB/Kafka integration checks passed for user login/directory lookup, concurrent message sequencing, duplicate handling, recipient-keyed publishing, and outbox state. The Compose Mama container starts healthy, accepts a live TLS login, and MongoDB/Kafka data persisted across container restarts. Recipient delivery, delivery acknowledgments, read receipts, and the Copil network client remain unimplemented.

## What it does

Mama currently:

1. Accepts TLS socket connections and handles each connection on a Java 25 virtual thread.
2. Reads and writes length-prefixed JSON packets using the shared `mesaj-common` codec.
3. Authenticates clients, tracks multiple sessions per permanent user UUID, and serves the registered-user directory.
4. Persists authenticated `SEND_MSG` packets in MongoDB with a server-assigned conversation sequence number.
5. Acknowledges a sender with `MESSAGE_RECEIVED` after MongoDB stores the message, then publishes pending outbox records to Kafka asynchronously.

## Startup and configuration

`MamaApplication` loads these environment variables:

| Variable | Required | Default | Purpose |
| --- | --- | --- | --- |
| `MAMA_PORT` | No | `9090` | TLS listener port |
| `MONGODB_URI` | Yes | — | MongoDB connection URI |
| `MAMA_TLS_KEYSTORE_PATH` | Yes | — | Path to the PKCS12 TLS keystore |
| `MAMA_TLS_KEYSTORE_PASSWORD` | Yes | — | Keystore password |
| `KAFKA_BOOTSTRAP_SERVERS` | No | `localhost:9092` | Kafka bootstrap servers |
| `KAFKA_MESSAGES_TOPIC` | No | `mesaj.messages` | Topic for accepted messages |

The application creates the TLS context, MongoDB user and message repositories, Kafka publisher, outbox worker, and TLS socket server. In Docker Compose, Mama uses `kafka:29092` and the configured MongoDB URI. See [Local Infrastructure](../docs/infrastructure.md) for local setup.

## Login and session tracking

On each connection, `ClientConnectionHandler` reads framed protocol packets and dispatches them to packet handlers:

1. The client sends `LOGIN` with a username.
2. `AuthService` resolves or creates a MongoDB user. A user's permanent UUID is reused, and each login receives a fresh session UUID.
3. Mama registers the session and returns `LOGIN_SUCCESS` containing both UUIDs.
4. An authenticated client can send `GET_USERS`; Mama returns all registered username-to-permanent-UUID mappings, including offline users.

`SessionRegistry` maps each permanent user UUID to its active session UUIDs and sessions. Disconnect cleanup unregisters only the closed session.

## Message acceptance and Kafka outbox

An authenticated client can send `SEND_MSG`. Mama derives the sender identity from the authenticated session rather than trusting a sender UUID in the packet. `MongoMessageRepository` assigns a monotonic sequence number for the conversation and stores the message with a `PENDING` outbox status in the same MongoDB document. Repeated message IDs with matching content return the existing stored message; reusing an ID with different content is rejected.

After MongoDB persistence succeeds, Mama responds to the sender with `MESSAGE_RECEIVED` and the assigned sequence number. Kafka publishing is handled separately by `OutboxWorker`: it scans up to 100 pending records about once per second, publishes each record using the recipient permanent UUID as its Kafka key, and marks it `PUBLISHED` only after broker acknowledgment. Failed records are logged and left pending for retry.

This is server acceptance and broker publishing, not recipient delivery. No Kafka consumer, offline batch delivery, `ACK_BATCH` handling, delivered status, or read-receipt flow is implemented yet.

## Wire protocol and implemented packets

Each packet consists of a 4-byte big-endian payload length followed by a UTF-8 JSON `ProtocolMessage`. Shared packet records and framing code are in `mesaj-common`.

The protocol defines:

- `LOGIN` and `LOGIN_SUCCESS`
- `GET_USERS` and `USER_LIST`
- `SEND_MSG` and `MESSAGE_RECEIVED`
- `BATCH_DELIVERY` and `ACK_BATCH`
- `READ_RECEIPT_UPDATE`

Mama currently handles login, directory requests, and message acceptance. The remaining packet types are defined by the shared protocol but do not yet have delivery or read-state behavior in Mama.

## Key files

- `MamaApplication.java` — application wiring and service lifecycle
- `server/TlsSocketServer.java` — TLS accept loop and virtual-thread dispatch
- `server/ClientConnectionHandler.java` — packet loop, login, and dispatch
- `server/SendMessageHandler.java` — authenticated message acceptance and acknowledgment
- `auth/AuthService.java` and `auth/MongoUserRepository.java` — identity and user directory
- `message/MongoMessageRepository.java` — durable messages and pending outbox records
- `message/MongoSequenceGenerator.java` — per-conversation sequence allocation
- `message/OutboxWorker.java` and `message/KafkaMessagePublisher.java` — Kafka publishing and retry
- `session/SessionRegistry.java` — active per-user sessions

## Current implementation limits

Stage 3 and the Mama module meet 100% line and branch coverage, enforced by the Maven `verify` gate. Stage 5 unit tests now verify that persistence failure produces no acknowledgment and that pending outbox messages retry after worker recreation. The opt-in MongoDB/Kafka integration test also exercises a failed publish followed by successful retry after worker recreation; that new live path is awaiting execution. Prior checks verified persistence across container restarts and a 2,000-client TLS login test. Message delivery to clients and delivery/read state are future work. Copil has a basic console login, but its background network client and graphical application are not implemented. See the [build plan](../docs/mesaj_build_plan.md) for stage status and acceptance gaps.
