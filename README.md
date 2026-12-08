# Mesaj

Mesaj is a Java desktop messaging project in development. Its planned architecture pairs **Mama**, a backend server, with **Copil**, a desktop client. The shared `mesaj-common` module contains the wire protocol and framing code used by both.

> **Development status (2026-12-08):** Stages 1–3 are complete; Stages 4–5 remain partial; Stage 6 is implemented. Mama meets its 100% module line and branch coverage criterion, and prior checks verified its healthy Compose container, live TLS login, and MongoDB/Kafka persistence across restarts. Stage 5 unit tests cover persistence failure and outbox retry after worker recreation. Stage 6 adds the Copil virtual-thread TLS network client, outbound queue, and packet event bus; its 100% disconnect/error branch coverage is still outstanding. Copil profile, lock, and TLS login tests include corrupt-data and failed-login cases, but the Copil module remains below its 100% coverage acceptance criterion. Stages 7–10 are not implemented, so this is not yet a usable end-to-end messaging application.

## Project modules

| Module | Purpose | Status |
| --- | --- | --- |
| `mesaj-common` | Shared protocol records and binary frame codec | Complete; all lines and branches covered, with framing and protocol validation tests |
| Infrastructure | Docker Compose for MongoDB, Kafka, and Mama | Complete; all containers reached healthy status, TLS login succeeded, and MongoDB/Kafka data survived container restarts |
| `mesaj-mama` | Backend server, authentication, persistence, and routing | Stages 3 complete and 5 partial; 100% module line/branch coverage, TLS/auth, session tracking, message persistence, sequencing, and Kafka publishing implemented; prior live pipeline and 2,000 concurrent TLS logins verified. Updated pipeline failure/restart test awaits live execution. Recipient delivery remains future work |
| `mesaj-copil` | Desktop client, local profiles, and messaging UI | Partial; profile persistence, per-user locking, virtual-thread TLS networking, outbound packet queue, packet event bus, and console TLS login are implemented; local message storage and UI remain future work |

The [product requirements](docs/Mesaj_PRD.md) describe the target system. The [build plan](docs/mesaj_build_plan.md) tracks stage and ticket status.

## Technology

- Java 25
- Maven multi-module build
- Jackson for JSON protocol messages
- JUnit 5 and AssertJ for tests
- JaCoCo for code coverage
- Stage 2 infrastructure: Docker Compose for MongoDB and Kafka, plus the Mama container; health, TLS login, and MongoDB/Kafka volume persistence across container restarts verified
- Remaining: Kafka batch delivery and acknowledgments, read receipts, Copil local message storage, and JavaFX UI

## Build and test

Install a JDK 25 and Maven, then run commands from the repository root.

JaCoCo 0.8.16 is configured and supports Java 25 class files. Run all unit tests with:

```shell
mvn clean test
```

The Copil module and its shared dependency tests were verified with:

```shell
mvn --batch-mode --no-transfer-progress -pl mesaj-copil -am test
```

The Stage 3 module and its shared dependency were verified with:

```shell
mvn --batch-mode --no-transfer-progress -pl mesaj-mama -am verify
```

`mvn clean verify` passes, including the shared and Mama modules' 100% line/branch JaCoCo gates and the Maven PMD cognitive-complexity check (methods must stay below 10). Prior Compose checks verified healthy services, live TLS login, and MongoDB/Kafka persistence across restarts. Mama's Stage 5 unit tests now cover persistence failure and outbox retry after worker recreation. Its live integration test is opt-in and requires `MESAJ_TEST_MONGODB_URI`, `MESAJ_TEST_KAFKA_BOOTSTRAP_SERVERS`, and `MESAJ_TEST_KAFKA_TOPIC`; it is skipped in the regular build when those variables are absent. The updated live test covers failed Kafka publication remaining pending and succeeding after worker recreation, but that path has not been run here. Copil's integration/unit tests now cover additional profile corruption, invalid connection, and failed login cleanup paths; Copil module coverage remains below 100%.

## Local infrastructure

Docker Compose provides local MongoDB and Kafka services; Mama is available through the optional `mama` profile. Copy `.env.example` to `.env`, set unique local MongoDB credentials and a keystore password there, then create the PKCS12 TLS keystore at the configured path:

```powershell
Copy-Item .env.example .env
# Set local values in .env. Use the same keystore password in keytool and MAMA_TLS_KEYSTORE_PASSWORD.
New-Item -ItemType Directory -Force .secrets
keytool -genkeypair -alias mama -keyalg RSA -keysize 3072 -storetype PKCS12 `
  -keystore .secrets/mama-keystore.p12 -storepass YOUR_LOCAL_KEYSTORE_PASSWORD `
  -keypass YOUR_LOCAL_KEYSTORE_PASSWORD -dname "CN=localhost" `
  -ext "SAN=dns:localhost,ip:127.0.0.1" -validity 365 -noprompt
# Start MongoDB and Kafka:
docker compose up -d
# To also start Mama:
docker compose --profile mama up --build -d
docker compose --profile mama ps
```

`.env` and `/.secrets/` are ignored by Git; `.env.example` contains placeholders, not usable credentials. Mama requires the PKCS12 keystore and only accepts TLS connections; configure client trust for the certificate before connecting. These development settings are not production-ready: Kafka has no authentication or TLS, and the sample MongoDB account is a local root account. Never commit real credentials. See [Local Infrastructure](docs/infrastructure.md) for setup and verified restart-persistence checks.

## Wire protocol

Packets use a four-byte big-endian payload length followed by a UTF-8 JSON `ProtocolMessage`. The decoder rejects empty and oversized frames; the current maximum frame size is 10 MiB.

Supported packet types:

- `LOGIN` and `LOGIN_SUCCESS`
- `GET_USERS` and `USER_LIST`
- `SEND_MSG` and `MESSAGE_RECEIVED`
- `BATCH_DELIVERY` and `ACK_BATCH`
- `READ_RECEIPT_UPDATE`

The shared packet records and frame codec, with their contract tests, are in `mesaj-common`. Mama handles `LOGIN`, `GET_USERS`, and `SEND_MSG`: login reuses a user's permanent UUID and issues a fresh session UUID; authenticated clients can request all registered users and submit messages. A sender receives `MESSAGE_RECEIVED` only after MongoDB stores the message and its pending outbox state. The background outbox worker publishes to Kafka using the recipient UUID as key, and retries records not marked published. Active TLS connections are tracked per permanent user UUID. Copil uses a virtual-thread TLS reader/writer, thread-safe outbound queue, and asynchronous packet event bus for network I/O. Recipient delivery, acknowledgments, read receipts, local message storage, and the JavaFX UI remain unimplemented.
