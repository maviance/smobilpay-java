package org.maviance.smobilpay.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.maviance.smobilpay.SmobilpayAuthException;
import org.maviance.smobilpay.SmobilpayConfig;
import org.maviance.smobilpay.SmobilpayException;
import org.maviance.smobilpay.SmobilpayTimeoutException;
import org.maviance.smobilpay.http.JsonMapper;

import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OAuth2TokenManagerTest {

    private static final String PUBLIC_KEY = "SMOBILPAYAGENT";
    private static final String SECRET_KEY = "BA875F70-D6EF-633D-0783-D0538F9BAF91";

    private WireMockServer wireMock;
    private HttpClient httpClient;
    private ObjectMapper mapper;
    private SmobilpayConfig config;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(options().dynamicPort());
        wireMock.start();
        httpClient = HttpClient.newHttpClient();
        mapper = JsonMapper.create();
        config = SmobilpayConfig.builder()
                .baseUrl("http://localhost:" + wireMock.port())
                .credentials(PUBLIC_KEY, SECRET_KEY)
                .requestTimeout(Duration.ofSeconds(5))
                .tokenRefreshSkew(Duration.ofSeconds(30))
                .build();
    }

    @AfterEach
    void tearDown() {
        wireMock.stop();
    }

    @Test
    void mintsTokenWithBasicAuthAndFormBody() {
        stubTokenSuccess(3600, "jwt-1");

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);

        String token = manager.accessToken();

        assertThat(token).isEqualTo("jwt-1");
        wireMock.verify(postRequestedFor(urlEqualTo("/oauth/token"))
                .withHeader("Authorization", equalTo(expectedBasicAuthHeader()))
                .withHeader("Content-Type", equalTo("application/x-www-form-urlencoded"))
                .withRequestBody(equalTo("grant_type=client_credentials")));
    }

    @Test
    void cachesTokenAcrossCallsUntilExpiry() {
        stubTokenSuccess(3600, "jwt-cached");
        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);

        manager.accessToken();
        manager.accessToken();
        manager.accessToken();

        wireMock.verify(1, postRequestedFor(urlEqualTo("/oauth/token")));
    }

    @Test
    void refreshesExpiredToken() {
        Instant t0 = Instant.parse("2026-05-26T10:00:00Z");
        Clock fakeClock = new MutableClock(t0);

        // First mint: short-lived token (60s)
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"first\",\"token_type\":\"Bearer\",\"expires_in\":60}")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config, fakeClock);
        String first = manager.accessToken();
        assertThat(first).isEqualTo("first");

        // Advance past expiry (60s) — refresh-skew is 30s, so at 35s after issuance the cache should already be considered expired
        ((MutableClock) fakeClock).advance(Duration.ofSeconds(40));
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"second\",\"token_type\":\"Bearer\",\"expires_in\":3600}")));

        String second = manager.accessToken();
        assertThat(second).isEqualTo("second");
        wireMock.verify(2, postRequestedFor(urlEqualTo("/oauth/token")));
    }

    @Test
    void refreshForcesMintEvenWhenCacheValid() {
        stubTokenSuccess(3600, "first");
        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        manager.accessToken();

        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"forced\",\"token_type\":\"Bearer\",\"expires_in\":3600}")));

        String forced = manager.refresh();
        assertThat(forced).isEqualTo("forced");
        wireMock.verify(2, postRequestedFor(urlEqualTo("/oauth/token")));
    }

    @Test
    void wrapsInvalidClientAs401SmobilpayAuthException() {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(401)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"invalid_client\"}")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class)
                .satisfies(e -> {
                    SmobilpayAuthException ae = (SmobilpayAuthException) e;
                    assertThat(ae.httpStatus()).isEqualTo(401);
                    assertThat(ae.oauthError()).isEqualTo("invalid_client");
                });
    }

    @Test
    void wrapsUnsupportedGrantTypeAs400() {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"unsupported_grant_type\"}")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class)
                .satisfies(e -> {
                    SmobilpayAuthException ae = (SmobilpayAuthException) e;
                    assertThat(ae.httpStatus()).isEqualTo(400);
                    assertThat(ae.oauthError()).isEqualTo("unsupported_grant_type");
                });
    }

    @Test
    void rejectsMissingAccessTokenInResponse() {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"token_type\":\"Bearer\",\"expires_in\":3600}")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class)
                .hasMessageContaining("access_token");
    }

    @Test
    void rejectsMissingExpiresInResponse() {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"abc\",\"token_type\":\"Bearer\"}")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class)
                .hasMessageContaining("expires_in");
    }

    @Test
    void rejectsNonJsonResponseBody() {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/plain")
                        .withBody("not json")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class);
    }

    @Test
    void wrapsTokenEndpointTimeoutAsTimeoutException() {
        // Token endpoint takes 3s to respond; the client gives up after 500ms.
        SmobilpayConfig shortTimeout = SmobilpayConfig.builder()
                .baseUrl("http://localhost:" + wireMock.port())
                .credentials(PUBLIC_KEY, SECRET_KEY)
                .requestTimeout(Duration.ofMillis(500))
                .build();
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withFixedDelay(3000)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"abc\",\"token_type\":\"Bearer\",\"expires_in\":3600}")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, shortTimeout);

        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayTimeoutException.class)
                .isInstanceOf(SmobilpayException.class)
                .satisfies(t -> assertThat(((SmobilpayTimeoutException) t).timeout())
                        .isEqualTo(Duration.ofMillis(500)));
    }

    @Test
    void stalledTokenBodyTimesOutAndClosesTheConnection() throws Exception {
        // The server sends headers and one byte of the body, then nothing more.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Boolean> closedByClient = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(10_000);
                    InputStream in = socket.getInputStream();
                    socket.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{".getBytes(StandardCharsets.US_ASCII));
                    in.transferTo(java.io.OutputStream.nullOutputStream());
                    return true;
                } catch (java.net.SocketTimeoutException e) {
                    return false;
                } catch (java.io.IOException e) {
                    return true; // connection reset by the client
                }
            });
            SmobilpayConfig shortTimeout = SmobilpayConfig.builder()
                    .baseUrl("http://127.0.0.1:" + server.getLocalPort())
                    .credentials(PUBLIC_KEY, SECRET_KEY)
                    .requestTimeout(Duration.ofMillis(500))
                    .build();
            OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, shortTimeout);

            assertThat(CompletableFuture.supplyAsync(manager::accessToken))
                    .failsWithin(Duration.ofSeconds(5))
                    .withThrowableOfType(ExecutionException.class)
                    .withCauseInstanceOf(SmobilpayTimeoutException.class);
            assertThat(closedByClient.get(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void redirectSurfacesAsAuthExceptionAndIsNotFollowed() {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse().withStatus(307).withHeader("Location", "/elsewhere")));

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class)
                .satisfies(e -> assertThat(((SmobilpayAuthException) e).httpStatus()).isEqualTo(307));
        wireMock.verify(0, postRequestedFor(urlEqualTo("/elsewhere")));
    }

    @Test
    void concurrentCallersShareOneFailedMint() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse().withStatus(503).withFixedDelay(1000)));
        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);

        int callers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                // Mix first mints with forced refreshes: they share a request too.
                results.add(pool.submit(i % 2 == 0 ? manager::accessToken : manager::refresh));
            }
            for (Future<String> result : results) {
                assertThat(result).failsWithin(Duration.ofSeconds(5))
                        .withThrowableOfType(ExecutionException.class)
                        .withCauseInstanceOf(SmobilpayAuthException.class);
            }
        } finally {
            pool.shutdownNow();
        }
        wireMock.verify(1, postRequestedFor(urlEqualTo("/oauth/token")));

        // The failure is not cached: the next caller starts a new request.
        stubTokenSuccess(3600, "after-failure");
        assertThat(manager.accessToken()).isEqualTo("after-failure");
    }

    @Test
    void interruptedCallerDoesNotFailTheOthers() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(1000)
                        .withBody("{\"access_token\":\"shared\",\"expires_in\":3600}")));
        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);

        CompletableFuture<Throwable> firstFailure = new CompletableFuture<>();
        Thread first = new Thread(() -> {
            try {
                manager.accessToken();
                firstFailure.complete(null);
            } catch (RuntimeException e) {
                firstFailure.complete(e);
            }
        });
        first.start();
        Thread.sleep(200);
        CompletableFuture<String> second = CompletableFuture.supplyAsync(manager::accessToken);
        Thread.sleep(200);
        first.interrupt();

        assertThat(firstFailure.get(5, TimeUnit.SECONDS)).isInstanceOf(SmobilpayAuthException.class);
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo("shared");
        wireMock.verify(1, postRequestedFor(urlEqualTo("/oauth/token")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"3600\"", "3600.5"})
    void acceptsPositiveNumericExpiresIn(String expiresIn) {
        Instant t0 = Instant.parse("2026-05-26T10:00:00Z");
        stubTokenBody("{\"access_token\":\"abc\",\"expires_in\":" + expiresIn + "}");

        OAuth2TokenManager manager =
                new OAuth2TokenManager(httpClient, mapper, config, Clock.fixed(t0, ZoneOffset.UTC));
        manager.accessToken();

        assertThat(manager.cachedToken().expiresAt()).isEqualTo(t0.plusSeconds(3600));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "\"-3600\"", "\"\"", "\"soon\"", "true", "null", "{}",
            "9223372036854775807", "\"99999999999999999999\"", "1e400", "\"1e999999999\""})
    void rejectsInvalidExpiresIn(String expiresIn) {
        stubTokenBody("{\"access_token\":\"abc\",\"expires_in\":" + expiresIn + "}");

        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class)
                .hasMessageContaining("expires_in");
    }

    @Test
    void errorsNeverContainTheResponseBody() {
        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);

        // Not JSON, a rejected request that echoes a token, and a token that
        // cannot be sent as a header value.
        stubTokenBody("the-bearer");
        assertNotLeaked(manager);
        wireMock.stubFor(post(urlEqualTo("/oauth/token")).willReturn(aResponse().withStatus(500)
                .withBody("{\"error\":\"server_error\",\"access_token\":\"the-bearer\"}")));
        assertNotLeaked(manager);
        stubTokenBody("{\"access_token\":\"the-bearer\\nx\",\"expires_in\":3600}");
        assertNotLeaked(manager);
    }

    private static void assertNotLeaked(OAuth2TokenManager manager) {
        assertThatThrownBy(manager::accessToken)
                .isInstanceOf(SmobilpayAuthException.class)
                .satisfies(e -> {
                    StringWriter trace = new StringWriter();
                    e.printStackTrace(new PrintWriter(trace, true));
                    assertThat(trace.toString()).doesNotContain("the-bearer");
                });
    }

    private void stubTokenBody(String body) {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse().withStatus(200).withBody(body)));
    }

    @Test
    void cachedTokenStartsNull() {
        OAuth2TokenManager manager = new OAuth2TokenManager(httpClient, mapper, config);
        assertThat(manager.cachedToken()).isNull();
    }

    private void stubTokenSuccess(int expiresIn, String token) {
        wireMock.stubFor(post(urlEqualTo("/oauth/token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\",\"expires_in\":"
                                + expiresIn + "}")));
    }

    private String expectedBasicAuthHeader() {
        String creds = PUBLIC_KEY + ":" + SECRET_KEY;
        return "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) { this.now = start; }

        void advance(Duration d) { now = now.plus(d); }

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
