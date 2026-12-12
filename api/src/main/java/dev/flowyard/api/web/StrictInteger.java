package dev.flowyard.api.web;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import java.io.IOException;

/**
 * An {@code Integer} field that accepts only a JSON integer or null: no coercion of {@code 9.7}, {@code 9.0} or
 * {@code "7"}, which Jackson accepts by default. A mismatch is a {@code 400} naming the field (ADR 0010: priority is
 * an integer from 0 to 9 everywhere it is set).
 */
public class StrictInteger extends JsonDeserializer<Integer> {

    @Override
    public Integer deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        if (p.currentToken() == JsonToken.VALUE_NUMBER_INT && p.getNumberType() == JsonParser.NumberType.INT) {
            return p.getIntValue();
        }
        return (Integer) ctxt.handleUnexpectedToken(Integer.class, p.currentToken(), p,
                "expected an integer");
    }

    /** Reads an integer node strictly; for hand-written deserializers. */
    public static Integer of(com.fasterxml.jackson.databind.JsonNode node, String field, DeserializationContext ctxt)
            throws IOException {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isInt()) {
            return (Integer) ctxt.reportInputMismatch(Integer.class, "%s: expected an integer", field);
        }
        return node.intValue();
    }
}
