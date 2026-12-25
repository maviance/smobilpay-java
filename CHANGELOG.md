# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [3.2.0] - 2026-12-25

Full rewrite of the client against the **Smobilpay partner API v3.2.0**. The
client major version is aligned with the API version it targets, so this
release jumps from the `1.x` line directly to `3.2.0`.

> **Breaking:** HMAC request signing has been removed. Partners that still
> require HMAC must remain on the legacy **1.x** line (git tag `1.1.0`), which
> predates this `org.maviance:smobilpay-java-client` artifact and is unaffected
> by this release.

### Removed

- **HMAC request signing (BREAKING).** The legacy HMAC authentication scheme
  is no longer supported. All requests now authenticate via OAuth 2.0 only.

### Added

- **OAuth 2.0 `client_credentials` authentication.** The client mints, caches,
  and refreshes a bearer token automatically from `POST /oauth/token`.
- **JSON request bodies.** Confirmation and related calls send JSON payloads.
- **Pre-payment account validation** via `GET /v2/validate`.
- **`SmobilpayTimeoutException`.** Request timeouts now surface as a typed
  subtype of `SmobilpayException` (carrying the configured timeout) instead of
  a generic transport error, so callers can handle timeouts distinctly. The
  timeout covers the complete exchange, response body included, for API and
  token calls.
- **All payment statuses.** `PaymentStatusType` knows `DEBITED`, `INPROCESS`,
  `UNDERINVESTIGATION` and `ERROREDREFUNDED`, and reads any other value as
  `UNKNOWN`. `PENDING`, `DEBITED`, `INPROCESS`, `UNDERINVESTIGATION` and
  `UNKNOWN` are not final: keep polling `GET /v2/verifytx`.

### Changed

- **Artifact renamed (BREAKING).** Coordinates are now
  `org.maviance:smobilpay-java-client`.
- Requires **Java 17 or newer** at build and runtime.
- HTTP transport now uses the JDK's built-in `java.net.http.HttpClient`; the
  only third-party runtime dependencies are Jackson Databind and SLF4J.
- **Money is `BigDecimal` (BREAKING).** All amount, price, balance, limit,
  penalty and commission fields are exact decimals instead of `Float` or
  `Double`.
- **HTTPS only (BREAKING).** The base URL must be an absolute https URL without
  user info, query or fragment. Plain http is accepted only for `localhost`,
  `127.0.0.1` and `[::1]`.
- **Redirects are never followed.** A custom `HttpClient` that follows them is
  rejected.
- `collect()` and `quote()` throw when a success response has no `ptn` or
  `quoteId`. When the answer to `collect()` is lost or unusable, or is HTTP 408
  or 5xx, the message says that the payment may have been executed and must be
  looked up by `trid` first.
- `verifyServiceNumber()` throws when the response is neither true nor false.
- Date-times without an offset are read as UTC.

### Fixed

- **Reactive OAuth 401 refresh.** A `401` on a secured request now forces a
  single token refresh and retries the request once, instead of surfacing
  immediately as a `SmobilpayApiException`. Recovers from server-side token
  expiry, clock drift, and revocation that proactive (clock-based) refresh
  cannot detect. Bounded to one retry (MPAY-30042). Concurrent callers share one
  token request, and a token that another caller already renewed is reused.
- **Token handling.** The bearer no longer appears in `OAuth2Token.toString()`,
  in its JSON form or in token error messages. `expires_in` may be a numeric
  string; a missing, non-positive or oversized value raises
  `SmobilpayAuthException`.

## [1.1.0] - 2025-01-24

- Added `cdata`, `tag`, and `errorCode` fields; dependency fixes.
- Published under legacy coordinates `io.swagger:swagger-java-client` (the
  generated-client artifact name), not `org.maviance:smobilpay-java-client`.

## [1.0.0] - 2021-06-16

- Initial public release (HMAC-authenticated client).
- Published under legacy coordinates `com.maviance.app:s3p-java-client`.

[3.2.0]: https://github.com/maviance/smobilpay-java/releases/tag/3.2.0
[1.1.0]: https://github.com/maviance/smobilpay-java/releases/tag/1.1.0
[1.0.0]: https://github.com/maviance/smobilpay-java/releases/tag/1.0.0
