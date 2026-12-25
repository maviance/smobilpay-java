package org.maviance.smobilpay;

import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmobilpayClientTest {

    @Test
    void rejectsHttpClientThatFollowsRedirects() {
        SmobilpayConfig config = SmobilpayConfig.builder()
                .baseUrl("https://api.example.invalid")
                .credentials("pk", "sk")
                .build();

        for (HttpClient.Redirect policy : new HttpClient.Redirect[] {
                HttpClient.Redirect.NORMAL, HttpClient.Redirect.ALWAYS}) {
            HttpClient following = HttpClient.newBuilder().followRedirects(policy).build();

            assertThatThrownBy(() -> SmobilpayClient.create(config, following))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("redirect");
        }
    }
}
