package org.maviance.smobilpay.api;

import com.github.tomakehurst.wiremock.http.Fault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.maviance.smobilpay.SmobilpayApiException;
import org.maviance.smobilpay.SmobilpayAuthException;
import org.maviance.smobilpay.SmobilpayClient;
import org.maviance.smobilpay.SmobilpayConfig;
import org.maviance.smobilpay.SmobilpayException;
import org.maviance.smobilpay.SmobilpayTimeoutException;
import org.maviance.smobilpay.WireMockTestBase;
import org.maviance.smobilpay.model.CollectionRequest;
import org.maviance.smobilpay.model.CollectionResponse;
import org.maviance.smobilpay.model.PaymentStatusType;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfirmApiTest extends WireMockTestBase {

    @Test
    void collectSendsCollectionRequestAndParsesResponse() {
        UUID quoteId = UUID.fromString("0e1f7f4a-3b2c-4a8d-9d1f-1f5d2c3a4b6e");
        wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd"))
                .withRequestBody(equalToJson("{\"quoteId\":\"0e1f7f4a-3b2c-4a8d-9d1f-1f5d2c3a4b6e\","
                        + "\"customerPhonenumber\":\"237699999999\","
                        + "\"customerEmailaddress\":\"customer@example.com\","
                        + "\"customerName\":\"Jane Doe\","
                        + "\"trid\":\"ORDER-2026-05-02-0001\","
                        + "\"tag\":\"retail-front-desk\"}"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"ptn\":\"PTN-202605020800001\","
                                + "\"timestamp\":\"2026-05-02T08:34:12Z\","
                                + "\"agentBalance\":1245.32,"
                                + "\"receiptNumber\":\"RCPT-0001-001234\","
                                + "\"veriCode\":\"X9F2\","
                                + "\"priceLocalCur\":5050,\"priceSystemCur\":8.31,"
                                + "\"localCur\":\"XAF\",\"systemCur\":\"EUR\","
                                + "\"trid\":\"ORDER-2026-05-02-0001\","
                                + "\"pin\":null,\"status\":\"PENDING\","
                                + "\"payItemId\":\"PI-ENEO-PREPAID-001\","
                                + "\"payItemDescr\":\"Eneo prepaid token\","
                                + "\"tag\":\"retail-front-desk\"}")));

        CollectionRequest request = CollectionRequest.builder(quoteId, "237699999999", "customer@example.com")
                .customerName("Jane Doe")
                .trid("ORDER-2026-05-02-0001")
                .tag("retail-front-desk")
                .build();

        CollectionResponse response = client.confirm().collect(request);

        assertThat(response.ptn()).isEqualTo("PTN-202605020800001");
        assertThat(response.status()).isEqualTo(PaymentStatusType.PENDING);
        assertThat(response.trid()).isEqualTo("ORDER-2026-05-02-0001");
        assertThat(response.tag()).isEqualTo("retail-front-desk");
        assertThat(response.agentBalance()).isEqualTo(new BigDecimal("1245.32"));
        assertThat(response.pin()).isNull();

        wireMock.verify(postRequestedFor(urlEqualTo("/v2/collectstd")));
    }

    @Test
    void collectKeepsStringPricesExact() {
        // 16777217 is the first integer a float cannot hold.
        stubCollect("{\"ptn\":\"PTN-1\",\"priceLocalCur\":\"16777217.00\",\"priceSystemCur\":\"25577.12\"}");

        CollectionResponse response = client.confirm().collect(anyRequest());

        assertThat(response.priceLocalCur()).isEqualTo(new BigDecimal("16777217.00"));
        assertThat(response.priceSystemCur()).isEqualTo(new BigDecimal("25577.12"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "2026-05-02T08:34:12Z",
            "2026-05-02T09:34:12+01:00",
            "2026-05-02T08:34:12+0000",
            "2026-05-02T08:34:12",
            "2026-05-02 08:34:12"})
    void collectReadsTimestampsWithAndWithoutOffset(String timestamp) {
        stubCollect("{\"ptn\":\"PTN-1\",\"timestamp\":\"" + timestamp + "\"}");

        assertThat(client.confirm().collect(anyRequest()).timestamp())
                .isEqualTo(OffsetDateTime.parse("2026-05-02T08:34:12Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOMETHING_NEW", "3"})
    void collectReadsStatusItDoesNotKnow(String status) {
        stubCollect("{\"ptn\":\"PTN-1\",\"status\":\"" + status + "\"}");

        CollectionResponse response = client.confirm().collect(anyRequest());

        assertThat(response.ptn()).isEqualTo("PTN-1");
        assertThat(response.status()).hasToString("UNKNOWN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{\"ptn\":null}", "{\"ptn\":\" \"}", "{\"respCode\":40602}",
            "<html>OK</html>", "{\"ptn\":\"PTN-1\",\"stat"})
    void collectRejectsSuccessWithoutPtn(String body) {
        stubCollect(body);

        assertThatThrownBy(() -> client.confirm().collect(anyRequest()))
                .isInstanceOf(SmobilpayException.class)
                .hasMessageContaining("may have been executed");
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v2/collectstd")));
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void collectOverABrokenConnectionSaysThePaymentMayHaveBeenExecuted(Fault fault) {
        wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd")).willReturn(aResponse().withFault(fault)));

        assertThatThrownBy(() -> client.confirm().collect(anyRequest()))
                .isExactlyInstanceOf(SmobilpayException.class)
                .hasMessageContaining("may have been executed")
                .hasCauseInstanceOf(IOException.class);
        // The payment must not be sent a second time behind the caller's back.
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v2/collectstd")));
    }

    @Test
    void collectTimeoutSaysThePaymentMayHaveBeenExecuted() {
        try (SmobilpayClient impatient = clientWithShortTimeout()) {
            impatient.tokens().accessToken();
            wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd"))
                    .willReturn(aResponse().withStatus(200).withFixedDelay(3000)));

            assertThatThrownBy(() -> impatient.confirm().collect(anyRequest()))
                    .isInstanceOf(SmobilpayTimeoutException.class)
                    .hasMessageContaining("may have been executed")
                    .hasCauseInstanceOf(HttpTimeoutException.class);
        }
    }

    @Test
    void failedTokenCallDoesNotSuggestThatThePaymentWasExecuted() {
        wireMock.stubFor(post(urlEqualTo("/oauth/token")).willReturn(aResponse().withStatus(503)));
        assertThatThrownBy(() -> client.confirm().collect(anyRequest()))
                .isInstanceOf(SmobilpayAuthException.class)
                .satisfies(t -> assertThat(t.getMessage()).doesNotContain("executed"));

        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(3000)));
        try (SmobilpayClient impatient = clientWithShortTimeout()) {
            assertThatThrownBy(() -> impatient.confirm().collect(anyRequest()))
                    .isInstanceOf(SmobilpayTimeoutException.class)
                    .satisfies(t -> assertThat(t.getMessage()).doesNotContain("executed"));
        }
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v2/collectstd")));
    }

    @Test
    void failedTokenRefreshAfterARejectedCollectDoesNotSuggestThatThePaymentWasExecuted() {
        client.tokens().accessToken();
        wireMock.stubFor(post(urlEqualTo("/oauth/token")).willReturn(aResponse().withStatus(503)));
        wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd")).willReturn(aResponse().withStatus(401)));

        assertThatThrownBy(() -> client.confirm().collect(anyRequest()))
                .isInstanceOf(SmobilpayAuthException.class)
                .satisfies(t -> assertThat(t.getMessage()).doesNotContain("executed"));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v2/collectstd")));
    }

    private SmobilpayClient clientWithShortTimeout() {
        return SmobilpayClient.create(SmobilpayConfig.builder()
                .baseUrl("http://localhost:" + wireMock.port())
                .credentials(PUBLIC_KEY, SECRET_KEY)
                .requestTimeout(Duration.ofMillis(500))
                .build());
    }

    @Test
    void collectGatewayTimeoutSaysThePaymentMayHaveBeenExecuted() {
        wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd"))
                .willReturn(aResponse().withStatus(504)
                        .withHeader("Content-Type", "text/html")
                        .withBody("<html>Gateway Time-out</html>")));

        assertThatThrownBy(() -> client.confirm().collect(anyRequest()))
                .isInstanceOf(SmobilpayApiException.class)
                .hasMessageContaining("may have been executed")
                .hasMessageContaining("/v2/verifytx")
                .hasMessageContaining("trid")
                .satisfies(t -> {
                    SmobilpayApiException e = (SmobilpayApiException) t;
                    assertThat(e.httpStatus()).isEqualTo(504);
                    assertThat(e.error()).isEmpty();
                    assertThat(e.rawBody()).isEqualTo("<html>Gateway Time-out</html>");
                });
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 500})
    void collectServerErrorKeepsTheEnvelopeAndSaysThePaymentMayHaveBeenExecuted(int status) {
        stubCollectError(status);

        assertThatThrownBy(() -> client.confirm().collect(anyRequest()))
                .isInstanceOf(SmobilpayApiException.class)
                .hasMessageContaining("may have been executed")
                .hasMessageContaining("Core unavailable")
                .satisfies(t -> {
                    SmobilpayApiException e = (SmobilpayApiException) t;
                    assertThat(e.httpStatus()).isEqualTo(status);
                    assertThat(e.error().orElseThrow().respCode()).isEqualTo(5001);
                    assertThat(e.rawBody()).contains("\"respCode\":5001");
                });
    }

    @Test
    void collectRejectionDoesNotSuggestThatThePaymentWasExecuted() {
        stubCollectError(400);

        assertThatThrownBy(() -> client.confirm().collect(anyRequest()))
                .isInstanceOf(SmobilpayApiException.class)
                .satisfies(t -> assertThat(t.getMessage())
                        .contains("Core unavailable")
                        .doesNotContain("executed", "verifytx"));
    }

    private void stubCollectError(int status) {
        wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd"))
                .willReturn(aResponse().withStatus(status)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"respCode\":5001,\"devMsg\":\"Core unavailable\"}")));
    }

    private static CollectionRequest anyRequest() {
        return CollectionRequest.builder(UUID.randomUUID(), "237699999999", "customer@example.com").build();
    }

    private void stubCollect(String body) {
        wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    @Test
    void collectThrowsOnQuoteExpired() {
        UUID quoteId = UUID.randomUUID();
        wireMock.stubFor(post(urlPathEqualTo("/v2/collectstd"))
                .willReturn(aResponse().withStatus(498)));

        CollectionRequest request = CollectionRequest.builder(quoteId, "237699999999", "customer@example.com").build();

        assertThatThrownBy(() -> client.confirm().collect(request))
                .isInstanceOf(SmobilpayApiException.class)
                .satisfies(t -> assertThat(((SmobilpayApiException) t).httpStatus()).isEqualTo(498));
    }
}
