package org.maviance.smobilpay.api;

import org.maviance.smobilpay.SmobilpayApiException;
import org.maviance.smobilpay.SmobilpayException;
import org.maviance.smobilpay.http.HttpTransport;
import org.maviance.smobilpay.model.CollectionRequest;
import org.maviance.smobilpay.model.CollectionResponse;

import java.util.Objects;

/**
 * Execute payment collections against a previously-issued quote. Backed by
 * the partner spec {@code Confirm} tag.
 */
public final class ConfirmApi {

    private static final String MAY_HAVE_EXECUTED = "The payment may have been executed,"
            + " check /v2/verifytx by trid before paying again. ";

    private final HttpTransport transport;

    public ConfirmApi(HttpTransport transport) {
        this.transport = transport;
    }

    /**
     * {@code POST /v2/collectstd} — execute a payment collection against
     * a valid (unexpired) quote.
     *
     * <p>A {@code 498} response indicates the quote has expired; re-quote
     * before retrying.
     *
     * <p>A timeout, a lost response, a {@code 408}, a {@code 5xx} or a
     * response without a {@code ptn} does not prove that the payment was
     * rejected. Look it up by {@code trid} with
     * {@link VerifyApi#verifyTransaction(String, String)} before paying again.
     *
     * @return the response, always with a {@code ptn}
     */
    public CollectionResponse collect(CollectionRequest request) {
        Objects.requireNonNull(request, "request");
        CollectionResponse response;
        try {
            response = transport.post("/v2/collectstd", request, CollectionResponse.class);
        } catch (SmobilpayApiException e) {
            if (e.httpStatus() == 408 || e.httpStatus() >= 500) {
                throw new SmobilpayApiException(MAY_HAVE_EXECUTED + e.getMessage(), e);
            }
            throw e;
        }
        if (response == null || response.ptn() == null || response.ptn().isBlank()) {
            throw new SmobilpayException(MAY_HAVE_EXECUTED + "The response to POST /v2/collectstd has no ptn");
        }
        return response;
    }
}
