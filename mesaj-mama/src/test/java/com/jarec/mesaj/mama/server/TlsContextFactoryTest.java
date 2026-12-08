package com.jarec.mesaj.mama.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TlsContextFactoryTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsMissingKeystoreParameters() {
        assertThatIllegalArgumentException().isThrownBy(() -> TlsContextFactory.fromPkcs12(null, new char[]{'x'}));
        assertThatIllegalArgumentException().isThrownBy(() -> TlsContextFactory.fromPkcs12(Path.of("unused"), null));
        assertThatIllegalArgumentException().isThrownBy(
                () -> TlsContextFactory.fromPkcs12(Path.of("unused"), new char[0]));
    }

    @Test
    void reportsMissingOrInvalidKeystoreFiles() throws Exception {
        assertThatThrownBy(() -> TlsContextFactory.fromPkcs12(temporaryDirectory.resolve("missing.p12"),
                "password".toCharArray())).isInstanceOf(java.io.IOException.class);
        Path invalidKeyStore = temporaryDirectory.resolve("invalid.p12");
        Files.writeString(invalidKeyStore, "not a keystore");
        assertThatThrownBy(() -> TlsContextFactory.fromPkcs12(invalidKeyStore,
                "password".toCharArray())).isInstanceOf(java.io.IOException.class);
    }
}
