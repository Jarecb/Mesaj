package com.jarec.mesaj.mama.server;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MamaConfigurationTest {
    @Test
    void loadsRequiredSettingsAndProtectsPasswordArray() {
        Path keyStore = Path.of("certs/mama.p12");
        MamaConfiguration configuration = MamaConfiguration.fromEnvironment(Map.of(
                "MONGODB_URI", "mongodb://localhost/mesaj",
                "MAMA_TLS_KEYSTORE_PATH", "certs/mama.p12",
                "MAMA_TLS_KEYSTORE_PASSWORD", "secret"));
        char[] returnedPassword = configuration.tlsKeyStorePassword();
        returnedPassword[0] = 'x';

        assertThat(configuration)
                .returns(9090, MamaConfiguration::port)
                .returns("mongodb://localhost/mesaj", MamaConfiguration::mongoUri)
                .returns(keyStore, MamaConfiguration::tlsKeyStore)
                .returns("localhost:9092", MamaConfiguration::kafkaBootstrapServers)
                .returns("mesaj.messages", MamaConfiguration::kafkaMessagesTopic);
        assertThat(configuration.tlsKeyStorePassword()).containsExactly("secret".toCharArray());
        MamaConfiguration equivalent = new MamaConfiguration(9090, "mongodb://localhost/mesaj",
                keyStore, "secret".toCharArray(), "localhost:9092", "mesaj.messages");
        assertThat(configuration).isEqualTo(equivalent).hasSameHashCodeAs(equivalent);
        assertThat(configuration.toString()).contains("tlsKeyStorePassword=[redacted]")
                .doesNotContain("secret")
                .doesNotContain("mongodb://localhost/mesaj");
        assertThat(configuration).isNotEqualTo(new MamaConfiguration(9090, "mongodb://localhost/mesaj",
                        keyStore, "different".toCharArray(), "localhost:9092", "mesaj.messages"))
                .isNotEqualTo(new MamaConfiguration(9090, "mongodb://localhost/mesaj",
                        keyStore, "secret".toCharArray(), "other:9092", "mesaj.messages"));
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsMissingAndInvalidConfiguration() {
        Map<String, String> emptyEnvironment = Map.of();
        Map<String, String> invalidPortEnvironment = Map.of(
                "MONGODB_URI", "mongodb://localhost/mesaj",
                "MAMA_TLS_KEYSTORE_PATH", "certs/mama.p12",
                "MAMA_TLS_KEYSTORE_PASSWORD", "secret",
                "MAMA_PORT", "not-a-port");
        Path keyStore = Path.of("cert.p12");
        char[] password = "secret".toCharArray();
        assertThatIllegalArgumentException().isThrownBy(() -> MamaConfiguration.fromEnvironment(null));
        assertThatIllegalArgumentException().isThrownBy(() -> MamaConfiguration.fromEnvironment(emptyEnvironment));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MamaConfiguration.fromEnvironment(invalidPortEnvironment));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(0,
                "mongodb://localhost/mesaj", keyStore, password,
                "localhost:9092", "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(65536,
                "mongodb://localhost/mesaj", keyStore, password,
                "localhost:9092", "mesaj.messages"));
    }

    @Test
    void rejectsBlankRequiredSettingsAndInvalidOptionalDefaults() {
        Map<String, String> blankUri = Map.of(
                "MONGODB_URI", " ",
                "MAMA_TLS_KEYSTORE_PATH", "certs/mama.p12",
                "MAMA_TLS_KEYSTORE_PASSWORD", "secret");
        Map<String, String> blankKeyStorePath = Map.of(
                "MONGODB_URI", "mongodb://localhost/mesaj",
                "MAMA_TLS_KEYSTORE_PATH", " ",
                "MAMA_TLS_KEYSTORE_PASSWORD", "secret");
        Map<String, String> blankPassword = Map.of(
                "MONGODB_URI", "mongodb://localhost/mesaj",
                "MAMA_TLS_KEYSTORE_PATH", "certs/mama.p12",
                "MAMA_TLS_KEYSTORE_PASSWORD", " ");
        Path keyStore = Path.of("cert.p12");
        char[] password = "secret".toCharArray();
        assertThatIllegalArgumentException().isThrownBy(() -> MamaConfiguration.fromEnvironment(blankUri));
        assertThatIllegalArgumentException().isThrownBy(() -> MamaConfiguration.fromEnvironment(blankKeyStorePath));
        assertThatIllegalArgumentException().isThrownBy(() -> MamaConfiguration.fromEnvironment(blankPassword));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, null,
                keyStore, password, "localhost:9092", "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, " ",
                keyStore, password, "localhost:9092", "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, "mongodb://localhost",
                null, password, "localhost:9092", "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, "mongodb://localhost",
                keyStore, null, "localhost:9092", "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, "mongodb://localhost",
                keyStore, new char[0], "localhost:9092", "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, "mongodb://localhost",
                keyStore, password, null, "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, "mongodb://localhost",
                keyStore, password, " ", "mesaj.messages"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, "mongodb://localhost",
                keyStore, password, "localhost:9092", null));
        assertThatIllegalArgumentException().isThrownBy(() -> new MamaConfiguration(1, "mongodb://localhost",
                keyStore, password, "localhost:9092", " "));
    }

    @Test
    void coversAllConfigurationEqualityFields() {
        MamaConfiguration original = new MamaConfiguration(9090, "mongodb://localhost/mesaj", Path.of("cert.p12"),
                "secret".toCharArray(), "localhost:9092", "mesaj.messages");

        Predicate<Object> equality = original::equals;
        assertThat(equality.test(original)).isTrue();
        assertThat(equality.test(null)).isFalse();
        assertThat(equality.test("configuration")).isFalse();
        assertThat(original.equals(new MamaConfiguration(original.port(), original.mongoUri(),
                original.tlsKeyStore(), original.tlsKeyStorePassword(), original.kafkaBootstrapServers(),
                "other-topic"))).isFalse();
        assertThat(original)
                .isNotEqualTo(new MamaConfiguration(9091, original.mongoUri(), original.tlsKeyStore(),
                        original.tlsKeyStorePassword(), original.kafkaBootstrapServers(),
                        original.kafkaMessagesTopic()))
                .isNotEqualTo(new MamaConfiguration(original.port(), "mongodb://other/mesaj",
                        original.tlsKeyStore(), original.tlsKeyStorePassword(), original.kafkaBootstrapServers(),
                        original.kafkaMessagesTopic()))
                .isNotEqualTo(new MamaConfiguration(original.port(), original.mongoUri(),
                        Path.of("other.p12"), original.tlsKeyStorePassword(), original.kafkaBootstrapServers(),
                        original.kafkaMessagesTopic()))
                .isNotEqualTo(new MamaConfiguration(original.port(), original.mongoUri(),
                        original.tlsKeyStore(), "other".toCharArray(), original.kafkaBootstrapServers(),
                        original.kafkaMessagesTopic()))
                .isNotEqualTo(new MamaConfiguration(original.port(), original.mongoUri(),
                        original.tlsKeyStore(), original.tlsKeyStorePassword(), "other:9092",
                        original.kafkaMessagesTopic()))
                .isNotEqualTo(new MamaConfiguration(original.port(), original.mongoUri(),
                        original.tlsKeyStore(), original.tlsKeyStorePassword(), original.kafkaBootstrapServers(),
                        "other"));
    }
}
