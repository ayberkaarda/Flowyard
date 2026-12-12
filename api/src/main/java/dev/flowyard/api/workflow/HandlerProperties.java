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
        // Blank entries are ignored: an empty FLOWYARD_HANDLERS_KNOWN (as docker-compose.yml passes by default) means
        // the built-in set.
        Set<String> listed = known == null ? Set.of() : known.stream().filter(n -> n != null && !n.isBlank())
                .map(String::strip).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<String> names = new LinkedHashSet<>(listed.isEmpty() ? BuiltInHandlers.NAMES : listed);
        if (additional != null) {
            additional.stream().filter(n -> n != null && !n.isBlank()).map(String::strip).forEach(names::add);
        }
        return names;
    }
}
