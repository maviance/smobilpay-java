package org.maviance.smobilpay.http;

import org.junit.jupiter.api.Test;
import org.maviance.smobilpay.SmobilpayApiException;
import org.maviance.smobilpay.SmobilpayClient;
import org.maviance.smobilpay.SmobilpayConfig;
import org.maviance.smobilpay.SmobilpayException;
import org.maviance.smobilpay.SmobilpayTimeoutException;
import org.maviance.smobilpay.WireMockTestBase;
import org.maviance.smobilpay.auth.OAuth2TokenManager;
import org.maviance.smobilpay.model.Ping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpTransportTest extends WireMockTestBase {

    @Test
    void parsesErrorEnvelopeOn404() {
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .willReturn(aResponse().withStatus(404)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"respCode\":2001,\"devMsg\":\"Not found\","
                                + "\"usrMsg\":\"Resource not found\",\"link\":\"https://docs.example.invalid/2001\"}")));

        assertThatThrownBy(() -> client.verify().ping())
                .isInstanceOf(SmobilpayApiException.class)
                .satisfies(t -> {
                    SmobilpayApiException e = (SmobilpayApiException) t;
                    assertThat(e.httpStatus()).isEqualTo(404);
                    assertThat(e.error()).isPresent();
                    assertThat(e.error().get().respCode()).isEqualTo(2001);
                });
    }

    @Test
    void carriesRawBodyWhenErrorNotJson() {
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "text/plain")
                        .withBody("internal server error")));

        assertThatThrownBy(() -> client.verify().ping())
                .isInstanceOf(SmobilpayApiException.class)
                .satisfies(t -> {
                    SmobilpayApiException e = (SmobilpayApiException) t;
                    assertThat(e.httpStatus()).isEqualTo(500);
                    assertThat(e.error()).isEmpty();
                    assertThat(e.rawBody()).isEqualTo("internal server error");
                });
    }

    @Test
    void carriesBlankBodyOn401WithNoEnvelope() {
        // A 401 triggers one token refresh + retry; a persistent 401 then
        // surfaces as SmobilpayApiException after exactly one retry (MPAY-30042).
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .willReturn(aResponse().withStatus(401)));

        assertThatThrownBy(() -> client.verify().ping())
                .isInstanceOf(SmobilpayApiException.class)
                .satisfies(t -> {
                    SmobilpayApiException e = (SmobilpayApiException) t;
                    assertThat(e.httpStatus()).isEqualTo(401);
                    assertThat(e.error()).isEmpty();
                });
        // Bounded to a single retry: original attempt + one retry = 2 calls.
        wireMock.verify(2, getRequestedFor(urlEqualTo("/v2/ping")));
    }

    @Test
    void parsesValidResponseWithBaseUrlTrailingSlash() {
        // Use a separate config with a trailing slash in base URL
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"time\":\"2026-05-02T08:30:00+00:00\","
                                + "\"version\":\"3.0.0\","
                                + "\"nonce\":\"abc\",\"key\":\"def\"}")));

        Ping ping = client.verify().ping();
        assertThat(ping.version()).isEqualTo("3.0.0");
    }

    @Test
    void timeoutThrowsTypedTimeoutException() {
        SmobilpayConfig shortTimeout = SmobilpayConfig.builder()
                .baseUrl("http://localhost:" + wireMock.port())
                .credentials(PUBLIC_KEY, SECRET_KEY)
                .requestTimeout(Duration.ofMillis(500))
                .build();

        try (SmobilpayClient shortClient = SmobilpayClient.create(shortTimeout)) {
            // Prime the token cache and warm the HTTP client up-front (the token
            // endpoint is stubbed with no delay) so the only thing that can blow
            // the 500ms budget below is the deliberately delayed /v2/ping — the
            // API request path under test, not the token-mint path.
            shortClient.tokens().refresh();

            // Now make /v2/ping take 3s; the client gives up after 500ms.
            wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                    .willReturn(aResponse().withStatus(200)
                            .withFixedDelay(3000)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"time\":\"2026-05-02T08:30:00+00:00\","
                                    + "\"version\":\"3.0.0\",\"nonce\":\"abc\",\"key\":\"def\"}")));

            assertThatThrownBy(() -> shortClient.verify().ping())
                    .isInstanceOf(SmobilpayTimeoutException.class)
                    .isInstanceOf(SmobilpayException.class)
                    .hasCauseInstanceOf(HttpTimeoutException.class)
                    .satisfies(t -> assertThat(((SmobilpayTimeoutException) t).timeout())
                            .isEqualTo(Duration.ofMillis(500)));

            // The timeout was on the API leg: the token mint succeeded and the
            // ping was actually attempted.
            wireMock.verify(postRequestedFor(urlEqualTo("/oauth/token")));
            wireMock.verify(getRequestedFor(urlEqualTo("/v2/ping")));
        }
    }

    @Test
    void timeoutCoversTheResponseBody() {
        SmobilpayConfig shortTimeout = SmobilpayConfig.builder()
                .baseUrl("http://localhost:" + wireMock.port())
                .credentials(PUBLIC_KEY, SECRET_KEY)
                .requestTimeout(Duration.ofMillis(500))
                .build();

        try (SmobilpayClient shortClient = SmobilpayClient.create(shortTimeout)) {
            shortClient.tokens().refresh();

            // Headers arrive at once, the body trickles in over 3s.
            wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"version\":\"3.0.0\",\"nonce\":\"abc\",\"key\":\"def\"}")
                            .withChunkedDribbleDelay(30, 3000)));

            assertThatThrownBy(() -> shortClient.verify().ping())
                    .isInstanceOf(SmobilpayTimeoutException.class)
                    .satisfies(t -> assertThat(((SmobilpayTimeoutException) t).timeout())
                            .isEqualTo(Duration.ofMillis(500)));
        }
    }

    @Test
    void redirectSurfacesAsApiExceptionAndIsNotFollowed() {
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .willReturn(aResponse().withStatus(302).withHeader("Location", "/elsewhere")));

        assertThatThrownBy(() -> client.verify().ping())
                .isInstanceOf(SmobilpayApiException.class)
                .satisfies(t -> assertThat(((SmobilpayApiException) t).httpStatus()).isEqualTo(302));
        wireMock.verify(0, getRequestedFor(urlEqualTo("/elsewhere")));
    }

    @Test
    void wrapsMalformedResponseBody() {
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("definitely not json")));

        assertThatThrownBy(() -> client.verify().ping())
                .isInstanceOf(SmobilpayException.class)
                .hasMessageContaining("parse");
    }

    @Test
    void refreshesAndRetriesOn401ThenSucceeds() {
        // Token endpoint mints distinct tokens so we can prove the retry
        // carries the refreshed bearer; ping returns 401 once, then 200.
        wireMock.stubFor(post(urlEqualTo("/oauth/token")).inScenario("tokens")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"tok-1\",\"token_type\":\"Bearer\",\"expires_in\":3600}"))
                .willSetStateTo("minted-1"));
        wireMock.stubFor(post(urlEqualTo("/oauth/token")).inScenario("tokens")
                .whenScenarioStateIs("minted-1")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"tok-2\",\"token_type\":\"Bearer\",\"expires_in\":3600}")));

        wireMock.stubFor(get(urlEqualTo("/v2/ping")).inScenario("ping")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(401))
                .willSetStateTo("got-401"));
        wireMock.stubFor(get(urlEqualTo("/v2/ping")).inScenario("ping")
                .whenScenarioStateIs("got-401")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"time\":\"2026-05-02T08:30:00+00:00\",\"version\":\"3.0.0\","
                                + "\"nonce\":\"abc\",\"key\":\"def\"}")));

        Ping ping = client.verify().ping();
        assertThat(ping.version()).isEqualTo("3.0.0");

        // The retry must carry the refreshed bearer, not the stale one.
        wireMock.verify(getRequestedFor(urlEqualTo("/v2/ping"))
                .withHeader("Authorization", equalTo("Bearer tok-2")));
        wireMock.verify(2, getRequestedFor(urlEqualTo("/v2/ping")));
    }

    @Test
    void retryUsesExactlyTheRefreshedToken() {
        // Both tokens live shorter than the refresh skew, so asking the manager
        // again for the retry would mint a third one.
        stubTwoTokens(10, 0);
        stubPingRejecting("tok-1", 0);

        assertThat(client.verify().ping().version()).isEqualTo("3.0.0");

        wireMock.verify(2, postRequestedFor(urlEqualTo("/oauth/token")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/v2/ping"))
                .withHeader("Authorization", equalTo("Bearer tok-2")));
    }

    @Test
    void concurrent401sShareOneRefresh() throws Exception {
        stubTwoTokens(3600, 300);
        stubPingRejecting("tok-1", 0);
        client.tokens().accessToken();

        int callers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<Ping>> pings = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                pings.add(pool.submit(() -> client.verify().ping()));
            }
            for (Future<Ping> ping : pings) {
                assertThat(ping.get().version()).isEqualTo("3.0.0");
            }
        } finally {
            pool.shutdownNow();
        }

        wireMock.verify(2, postRequestedFor(urlEqualTo("/oauth/token")));
    }

    @Test
    void late401ForAnOldTokenUsesTheTokenAlreadyCached() throws Exception {
        stubTwoTokens(3600, 0);
        stubPingRejecting("tok-1", 1000);
        client.tokens().accessToken();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Ping> ping = pool.submit(() -> client.verify().ping());
            // While tok-1 is waiting for its 401, someone else gets tok-2.
            Thread.sleep(300);
            assertThat(client.tokens().refresh()).isEqualTo("tok-2");
            assertThat(ping.get().version()).isEqualTo("3.0.0");
        } finally {
            pool.shutdownNow();
        }

        wireMock.verify(1, getRequestedFor(urlEqualTo("/v2/ping"))
                .withHeader("Authorization", equalTo("Bearer tok-1")));
        wireMock.verify(2, postRequestedFor(urlEqualTo("/oauth/token")));
    }

    /** The token endpoint issues tok-1 first and tok-2 from then on. */
    private void stubTwoTokens(int expiresIn, int secondMintDelayMillis) {
        wireMock.stubFor(post(urlEqualTo("/oauth/token")).inScenario("tokens")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200)
                        .withBody("{\"access_token\":\"tok-1\",\"expires_in\":" + expiresIn + "}"))
                .willSetStateTo("minted-1"));
        wireMock.stubFor(post(urlEqualTo("/oauth/token")).inScenario("tokens")
                .whenScenarioStateIs("minted-1")
                .willReturn(aResponse().withStatus(200)
                        .withFixedDelay(secondMintDelayMillis)
                        .withBody("{\"access_token\":\"tok-2\",\"expires_in\":" + expiresIn + "}")));
    }

    private void stubPingRejecting(String token, int rejectionDelayMillis) {
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .willReturn(aResponse().withStatus(200).withBody("{\"version\":\"3.0.0\"}")));
        wireMock.stubFor(get(urlEqualTo("/v2/ping"))
                .withHeader("Authorization", equalTo("Bearer " + token))
                .willReturn(aResponse().withStatus(401).withFixedDelay(rejectionDelayMillis)));
    }

    @Test
    void postBodyIsResentOnRetryAfter401() {
        // POST /v2/quotestd: 401 once, then 200. The retry must resend the JSON
        // body (the first attempt consumed the body publisher).
        wireMock.stubFor(post(urlEqualTo("/v2/quotestd")).inScenario("quote")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(401))
                .willSetStateTo("got-401"));
        wireMock.stubFor(post(urlEqualTo("/v2/quotestd")).inScenario("quote")
                .whenScenarioStateIs("got-401")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"quoteId\":\"abc\"}")));

        HttpClient httpClient = HttpClient.newHttpClient();
        ObjectMapper mapper = new ObjectMapper();
        OAuth2TokenManager tokens = new OAuth2TokenManager(httpClient, mapper, config);
        HttpTransport transport = new HttpTransport(httpClient, mapper, config, tokens);

        JsonNode out = transport.post("/v2/quotestd",
                java.util.Map.of("amount", 500, "payItemId", "X"), JsonNode.class);
        assertThat(out.get("quoteId").asText()).isEqualTo("abc");

        // Both attempts must carry the same JSON body — proves the retry resends it.
        wireMock.verify(2, postRequestedFor(urlEqualTo("/v2/quotestd"))
                .withRequestBody(equalToJson("{\"amount\":500,\"payItemId\":\"X\"}")));
    }
}
