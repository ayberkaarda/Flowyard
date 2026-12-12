package dev.flowyard.api.workflow;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.LogicalType;
import dev.flowyard.api.web.MalformedBodyException;
import dev.flowyard.api.web.ProblemHandler;
import dev.flowyard.common.workflow.WorkflowDefinition;
import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Reads the body of {@code POST /workflows} strictly (ADR 0011): duplicate member names, scalar coercion in the
 * definition's own fields and content after the definition are refused, and a root-level {@code $schema} string is
 * accepted and dropped.
 *
 * <p>It works on a copy of the application's mapper, so it keeps the registered modules ({@code SchedulingJson}) and
 * the {@code spring.jackson} settings; the strict settings belong to the copy only. Other routes, stored rows and
 * webhook payloads keep the shared mapper.
 */
@Component
public class DefinitionReader {

    /** The root member editors use to find a schema; never stored. */
    public static final String SCHEMA_MEMBER = "$schema";

    private static final Pattern DUPLICATE = Pattern.compile("Duplicate field '(.*)'");

    private final ObjectMapper mapper;

    public DefinitionReader(ObjectMapper springMapper) {
        this.mapper = strict(springMapper);
    }

    /** A copy of {@code base} with the definition rules: no duplicate members, no scalar coercion. */
    static ObjectMapper strict(ObjectMapper base) {
        ObjectMapper copy = base.copy();
        copy.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        copy.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        copy.coercionConfigFor(LogicalType.Integer)
                .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail);
        return copy;
    }

    /** The definition in {@code body}; a malformed body is a {@link MalformedBodyException} naming the path. */
    public WorkflowDefinition read(byte[] body) {
        JsonNode tree;
        try {
            tree = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        } catch (MismatchedInputException e) {
            throw new MalformedBodyException(e.getOriginalMessage() != null
                    && e.getOriginalMessage().startsWith("Trailing token")
                    ? "unexpected content after the definition" : ProblemHandler.describe(e), e);
        } catch (StreamReadException e) {
            throw new MalformedBodyException(describeRead(e), e);
        } catch (IOException e) {
            throw new MalformedBodyException(ProblemHandler.describe(e), e);
        }
        if (tree == null || tree.isMissingNode()) {
            throw new MalformedBodyException("request body is missing or is not valid JSON", null);
        }
        if (tree instanceof ObjectNode root && root.has(SCHEMA_MEMBER)) {
            if (!root.get(SCHEMA_MEMBER).isTextual()) {
                throw new MalformedBodyException(SCHEMA_MEMBER + ": value has the wrong JSON type", null);
            }
            root.remove(SCHEMA_MEMBER);
        }
        try {
            return mapper.treeToValue(tree, WorkflowDefinition.class);
        } catch (JsonProcessingException e) {
            throw new MalformedBodyException(ProblemHandler.describe(e), e);
        }
    }

    /** A duplicate member as {@code path: duplicate field}; any other read error as the problem handler says it. */
    static String describeRead(StreamReadException e) {
        Matcher duplicate = DUPLICATE.matcher(e.getOriginalMessage() == null ? "" : e.getOriginalMessage());
        if (duplicate.matches() && e.getProcessor() instanceof JsonParser parser) {
            String path = objectPath(parser.getParsingContext());
            String member = duplicate.group(1);
            return (path.isEmpty() ? member : path + "." + member) + ": duplicate field";
        }
        return ProblemHandler.describe(e);
    }

    /** The path of the object {@code context} belongs to, in the API's syntax ({@code tasks[0].input}). */
    static String objectPath(JsonStreamContext context) {
        StringBuilder path = new StringBuilder();
        for (JsonStreamContext c = context; c != null && c.getParent() != null; c = c.getParent()) {
            JsonStreamContext parent = c.getParent();
            String segment = parent.inArray() ? "[" + parent.getCurrentIndex() + "]"
                    : parent.inObject() ? "." + parent.getCurrentName() : "";
            path.insert(0, segment);
        }
        return path.length() > 0 && path.charAt(0) == '.' ? path.substring(1) : path.toString();
    }
}
