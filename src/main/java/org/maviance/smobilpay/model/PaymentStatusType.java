package org.maviance.smobilpay.model;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * Payment processing status.
 *
 * <p>Note: when the request header {@code x-api-version: 3.0.0} is set, the
 * server rewrites {@code SUCCESS} to {@code PENDING} on
 * {@link CollectionResponse#status()}. Subsequent calls to
 * {@code /v2/historystd} or {@code /v2/verifytx} return the final status
 * once the payment clears.
 *
 * <p>{@link #PENDING}, {@link #DEBITED}, {@link #INPROCESS},
 * {@link #UNDERINVESTIGATION} and {@link #UNKNOWN} are not final: keep polling
 * {@code /v2/verifytx}, and do not treat them as success or failure.
 */
public enum PaymentStatusType {
    REVERSED,
    PENDING,
    ERRORED,
    SUCCESS,
    DEBITED,
    INPROCESS,
    UNDERINVESTIGATION,
    ERROREDREFUNDED,
    /** A status this client version does not know. Not final. */
    @JsonEnumDefaultValue
    UNKNOWN
}
