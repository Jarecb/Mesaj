# Mesaj Mama

`mesaj-mama` is the backend service for Mesaj. It accepts TLS clients, authenticates usernames, tracks active sessions, serves the registered user directory, and accepts messages into MongoDB before publishing them to Kafka.

Mama implements the server-side foundation, Stage 5 message acceptance/outbox publishing, and Stage 7's MongoDB-backed delivery and read-receipt flow. The Mama 100% line/branch coverage and PMD gates pass; Stage 7 remains partial pending a live MongoDB/Kafka integration run. MongoDB is authoritative for recipient delivery and durable ACK state; Kafka is the asynchronous producer/outbox path, with no consumer offsets. The coordinator currently assumes one Mama process. Existing infrastructure checks cover login/directory lookup, concurrent message sequencing, duplicate handling, recipient-keyed publishing, and outbox state. The Compose Mama container starts healthy, accepts a live TLS login, and MongoDB/Kafka data persisted across container restarts.

## What it does

Mama currently:

1. Accepts TLS socket connections and handles each connection on a Java 25 virtual thread.
2. Reads and writes length-prefixed JSON packets using the shared `mesaj-common` codec.
3. Authenticates clients, tracks multiple sessions per permanent user UUID, and serves the registered-user directory.
4. Persists authenticated `SEND_MSG` packets in MongoDB with a server-assigned conversation sequence number.
5. Acknowledges a sender with `MESSAGE_RECEIVED` after MongoDB stores the message, then publishes pending outbox records to Kafka asynchronously.
6. On login, assigns active recipient sessions to a persisted delivery cohort and sends ordered `BATCH_DELIVERY` packets containing complete message payloads and ordering metadata.
7. Persists each session's ACK in MongoDB, marks a message delivered only after the cohort has acknowledged it, and sends/retries `MESSAGE_DELIVERED` confirmations to the sender.
8. Validates read receipts against stored sender/recipient membership, persists read state in MongoDB, and broadcasts `READ_RECEIPT_UPDATE` to the reader's other sessions and the conversation partner's sessions.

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

The MongoDB `delivery` fields are independent of `outbox.status`: the outbox worker may mark Kafka publication `PUBLISHED` without completing recipient delivery. Delivery stores a pending/delivered status, the session cohort, acknowledged session UUIDs, timestamps, and pending/sent sender-confirmation state. A disconnect clears a pending cohort so the next login can form a fresh cohort and redeliver. If a sender is offline, its persisted delivery confirmation is retried at login. Kafka consumer offsets are deliberately not part of this design.

The delivery coordinator is synchronized only within one Mama JVM, and the active-session registry is process-local; running multiple Mama instances concurrently is not supported. The live MongoDB/Kafka integration test is opt-in and has not yet been run in this environment. Copil does not yet process/store batches or send ACKs, so full client-to-client acceptance remains future work in Stages 8–10.

## Wire protocol and implemented packets

Each packet consists of a 4-byte big-endian payload length followed by a UTF-8 JSON `ProtocolMessage`. Shared packet records and framing code are in `mesaj-common`.

The protocol defines:

- `LOGIN` and `LOGIN_SUCCESS`
- `GET_USERS` and `USER_LIST`
- `SEND_MSG` and `MESSAGE_RECEIVED`
- `BATCH_DELIVERY` and `ACK_BATCH`
- `MESSAGE_DELIVERED`
- `READ_RECEIPT_UPDATE`

`BATCH_DELIVERY` carries ordered message IDs and full message payloads, including conversation sequence numbers. Authenticated `ACK_BATCH` packets are recorded against the persisted delivery cohort. Once every session in that cohort acknowledges a message, Mama sends `MESSAGE_DELIVERED` to the sender. `READ_RECEIPT_UPDATE` persists and synchronizes read state. These server paths have unit coverage, but still need the opt-in live MongoDB/Kafka test; Copil-side processing is deferred to later stages.

## Key files

- `MamaApplication.java` — application wiring and service lifecycle
- `server/TlsSocketServer.java` — TLS accept loop and virtual-thread dispatch
- `server/ClientConnectionHandler.java` — packet loop, login, and dispatch
- `server/SendMessageHandler.java` — authenticated message acceptance and acknowledgment
- `auth/AuthService.java` and `auth/MongoUserRepository.java` — identity and user directory
- `message/MongoMessageRepository.java` — durable messages, Kafka outbox, recipient delivery, ACK, confirmation, and read state
- `message/OfflineDeliveryCoordinator.java` — login batch delivery, cohort ACK handling, and sender confirmation retry
- `message/ReadReceiptService.java` — read-state authorization, persistence, and broadcasts
- `message/MongoSequenceGenerator.java` — per-conversation sequence allocation
- `message/OutboxWorker.java` and `message/KafkaMessagePublisher.java` — Kafka publishing and retry
- `session/SessionRegistry.java` — active per-user sessions

## Current implementation limits

Stage 7 is implemented on the Mama side, with repository/coordinator/handler tests for durable cohorts, ACK completion, sender confirmation retries, read authorization, persistence, and broadcast. Mama's 100% line/branch coverage and PMD gates pass. The opt-in Stage 7 live MongoDB/Kafka integration test has not been run against live services. Multi-Mama coordination is not provided. Prior checks verified persistence across container restarts and a 2,000-client TLS login test. Copil has a basic console login and generic background network client, but no local message store or graphical application. See the [build plan](../docs/mesaj_build_plan.md) for stage status and acceptance gaps.
