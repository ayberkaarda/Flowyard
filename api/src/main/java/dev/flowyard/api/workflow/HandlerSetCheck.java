package dev.flowyard.api.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.workflow.BuiltInHandlers;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * At startup with a handler set other than the built-in one, warns once about stored workflows whose latest version
 * uses a handler outside it (ADR 0012, N8). Such runs are refused at creation ({@code HANDLER_UNAVAILABLE}); the
 * warning only says so early. It never stops the API: old data that cannot run must not take the API down.
 */
@Component
class HandlerSetCheck {

    private static final Logger log = LoggerFactory.getLogger(HandlerSetCheck.class);
    private static final String LATEST = """
            SELECT DISTINCT ON (name) name, definition::text AS definition
            FROM workflow_def ORDER BY name, version DESC""";

    private final JdbcClient jdbc;
    private final HandlerProperties handlers;
    private final ObjectMapper mapper;

    HandlerSetCheck(JdbcClient jdbc, HandlerProperties handlers, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.handlers = handlers;
        this.mapper = mapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    void warnAboutUnavailableHandlers() {
        Set<String> effective = handlers.effective();
        if (effective.containsAll(BuiltInHandlers.NAMES)) {
            return;
        }
        List<String> affected = new ArrayList<>();
        try {
            jdbc.sql(LATEST).query((rs, row) -> {
                Set<String> missing = new TreeSet<>();
                JsonNode tasks;
                try {
                    tasks = mapper.readTree(rs.getString("definition")).path("tasks");
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    return null;
                }
                for (JsonNode task : tasks) {
                    String handler = task.path("handler").asText();
                    if (!effective.contains(handler)) {
                        missing.add(handler);
                    }
                }
                if (!missing.isEmpty()) {
                    affected.add(rs.getString("name") + " " + missing);
                }
                return null;
            }).list();
        } catch (RuntimeException e) {
            log.debug("Could not check stored workflows against the handler set: {}", e.getMessage());
            return;
        }
        if (!affected.isEmpty()) {
            log.warn("The handler set {} does not cover {} stored workflow(s); their runs are refused with "
                    + "HANDLER_UNAVAILABLE: {}", effective, affected.size(), String.join("; ", affected));
        }
    }
}
