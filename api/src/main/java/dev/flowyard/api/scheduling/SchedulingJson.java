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
 * rule lives here, registered on the application's mapper. Unknown fields are ignored like elsewhere in definitions.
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
