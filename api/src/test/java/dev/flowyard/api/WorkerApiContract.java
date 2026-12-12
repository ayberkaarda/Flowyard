package dev.flowyard.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The committed worker API contract ({@code schema/worker-api.openapi.json}, ADR 0012 test 14): validates requests
 * and responses of the test client against it, and lists its operations for the route comparison.
 */
final class WorkerApiContract {

    static final Path DOCUMENT = Path.of("..", "schema", "worker-api.openapi.json");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNode DOC = load();
    private static final Map<String, JsonSchema> SCHEMAS = new ConcurrentHashMap<>();

    private WorkerApiContract() {
    }

    private static JsonNode load() {
        try {
            return MAPPER.readTree(Files.readString(DOCUMENT));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static JsonNode document() {
        return DOC;
    }

    /** {@code POST <path template>} for every operation of the document. */
    static Set<String> operations() {
        Set<String> out = new LinkedHashSet<>();
        Iterator<Map.Entry<String, JsonNode>> paths = DOC.path("paths").fields();
        while (paths.hasNext()) {
            Map.Entry<String, JsonNode> path = paths.next();
            path.getValue().fieldNames().forEachRemaining(m -> out.add(m.toUpperCase(java.util.Locale.ROOT) + " " + path.getKey()));
        }
        return out;
    }

    /** The path template of a concrete path ({@code /worker/v1/tasks/<id>/logs} to {@code .../{taskId}/logs}). */
    static String template(String path) {
        return path.replaceAll("/tasks/[^/]+/", "/tasks/{taskId}/");
    }

    /** Validates a request body; null bodies are not checked. */
    static void validateRequest(String path, JsonNode body) {
        if (body == null) {
            return;
        }
        JsonNode schema = DOC.path("paths").path(template(path)).path("post").path("requestBody").path("content")
                .path("application/json").path("schema");
        check("request of " + path, schema, body);
    }

    /** Validates a response body against the schema the document gives its status. */
    static void validateResponse(String path, int status, JsonNode body) {
        JsonNode response = DOC.path("paths").path(template(path)).path("post").path("responses")
                .path(Integer.toString(status));
        if (response.isMissingNode()) {
            throw new AssertionError("the contract has no " + status + " response for " + path);
        }
        JsonNode content = response.path("content");
        if (content.isMissingNode() || content.isEmpty()) {
            return;
        }
        JsonNode schema = content.elements().next().path("schema");
        check(status + " response of " + path, schema, body);
    }

    private static void check(String what, JsonNode schemaRef, JsonNode value) {
        String ref = schemaRef.path("$ref").asText();
        JsonSchema schema = SCHEMAS.computeIfAbsent(ref, r -> {
            String defs = DOC.path("components").path("schemas").toString().replace("#/components/schemas/", "#/$defs/");
            try {
                ObjectNode root = MAPPER.createObjectNode();
                root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
                root.set("$defs", MAPPER.readTree(defs));
                root.put("$ref", r.replace("#/components/schemas/", "#/$defs/"));
                return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(root);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        Set<ValidationMessage> errors = schema.validate(value);
        if (!errors.isEmpty()) {
            throw new AssertionError(what + " does not match the contract: " + errors + "\n" + value);
        }
    }
}
