package org.maviance.smobilpay.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.maviance.smobilpay.SmobilpayAuthException;
import org.maviance.smobilpay.SmobilpayConfig;
import org.maviance.smobilpay.SmobilpayException;
import org.maviance.smobilpay.SmobilpayTimeoutException;
import org.maviance.smobilpay.http.HttpTransport;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Mints, caches, and refreshes OAuth 2.0 access tokens via the Smobilpay
 * {@code POST /oauth/token} endpoint using the {@code client_credentials}
 * grant.
 *
 * <p>Tokens are cached in memory and reused until {@code now + skew >=
 * expiresAt}, then a fresh one is minted. Thread-safe: all callers that need
 * a new token at the same time wait for one shared request and get its result,
 * success or failure. The request runs on its own thread, so interrupting one
 * waiting caller does not affect the others.
 */
public final class OAuth2TokenManager {

    private static final String TOKEN_PATH = "/oauth/token";
    private static final String GRANT_BODY = "grant_type=client_credentials";

    private final HttpClient httpClient;
    private final ObjectMapper jsonMapper;
    private final SmobilpayConfig config;
    private final Clock clock;

    private volatile OAuth2Token current;
    private FutureTask<OAuth2Token> inFlight; // guarded by this

    public OAuth2TokenManager(HttpClient httpClient, ObjectMapper jsonMapper, SmobilpayConfig config) {
        this(httpClient, jsonMapper, config, Clock.systemUTC());
    }

    /** Constructor for tests — accepts an injectable clock. */
    public OAuth2TokenManager(HttpClient httpClient,
                              ObjectMapper jsonMapper,
                              SmobilpayConfig config,
                              Clock clock) {
        this.httpClient = httpClient;
        this.jsonMapper = jsonMapper;
        this.config = config;
        this.clock = clock;
    }

    /**
     * Returns a valid bearer token, minting one if the cache is empty or
     * the cached token is within {@link SmobilpayConfig#tokenRefreshSkew()} of
     * expiry. Blocks while minting; safe for concurrent callers.
     */
    public String accessToken() {
        return replaceRejected(null);
    }

    /**
     * Returns a token to use after the server rejected {@code rejectedToken}
     * with a 401. If another caller already replaced it, that valid token is
     * returned; otherwise the rejected token is dropped and a fresh one minted.
     */
    public String replaceRejected(String rejectedToken) {
        FutureTask<OAuth2Token> mint;
        synchronized (this) {
            if (current != null && current.accessToken().equals(rejectedToken)) {
                current = null;
            }
            if (current != null && !current.isExpired(clock.instant(), config.tokenRefreshSkew())) {
                return current.accessToken();
            }
            mint = joinOrStartMint();
        }
        return await(mint);
    }

    /** Forces a fresh mint, replacing any cached token. Exposed for diagnostics. */
    public String refresh() {
        FutureTask<OAuth2Token> mint;
        synchronized (this) {
            mint = joinOrStartMint();
        }
        return await(mint);
    }

    /** Current cached token, if any. {@code null} until first {@link #accessToken()} call. */
    public OAuth2Token cachedToken() {
        return current;
    }

    /** Call only while holding the lock on {@code this}. */
    private FutureTask<OAuth2Token> joinOrStartMint() {
        if (inFlight == null) {
            FutureTask<OAuth2Token> mint = new FutureTask<>(this::mintAndCache);
            Thread thread = new Thread(mint, "smobilpay-token-mint");
            thread.setDaemon(true);
            thread.start();
            inFlight = mint;
        }
        return inFlight;
    }

    private OAuth2Token mintAndCache() throws InterruptedException {
        OAuth2Token minted = null;
        try {
            minted = mintToken(clock.instant());
            return minted;
        } finally {
            synchronized (this) {
                if (minted != null) {
                    current = minted;
                }
                inFlight = null;
            }
        }
    }

