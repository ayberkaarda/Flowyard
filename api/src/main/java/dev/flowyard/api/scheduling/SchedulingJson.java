package dev.flowyard.api.scheduling;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.module.SimpleModule;
import dev.flowyard.api.web.StrictInteger;
import dev.flowyard.common.workflow.Scheduling;
import java.io.IOException;

/**
 * Reads a definition's {@code scheduling} block strictly (ADR 0010): {@code tenant} a string, {@code priority} a JSON
 * integer, without Jackson's default coercion of {@code 9.7} or {@code "7"}. The common module has no Jackson, so the
 * rule lives here, registered on the application's mapper. Unknown members follow {@code FAIL_ON_UNKNOWN_PROPERTIES}:
 * refused in a posted definition, skipped when stored rows are read leniently (ADR 0011).
 */
final class SchedulingJson {

    private SchedulingJson() {
    }

    static SimpleModule module() {
        return new SimpleModule("flowyard-scheduling").addDeserializer(Scheduling.class, new JsonDeserializer<>() {
            @Override
            public Scheduling deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                JsonNode node = p.readValueAsTree();
                if (node == null || !node.isObject()) {
                    return (Scheduling) ctxt.reportInputMismatch(Scheduling.class, "scheduling: expected an object");
                }
                for (java.util.Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
                    String name = names.next();
                    if (!name.equals("tenant") && !name.equals("priority")) {
                        // Throws UnrecognizedPropertyException (path scheduling.<name>) when unknown properties fail,
                        // as for definitions posted to the API; skips it when stored rows are read leniently.
                        ctxt.handleUnknownProperty(p, this, Scheduling.class, name);
                    }
                }
                JsonNode tenant = node.get("tenant");
                if (tenant != null && !tenant.isNull() && !tenant.isTextual()) {
                    return (Scheduling) ctxt.reportInputMismatch(Scheduling.class,
                            "scheduling.tenant: expected a string");
                }
                return new Scheduling(tenant == null || tenant.isNull() ? null : tenant.textValue(),
                        StrictInteger.of(node.get("priority"), "scheduling.priority", ctxt));
            }
        });
    }
}
