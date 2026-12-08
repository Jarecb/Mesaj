package com.jarec.mesaj.copil.local;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileOwnerAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;

class LocalFilePermissionsTest {
    @Test
    void appliesOwnerOnlyPosixPermissionsForFilesAndDirectories() throws IOException {
        AtomicReference<Set<PosixFilePermission>> permissions = new AtomicReference<>();
        PosixFileAttributeView posixView = proxy(PosixFileAttributeView.class,
                (method, arguments) -> {
                    if (method.equals("setPermissions")) {
                        permissions.set(((Set<?>) arguments[0]).stream()
                                .map(PosixFilePermission.class::cast)
                                .collect(java.util.stream.Collectors.toUnmodifiableSet()));
                    }
                    return null;
                });

        LocalFilePermissions.restrict(false, posixView, null, null);
        assertThat(permissions.get()).containsExactlyInAnyOrder(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

        LocalFilePermissions.restrict(true, posixView, null, null);
        assertThat(permissions.get()).containsExactlyInAnyOrder(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE);
    }

    @Test
    void appliesOwnerOnlyAclAndDirectoryInheritance() throws IOException {
        UserPrincipal owner = () -> "owner";
        AtomicReference<List<AclEntry>> entries = new AtomicReference<>();
        AclFileAttributeView aclView = proxy(AclFileAttributeView.class,
                (method, arguments) -> {
                    if (method.equals("setAcl")) {
                        entries.set(((List<?>) arguments[0]).stream().map(AclEntry.class::cast).toList());
                    }
                    return null;
                });
        FileOwnerAttributeView ownerView = proxy(FileOwnerAttributeView.class,
                (method, _) -> method.equals("getOwner") ? owner : null);

        LocalFilePermissions.restrict(false, null, aclView, ownerView);

        assertThat(entries.get()).singleElement().satisfies(entry -> {
            assertThat(entry.type()).isEqualTo(AclEntryType.ALLOW);
            assertThat(entry.principal()).isSameAs(owner);
            assertThat(entry.permissions()).containsExactlyInAnyOrder(AclEntryPermission.values());
            assertThat(entry.flags()).isEmpty();
        });

        LocalFilePermissions.restrict(true, null, aclView, ownerView);
        assertThat(entries.get()).singleElement().satisfies(entry -> assertThat(entry.flags())
                .containsExactlyInAnyOrder(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT));
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsFileSystemsWithoutPosixOrAclPermissions() {
        assertThatIOException().isThrownBy(() ->
                LocalFilePermissions.restrict(false, null, null, null));
        AclFileAttributeView aclView = proxy(AclFileAttributeView.class, (_, _) -> null);
        assertThatIOException().isThrownBy(() ->
                LocalFilePermissions.restrict(false, null, aclView, null));
    }

    private static <T> T proxy(Class<T> type, Invocation invocation) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (_, method, arguments) -> invocation.invoke(method.getName(), arguments)));
    }

    @FunctionalInterface
    private interface Invocation {
        Object invoke(String method, Object[] arguments) throws Throwable;
    }
}
