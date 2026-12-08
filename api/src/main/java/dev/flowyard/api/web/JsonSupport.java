package dev.flowyard.api.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/** Conversion between jsonb column text and Jackson values. */
@Component
public class JsonSupport {

    private final ObjectMapper mapper;
    private final ObjectMapper compact;

    public JsonSupport(ObjectMapper mapper) {
        this.mapper = mapper;
        this.compact = mapper.copy().setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);
    }

    /** Serializes a value for a jsonb column, omitting null properties; null stays null. */
    public String write(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return compact.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("value is not serializable as JSON", e);
        }
    }

    public JsonNode tree(String json) {
        if (json == null) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored JSON is unreadable", e);
        }
    }

    /**
     * Reads JSON this application stored earlier. Unknown properties are ignored so rows written by a newer
     * or older schema version stay readable.
     */
    public <T> T readStored(String json, Class<T> type) {
        try {
            return mapper.readerFor(type).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored JSON is unreadable as " + type.getSimpleName(), e);
        }
    }
}
