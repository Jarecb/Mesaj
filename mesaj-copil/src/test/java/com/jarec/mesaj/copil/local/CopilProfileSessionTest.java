package com.jarec.mesaj.copil.local;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class CopilProfileSessionTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void opensSavedProfileAndPersistsUpdatedLoginIdentity() throws IOException {
        ProfileRepository repository = new ProfileRepository(temporaryDirectory.resolve("profiles"));
        Path lockDirectory = temporaryDirectory.resolve("locks");
        Profile original = profile("alex");
        repository.save(original);

        try (CopilProfileSession session = CopilProfileSession.open(repository, lockDirectory, "alex")) {
            assertThat(session.savedProfile()).contains(original);
            Profile nextLogin = new Profile("alex", original.permanentUuid(), UUID.randomUUID());

            session.saveLoginProfile(nextLogin);

            assertThat(repository.findByUsername("alex")).contains(nextLogin);
        }
    }

    @Test
    void newUsernameCanBeLockedAndSavedAfterSuccessfulLogin() throws IOException {
        ProfileRepository repository = new ProfileRepository(temporaryDirectory.resolve("profiles"));

        try (CopilProfileSession session =
                     CopilProfileSession.open(repository, temporaryDirectory.resolve("locks"), "maria")) {
            assertThat(session.savedProfile()).isEmpty();
            Profile newProfile = profile("maria");

            session.saveLoginProfile(newProfile);

            assertThat(session.savedProfile()).contains(newProfile);
        }
    }

    @Test
    @SuppressWarnings("resource")
    void rejectsDuplicateLoginAndReleasesLockWhenSessionCloses() throws IOException {
        ProfileRepository repository = new ProfileRepository(temporaryDirectory.resolve("profiles"));
        Path lockDirectory = temporaryDirectory.resolve("locks");
        try (CopilProfileSession first = CopilProfileSession.open(repository, lockDirectory, "alex")) {
            assertThatIllegalStateException()
                    .isThrownBy(() -> CopilProfileSession.open(repository, lockDirectory, "alex"))
                    .withMessageContaining("already running for alex");

            first.close();
            try (CopilProfileSession reopened = CopilProfileSession.open(repository, lockDirectory, "alex")) {
                assertThat(reopened.savedProfile()).isEmpty();
            }
        }
    }

    @Test
    void opensDefaultProfileSessionUnderTheConfiguredUserHome() throws IOException {
        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", temporaryDirectory.toString());
        try (CopilProfileSession session = CopilProfileSession.open("alex")) {
            assertThat(session.savedProfile()).isEmpty();
            try (var lockFiles = Files.list(temporaryDirectory.resolve(".mesaj").resolve("locks"))) {
                assertThat(lockFiles.count()).isEqualTo(1);
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsProfilesThatDoNotMatchTheLockedUsername() throws IOException {
        ProfileRepository repository = new ProfileRepository(temporaryDirectory.resolve("profiles"));

        try (CopilProfileSession session =
                     CopilProfileSession.open(repository, temporaryDirectory.resolve("locks"), "alex")) {
            Profile mismatchedProfile = profile("maria");
            assertThatIllegalArgumentException().isThrownBy(() -> session.saveLoginProfile(mismatchedProfile));
            assertThatIllegalArgumentException().isThrownBy(() -> session.saveLoginProfile(null));
        }
    }

    @Test
    @SuppressWarnings({"DataFlowIssue", "resource"})
    void requiresProfileRepositoryWhenOpening() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> CopilProfileSession.open(null, temporaryDirectory.resolve("locks"), "alex"));
    }

    private static Profile profile(String username) {
        return new Profile(username, UUID.randomUUID(), UUID.randomUUID());
    }

}
