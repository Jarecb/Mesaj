package com.jarec.mesaj.copil.local;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.assertj.core.api.Assertions.assertThatCode;

class UserInstanceLockTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void preventsDuplicateLockButAllowsDifferentUsers() throws IOException {
        try (var _ = UserInstanceLock.tryAcquire(temporaryDirectory, "alex").orElseThrow();
             var _ = UserInstanceLock.tryAcquire(temporaryDirectory, "maria").orElseThrow()) {
            assertThat(UserInstanceLock.tryAcquire(temporaryDirectory, "alex")).isEmpty();
            assertThat(UserInstanceLock.tryAcquire(temporaryDirectory, "maria")).isEmpty();
        }
    }

    @Test
    void releasesLockOnCloseSoTheUserCanOpenAgain() throws IOException {
        UserInstanceLock first = UserInstanceLock.tryAcquire(temporaryDirectory, "alex").orElseThrow();
        first.close();
        first.close();

        Optional<UserInstanceLock> second = UserInstanceLock.tryAcquire(temporaryDirectory, "alex");

        assertThat(second).isPresent();
        second.orElseThrow().close();
    }

    @Test
    void usesDefaultLockDirectoryUnderUserHome() throws IOException {
        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", temporaryDirectory.toString());
        try (var _ = UserInstanceLock.tryAcquire("alex").orElseThrow()) {
            try (var lockFiles = Files.list(temporaryDirectory.resolve(".mesaj").resolve("locks"))) {
                assertThat(lockFiles.count()).isEqualTo(1);
            }
        } finally {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void usesSafeHashedPathsForArbitraryUsernames() throws IOException {
        try (var _ =
                     UserInstanceLock.tryAcquire(temporaryDirectory, "..\\outside\\alex").orElseThrow()) {
            assertThat(temporaryDirectory.toFile().listFiles())
                    .allSatisfy(file -> assertThat(file.toPath()).hasParentRaw(temporaryDirectory));
        }
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsMissingDirectoryOrUsername() {
        assertThatIllegalArgumentException().isThrownBy(() -> UserInstanceLock.tryAcquire(null, "alex"));
        assertThatIllegalArgumentException().isThrownBy(() -> UserInstanceLock.tryAcquire(temporaryDirectory, null));
        assertThatIllegalArgumentException().isThrownBy(() -> UserInstanceLock.tryAcquire(temporaryDirectory, " "));
    }

    @Test
    void reportsWhenLockDirectoryCannotBeCreated() throws IOException {
        Path notDirectory = temporaryDirectory.resolve("not-a-directory");
        Files.writeString(notDirectory, "file");

        assertThatIOException().isThrownBy(() -> UserInstanceLock.tryAcquire(notDirectory, "alex"));
    }

    @Test
    void reportsUnavailableDigestAndReleasesLocksFromShutdownHook() throws Exception {
        assertThatIllegalStateException().isThrownBy(() -> UserInstanceLock.lockFileName("alex", () -> {
            throw new NoSuchAlgorithmException("SHA-256");
        }));

        UserInstanceLock normalShutdown = UserInstanceLock.tryAcquire(temporaryDirectory, "normal").orElseThrow();
        invokeShutdownHook(normalShutdown);
        Optional<UserInstanceLock> reopenedAfterNormalShutdown =
                UserInstanceLock.tryAcquire(temporaryDirectory, "normal");
        assertThat(reopenedAfterNormalShutdown).isPresent();
        reopenedAfterNormalShutdown.orElseThrow().close();

        UserInstanceLock failedShutdown = UserInstanceLock.tryAcquire(temporaryDirectory, "failed").orElseThrow();
        channel(failedShutdown).close();
        Logger logger = Logger.getLogger(UserInstanceLock.class.getName());
        Level originalLevel = logger.getLevel();
        logger.setLevel(Level.OFF);
        try {
            invokeShutdownHook(failedShutdown);
        } finally {
            logger.setLevel(originalLevel);
        }
        Optional<UserInstanceLock> reopenedAfterFailedShutdown =
                UserInstanceLock.tryAcquire(temporaryDirectory, "failed");
        assertThat(reopenedAfterFailedShutdown).isPresent();
        reopenedAfterFailedShutdown.orElseThrow().close();
    }

    @Test
    void closesChannelWhenLockSetupFails() {
        AtomicReference<FileChannel> openedChannel = new AtomicReference<>();
        UserInstanceLock.PermissionRestrictor failFileRestriction = (_, directory) -> {
            if (!directory) {
                throw new IOException("cannot restrict lock file");
            }
        };
        assertThatIOException().isThrownBy(() -> UserInstanceLock.tryAcquire(temporaryDirectory.resolve("io"),
                "alex", (path, options) -> {
                    FileChannel channel = FileChannel.open(path, options);
                    openedChannel.set(channel);
                    return channel;
                }, failFileRestriction));
        assertThat(openedChannel.get()).isNotNull();
        assertThat(openedChannel.get().isOpen()).isFalse();
    }

    @Test
    void closesBothLockResourcesAndPreservesSuppressedFailures() {
        IOException releaseFailure = new IOException("release failed");
        IOException closeFailure = new IOException("close failed");

        assertThatIOException().isThrownBy(() -> UserInstanceLock.closeResources(
                () -> {
                    throw releaseFailure;
                },
                () -> {
                    throw closeFailure;
                })).satisfies(exception -> {
            assertThat(exception).isSameAs(releaseFailure);
            assertThat(exception.getSuppressed()).containsExactly(closeFailure);
        });
        assertThatIOException().isThrownBy(() ->
                UserInstanceLock.closeResources(() -> { }, () -> {
                    throw closeFailure;
                })).isSameAs(closeFailure);
    }

    @Test
    void toleratesShutdownHookRemovalDuringJvmShutdown() {
        Thread shutdownHook = Thread.ofVirtual().unstarted(() -> { });
        assertThatCode(() -> UserInstanceLock.removeShutdownHook(shutdownHook, _ -> {
            throw new IllegalStateException("JVM is shutting down");
        })).doesNotThrowAnyException();
    }

    private static FileChannel channel(UserInstanceLock lock) throws ReflectiveOperationException {
        Field field = UserInstanceLock.class.getDeclaredField("channel");
        field.setAccessible(true);
        return (FileChannel) field.get(lock);
    }

    private static void invokeShutdownHook(UserInstanceLock lock) throws ReflectiveOperationException {
        Method method = UserInstanceLock.class.getDeclaredMethod("closeAtShutdown");
        method.setAccessible(true);
        method.invoke(lock);
    }
}
