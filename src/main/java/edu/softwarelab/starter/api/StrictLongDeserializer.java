package edu.softwarelab.starter.api;

import java.io.IOException;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonDeserializer;

/**
 * Accepts JSON integer tokens only for signed 64-bit transfer amounts.
 *
 * <p>Jackson's default integral deserializers may coerce a decimal JSON number
 * such as 12.5 to a Java long when float-to-int coercion is enabled. The API
 * contract requires an integer token, so this deserializer rejects decimals,
 * strings, and values outside the signed 64-bit range.
 */
public final class StrictLongDeserializer extends JsonDeserializer<Long> {

    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            throw JsonMappingException.from(
                    parser, "amount must be a JSON integer in the signed 64-bit range");
        }
        try {
            return parser.getLongValue();
        } catch (com.fasterxml.jackson.core.exc.InputCoercionException ex) {
            throw JsonMappingException.from(
                    parser, "amount must be a JSON integer in the signed 64-bit range", ex);
        }
    }
}
