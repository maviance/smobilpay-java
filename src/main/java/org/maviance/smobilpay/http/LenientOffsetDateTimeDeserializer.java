package org.maviance.smobilpay.http;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.datatype.jsr310.deser.InstantDeserializer;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * Tolerant Jackson deserializer for {@link OffsetDateTime}. Reads a date-time
 * without an offset ({@code 2026-05-02T08:34:12} or
 * {@code 2026-05-02 08:34:12}) as UTC, so that a payment response does not
 * become unreadable after the money moved. Everything else goes to the
 * standard {@code JavaTimeModule} deserializer.
 */
final class LenientOffsetDateTimeDeserializer extends JsonDeserializer<OffsetDateTime> {

    @Override
    public OffsetDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        if (p.hasToken(JsonToken.VALUE_STRING)) {
            try {
                return LocalDateTime.parse(p.getText().trim().replace(' ', 'T')).atOffset(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                // has an offset or is malformed: the standard deserializer decides
            }
        }
        return InstantDeserializer.OFFSET_DATE_TIME.deserialize(p, ctxt);
    }
}
