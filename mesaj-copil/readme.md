# Mesaj Copil

`mesaj-copil` is the client module for Mesaj. Stage 4 provides local profile storage and per-username process locking. Stage 6 adds `MesajNetworkClient`, with a virtual-thread reader, virtual-thread writer, thread-safe outbound queue, and `PacketEventBus` callbacks for protocol packets, network errors, and disconnects. `CopilApplication` uses this network client for its TLS login and holds the profile lock until the client closes.

## Stage 4: local profiles

`Profile` stores a username, permanent user UUID, and session UUID. `ProfileRepository` persists these records under the current user's home directory:

- `~/.mesaj/profiles.json` — saved profiles
- `~/.mesaj/profiles.lock` — coordinates profile writes across Copil processes

Use the no-argument repository to use the default directory, or pass a directory to its constructor for tests or an alternate location:

```text
ProfileRepository profiles = new ProfileRepository();
profiles.save(new Profile("alex", permanentUuid, sessionUuid));

Optional<Profile> savedProfile = profiles.findByUsername("alex");
List<Profile> allProfiles = profiles.listProfiles();
```

Saving a profile for an existing username updates its UUID values, which allows the session UUID to be refreshed after login. Writes are serialized across processes and replace the JSON file atomically. Invalid or corrupted profile data raises an error and is not overwritten by a save. The profile directory and files are restricted to the current OS user using POSIX permissions or Windows ACLs where supported. The JSON is not encrypted, so this is filesystem protection, not cryptographic protection.

## Stage 4: per-user instance locking

Use `UserInstanceLock.tryAcquire(username)` to lock a username in the default `~/.mesaj/locks` directory. Tests and callers needing another location can pass a lock directory:

```text
Optional<UserInstanceLock> acquired = UserInstanceLock.tryAcquire("alex");
if (acquired.isEmpty()) {
    throw new IllegalStateException("Copil is already running for alex");
}

try (UserInstanceLock lock = acquired.orElseThrow()) {
    // Keep the lock for the lifetime of this user's Copil instance.
}
```

The method returns an empty `Optional` when that username is already locked; different usernames can be locked simultaneously. Lock filenames are SHA-256 hashes of usernames, so usernames cannot escape the lock directory through path characters. The lock is released by `close()` and by a JVM shutdown hook. Lock files remain in place after closing; the operating-system file lock, rather than file existence, indicates whether a user is active.

`CopilProfileSession.open(username)` rejects a duplicate local username with a clear exception, provides the existing profile if present, persists the returned login identity, and releases the lock on close. `CopilApplication` exercises this lifecycle during a TLS login; its integration test checks the login exchange, profile persistence, and lock release. A graphical user-facing flow remains open.

## Remaining client work

The client has not yet implemented Stage 7 packet processing: it does not persist incoming `BATCH_DELIVERY` message payloads locally or send `ACK_BATCH` after idempotent processing, and it does not apply or display `MESSAGE_DELIVERED` or read-receipt updates. Stage 8 will add idempotent message persistence and sequence ordering; Stage 9 will add the JavaFX UI, recipient discovery, and delivery/read status. Mama currently uses MongoDB as its durable delivery queue; this does not change the client's requirement to store and acknowledge batches locally. The current console entrypoint establishes a TLS login through `MesajNetworkClient` but does not yet provide recipient discovery or chat functionality.

See the [build plan](../docs/mesaj_build_plan.md) for the full stage status.