    private static String await(FutureTask<OAuth2Token> mint) {
        try {
            return mint.get().accessToken();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SmobilpayAuthException(0, null,
                    "Interrupted while calling /oauth/token", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new SmobilpayAuthException(0, null,
                    "Failed to call /oauth/token: " + e.getCause(), e.getCause());
        }
    }

    private OAuth2Token mintToken(Instant issuedAt) throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(tokenUri())
                .timeout(config.requestTimeout())
                .header("Authorization", basicAuthHeader())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GRANT_BODY))
                .build();

        HttpResponse<String> resp;
        try {
            resp = HttpTransport.send(httpClient, request, config.requestTimeout());
        } catch (HttpTimeoutException e) {
            // Covers connect and response timeouts (body included) on the token endpoint. Surface
            // as the same typed subtype as API-call timeouts so a single
            // catch (SmobilpayTimeoutException) covers every timeout source.
            throw new SmobilpayTimeoutException(
                    "OAuth token request timed out after " + config.requestTimeout()
                            + ": " + e.getMessage(), config.requestTimeout(), e);
        } catch (IOException e) {
            throw new SmobilpayAuthException(0, null,
                    "Failed to call /oauth/token: " + e.getMessage(), e);
        }

        int status = resp.statusCode();
        String body = resp.body();
        if (status < 200 || status >= 300) {
            String oauthError = tryReadOAuthErrorCode(body);
            throw new SmobilpayAuthException(status, oauthError,
                    "OAuth token mint failed (HTTP " + status + ")"
                            + (oauthError != null ? ", error=" + oauthError : ""));
        }

        return parseTokenResponse(body, issuedAt);
    }

    private OAuth2Token parseTokenResponse(String body, Instant issuedAt) {
        JsonNode node;
        try {
            node = jsonMapper.readTree(body);
        } catch (IOException e) {
            // Neither message nor cause: Jackson quotes the body, which can hold the bearer.
            throw new SmobilpayAuthException(200, null, "OAuth token response was not valid JSON");
        }
        JsonNode accessTokenNode = node.get("access_token");
        JsonNode expiresInNode = node.get("expires_in");
        if (accessTokenNode == null || accessTokenNode.isNull() || accessTokenNode.asText().isEmpty()) {
            throw new SmobilpayAuthException(200, null,
                    "OAuth token response missing required field 'access_token'");
        }
        if (!accessTokenNode.asText().chars().allMatch(c -> c > ' ' && c < 0x7f)) {
            // The JDK would reject it as a header value and quote it in the exception.
            throw new SmobilpayAuthException(200, null,
                    "OAuth token response has an invalid 'access_token'");
        }
        String tokenType = node.hasNonNull("token_type") ? node.get("token_type").asText() : "Bearer";
        return new OAuth2Token(accessTokenNode.asText(), tokenType, expiresAt(issuedAt, expiresInNode));
    }

    /** {@code expires_in} must be a positive number or numeric string. */
    private static Instant expiresAt(Instant issuedAt, JsonNode expiresIn) {
        if (expiresIn != null && (expiresIn.isNumber() || expiresIn.isTextual())) {
            try {
                BigDecimal seconds = new BigDecimal(expiresIn.asText());
                BigDecimal max = BigDecimal.valueOf(Instant.MAX.getEpochSecond() - issuedAt.getEpochSecond());
                if (seconds.signum() > 0 && seconds.compareTo(max) <= 0) {
                    return issuedAt.plusSeconds(seconds.longValue());
                }
            } catch (NumberFormatException ignored) {
                // not a number: rejected below
            }
        }
        throw new SmobilpayAuthException(200, null,
                "OAuth token response has no valid 'expires_in' (expected a positive number)");
    }

    private String tryReadOAuthErrorCode(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        try {
            JsonNode n = jsonMapper.readTree(body);
            if (n.hasNonNull("error")) {
                return n.get("error").asText();
            }
        } catch (IOException ignored) {
            // body wasn't JSON
        }
        return null;
    }

    private URI tokenUri() {
        String base = config.baseUrl().toString();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        try {
            return new URI(base + TOKEN_PATH);
        } catch (URISyntaxException e) {
            throw new SmobilpayException("Invalid OAuth token URI: " + base + TOKEN_PATH, e);
        }
    }

    private String basicAuthHeader() {
        String creds = config.publicKey() + ":" + config.secretKey();
        String encoded = Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
        return "Basic " + encoded;
    }
}
