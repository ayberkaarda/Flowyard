package dev.flowyard.api.workflow;

import dev.flowyard.common.workflow.BuiltInHandlers;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Handler names accepted by workflow validation.
 *
 * @param known      replaces the built-in set when non-empty ({@code flowyard.handlers.known})
 * @param additional added to the effective set ({@code flowyard.handlers.additional})
 */
@ConfigurationProperties(prefix = "flowyard.handlers")
public record HandlerProperties(Set<String> known, Set<String> additional) {

    public Set<String> effective() {
        Set<String> names = new LinkedHashSet<>(known == null || known.isEmpty() ? BuiltInHandlers.NAMES : known);
        if (additional != null) {
            names.addAll(additional);
        }
        return names;
    }
}
