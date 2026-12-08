package com.jarec.mesaj.copil.local;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

public final class CopilProfileSession implements AutoCloseable {
    private final String username;
    private final ProfileRepository profileRepository;
    private final UserInstanceLock instanceLock;

    private CopilProfileSession(String username, ProfileRepository profileRepository, UserInstanceLock instanceLock) {
        this.username = username;
        this.profileRepository = profileRepository;
        this.instanceLock = instanceLock;
    }

    public static CopilProfileSession open(String username) throws IOException {
        Path home = Path.of(System.getProperty("user.home"), ".mesaj");
        return open(new ProfileRepository(home), home.resolve("locks"), username);
    }

    public static CopilProfileSession open(
            ProfileRepository profileRepository, Path lockDirectory, String username) throws IOException {
        if (profileRepository == null) {
            throw new IllegalArgumentException("profileRepository must not be null");
        }
        Optional<UserInstanceLock> lock = UserInstanceLock.tryAcquire(lockDirectory, username);
        if (lock.isEmpty()) {
            throw new IllegalStateException("Copil is already running for " + username);
        }
        return new CopilProfileSession(username, profileRepository, lock.orElseThrow());
    }

    public Optional<Profile> savedProfile() throws IOException {
        return profileRepository.findByUsername(username);
    }

    public void saveLoginProfile(Profile profile) throws IOException {
        if (profile == null || !Objects.equals(username, profile.username())) {
            throw new IllegalArgumentException("login profile must match the locked username");
        }
        profileRepository.save(profile);
    }

    @Override
    public void close() throws IOException {
        instanceLock.close();
    }
}
