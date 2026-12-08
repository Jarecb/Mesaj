package com.jarec.mesaj.copil.local;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIOException;

class ProfileRepositoryTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void savesListsAndFindsProfilesAcrossRepositoryInstances() throws IOException {
        ProfileRepository repository = new ProfileRepository(temporaryDirectory);
        Profile alex = profile("alex");
        Profile maria = profile("maria");

        repository.save(maria);
        repository.save(alex);

        assertThat(new ProfileRepository(temporaryDirectory).listProfiles())
                .containsExactly(alex, maria);
        assertThat(repository.findByUsername("alex")).contains(alex);
        assertThat(repository.findByUsername("unknown")).isEmpty();
    }

    @Test
    void savingExistingUsernameReplacesTheSessionUuid() throws IOException {
        ProfileRepository repository = new ProfileRepository(temporaryDirectory);
        Profile firstLogin = profile("alex");
        Profile nextLogin = new Profile("alex", firstLogin.permanentUuid(), UUID.randomUUID());

        repository.save(firstLogin);
        repository.save(nextLogin);

        assertThat(repository.listProfiles()).containsExactly(nextLogin);
    }

    @Test
    void reportsCorruptProfileFileAndDoesNotOverwriteIt() throws IOException {
        Path profilesFile = temporaryDirectory.resolve("profiles.json");
        Files.writeString(profilesFile, "{invalid json");
        ProfileRepository repository = new ProfileRepository(temporaryDirectory);

        assertThatIOException().isThrownBy(repository::listProfiles);
        assertThatIOException().isThrownBy(() -> repository.save(profile("alex")));
        assertThat(Files.readString(profilesFile)).isEqualTo("{invalid json");

        Files.writeString(profilesFile, "null");
        assertThatIOException().isThrownBy(repository::listProfiles);
        assertThatIOException().isThrownBy(() -> repository.save(profile("alex")));
        assertThat(Files.readString(profilesFile)).isEqualTo("null");
    }

    @Test
    void rejectsNullAndDuplicateEntriesWithoutReplacingTheProfileFile() throws IOException {
        Path profilesFile = temporaryDirectory.resolve("profiles.json");
        ProfileRepository repository = new ProfileRepository(temporaryDirectory);
        Files.writeString(profilesFile, "[null]");
        assertThatIOException().isThrownBy(repository::listProfiles);
        assertThatIOException().isThrownBy(() -> repository.save(profile("alex")));
        assertThat(Files.readString(profilesFile)).isEqualTo("[null]");

        String duplicateProfiles = """
                [
                  {"username":"alex","permanentUuid":"00000000-0000-0000-0000-000000000001","sessionUuid":"00000000-0000-0000-0000-000000000002"},
                  {"username":"alex","permanentUuid":"00000000-0000-0000-0000-000000000003","sessionUuid":"00000000-0000-0000-0000-000000000004"}
                ]
                """;
        Files.writeString(profilesFile, duplicateProfiles);
        assertThatIOException().isThrownBy(repository::listProfiles);
        assertThatIOException().isThrownBy(() -> repository.save(profile("alex")));
        assertThat(Files.readString(profilesFile)).isEqualTo(duplicateProfiles);
    }

    @Test
    void serializesConcurrentWritesFromSeparateRepositoryInstances() throws Exception {
        try (var executor = Executors.newFixedThreadPool(4)) {
            var saves = IntStream.range(0, 12)
                    .mapToObj(index -> executor.submit(() -> {
                        new ProfileRepository(temporaryDirectory).save(profile("user-" + index));
                        return null;
                    }))
                    .toList();
            for (Future<?> save : saves) {
                save.get();
            }
        }

        assertThat(new ProfileRepository(temporaryDirectory).listProfiles()).hasSize(12);
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsInvalidProfilesAndLookupNames() {
        UUID permanentUuid = UUID.randomUUID();
        UUID sessionUuid = UUID.randomUUID();
        ProfileRepository repository = new ProfileRepository(temporaryDirectory);
        assertThatIllegalArgumentException().isThrownBy(() -> new Profile(null, permanentUuid, sessionUuid));
        assertThatIllegalArgumentException().isThrownBy(() -> new Profile(" ", permanentUuid, sessionUuid));
        assertThatIllegalArgumentException().isThrownBy(() -> new Profile("alex", null, sessionUuid));
        assertThatIllegalArgumentException().isThrownBy(() -> new Profile("alex", permanentUuid, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new ProfileRepository(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.save(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.findByUsername(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.findByUsername(" "));
    }

    @Test
    void usesDefaultStorageDirectoryUnderConfiguredUserHome() throws IOException {
        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", temporaryDirectory.toString());
        try {
            new ProfileRepository().save(profile("alex"));
            assertThat(new ProfileRepository().listProfiles()).extracting(Profile::username).containsExactly("alex");
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void fallsBackWhenAtomicFileReplacementIsNotSupported() throws IOException {
        Path source = temporaryDirectory.resolve("profiles.tmp");
        Path target = temporaryDirectory.resolve("profiles.json");
        Files.writeString(source, "profile-data");
        AtomicInteger moveAttempts = new AtomicInteger();

        ProfileRepository.replaceFile(source, target, (from, to, options) -> {
            if (moveAttempts.getAndIncrement() == 0) {
                throw new AtomicMoveNotSupportedException(from.toString(), to.toString(), "not supported");
            }
            Files.move(from, to, options);
        });

        assertThat(moveAttempts).hasValue(2);
        assertThat(Files.readString(target)).isEqualTo("profile-data");
        assertThat(Files.notExists(source)).isTrue();
    }

    private static Profile profile(String username) {
        return new Profile(username, UUID.randomUUID(), UUID.randomUUID());
    }
}
