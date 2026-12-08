package com.jarec.mesaj.copil.local;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class UserInstanceLock implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(UserInstanceLock.class.getName());
    private final FileChannel channel;
    private final FileLock lock;
    private final Thread shutdownHook;
    private final AtomicBoolean closed = new AtomicBoolean();

    private UserInstanceLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
        shutdownHook = new Thread(this::closeAtShutdown, "mesaj-user-instance-lock");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    public static Optional<UserInstanceLock> tryAcquire(String username) throws IOException {
        return tryAcquire(Path.of(System.getProperty("user.home"), ".mesaj", "locks"), username);
    }

    public static Optional<UserInstanceLock> tryAcquire(Path lockDirectory, String username) throws IOException {
        return tryAcquire(lockDirectory, username, FileChannel::open, LocalFilePermissions::restrict);
    }

    static Optional<UserInstanceLock> tryAcquire(
            Path lockDirectory, String username, FileChannelOpener channelOpener,
            PermissionRestrictor permissionRestrictor) throws IOException {
        if (lockDirectory == null || username == null || username.isBlank()) {
            throw new IllegalArgumentException("lockDirectory and a non-blank username are required");
        }
        Files.createDirectories(lockDirectory);
        permissionRestrictor.restrict(lockDirectory, true);
        Path lockFile = lockDirectory.resolve(lockFileName(username));
        FileChannel channel = channelOpener.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            permissionRestrictor.restrict(lockFile, false);
            FileLock lock = tryLock(channel);
            if (lock == null) {
                channel.close();
                return Optional.empty();
            }
            return Optional.of(new UserInstanceLock(channel, lock));
        } catch (IOException | RuntimeException exception) {
            channel.close();
            throw exception;
        }
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException _) {
            return null;
        }
    }

    private static String lockFileName(String username) {
        return lockFileName(username, () -> MessageDigest.getInstance("SHA-256"));
    }

    static String lockFileName(String username, DigestProvider digestProvider) {
        try {
            byte[] digest = digestProvider.create()
                    .digest(username.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest) + ".lock";
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    @FunctionalInterface
    interface DigestProvider {
        MessageDigest create() throws NoSuchAlgorithmException;
    }

    @FunctionalInterface
    interface FileChannelOpener {
        FileChannel open(Path path, OpenOption... options) throws IOException;
    }

    @FunctionalInterface
    interface PermissionRestrictor {
        void restrict(Path path, boolean directory) throws IOException;
    }

    private void closeAtShutdown() {
        try {
            close();
        } catch (IOException exception) {
            LOGGER.log(Level.WARNING, "Failed to release Copil user lock during shutdown", exception);
        }
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        removeShutdownHook(shutdownHook, hook -> Runtime.getRuntime().removeShutdownHook(hook));

        closeResources(lock::release, channel::close);
    }

    static void removeShutdownHook(Thread shutdownHook, ShutdownHookRemover remover) {
        try {
            remover.remove(shutdownHook);
        } catch (IllegalStateException _) {
            // The JVM is already shutting down; the registered hook will finish cleanup.
        }
    }

    static void closeResources(LockReleaser lockReleaser, ChannelCloser channelCloser) throws IOException {
        IOException closeFailure = null;
        try {
            lockReleaser.release();
        } catch (IOException exception) {
            closeFailure = exception;
        }
        try {
            channelCloser.close();
        } catch (IOException exception) {
            if (closeFailure == null) {
                closeFailure = exception;
            } else {
                closeFailure.addSuppressed(exception);
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    @FunctionalInterface
    interface ShutdownHookRemover {
        void remove(Thread hook);
    }

    @FunctionalInterface
    interface LockReleaser {
        void release() throws IOException;
    }

    @FunctionalInterface
    interface ChannelCloser {
        void close() throws IOException;
    }
}
