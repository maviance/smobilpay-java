package org.maviance.smobilpay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmobilpayConfigTest {

    @Test
    void requiresBaseUrl() {
        assertThatThrownBy(() -> SmobilpayConfig.builder()
                .credentials("pk", "sk")
                .build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("baseUrl");
    }

    @Test
    void requiresCredentials() {
        assertThatThrownBy(() -> SmobilpayConfig.builder()
                .baseUrl("https://api.example.invalid")
                .build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("publicKey");
    }

    @Test
    void defaultsApiVersionAndTimeouts() {
        SmobilpayConfig c = SmobilpayConfig.builder()
                .baseUrl("https://api.example.invalid")
                .credentials("pk", "sk")
                .build();

        assertThat(c.apiVersion()).isEqualTo("3.0.0");
        assertThat(c.requestTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(c.tokenRefreshSkew()).isEqualTo(Duration.ofSeconds(30));
        assertThat(c.baseUrl()).isEqualTo(URI.create("https://api.example.invalid"));
    }

    @Test
    void overridesAreRespected() {
        SmobilpayConfig c = SmobilpayConfig.builder()
                .baseUrl(URI.create("https://custom.example.invalid"))
                .credentials("pk", "sk")
                .apiVersion("3.1.0")
                .requestTimeout(Duration.ofSeconds(10))
                .tokenRefreshSkew(Duration.ofSeconds(60))
                .build();

        assertThat(c.publicKey()).isEqualTo("pk");
        assertThat(c.secretKey()).isEqualTo("sk");
        assertThat(c.apiVersion()).isEqualTo("3.1.0");
        assertThat(c.requestTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(c.tokenRefreshSkew()).isEqualTo(Duration.ofSeconds(60));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://api.example.invalid",
            "http://localhost.example.invalid",
            "http://127.0.0.2",
            "ftp://api.example.invalid",
            "api.example.invalid",
            "/s3p",
            "https:api.example.invalid",
            "https:///s3p",
            "https://user@api.example.invalid",
            "https://user:pass@api.example.invalid",
            "https://api.example.invalid?x=1",
            "https://api.example.invalid#top"})
    void rejectsUnsafeBaseUrl(String baseUrl) {
        SmobilpayConfig.Builder builder = SmobilpayConfig.builder()
                .baseUrl(baseUrl)
                .credentials("pk", "sk");

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("baseUrl");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://api.example.invalid",
            "HTTPS://api.example.invalid:8443/s3p/",
            "http://localhost:8080",
            "http://127.0.0.1:8080",
            "http://[::1]:8080"})
    void acceptsHttpsAndLoopbackHttp(String baseUrl) {
        SmobilpayConfig c = SmobilpayConfig.builder()
                .baseUrl(baseUrl)
                .credentials("pk", "sk")
                .build();

        assertThat(c.baseUrl()).isEqualTo(URI.create(baseUrl));
    }
}
