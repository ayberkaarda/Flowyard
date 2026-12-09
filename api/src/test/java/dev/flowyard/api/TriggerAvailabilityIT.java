package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Webhooks exist only with enforced operator authentication and a secret key (ADR 0008, test 15), and the trigger
 * settings are validated at startup (test 19). Each mode is its own application context on the shared database.
 */
class TriggerAvailabilityIT {

    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    private static ConfigurableApplicationContext start(String... extra) {
        List<String> properties = new ArrayList<>(List.of(
                "server.port=0",
                "spring.datasource.url=" + PostgresIT.POSTGRES.getJdbcUrl(),
                "spring.datasource.username=" + PostgresIT.POSTGRES.getUsername(),
                "spring.datasource.password=" + PostgresIT.POSTGRES.getPassword(),
                "flowyard.scheduler.enabled=false",
                "flowyard.events.enabled=false",
                "flowyard.leader.enabled=false",
                "flowyard.management.port=-1"));
        properties.addAll(List.of(extra));
        for (String key : List.of("flowyard.security.api-token=", "flowyard.triggers.secret-key=")) {
            if (properties.stream().noneMatch(p -> p.startsWith(key))) {
                properties.add(key);
            }
        }
        return new SpringApplicationBuilder(FlowyardApiApplication.class)
                .run(properties.stream().map(p -> "--" + p).toArray(String[]::new));
    }

    private static int port(ConfigurableApplicationContext context) {
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    private HttpResponse<String> call(ConfigurableApplicationContext context, String method, String path, String body,
            boolean token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port(context) + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (token) {
            request.header("Authorization", "Bearer " + TestAuth.TOKEN);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void unavailable(ConfigurableApplicationContext context, boolean token, String workflow, String hookId)
            throws Exception {
        HttpResponse<String> create = call(context, "POST", "/triggers", """
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"}}""".formatted(
                "x-" + UUID.randomUUID().toString().substring(0, 8), workflow), token);
        assertThat(create.statusCode()).isEqualTo(400);
        assertThat(create.body()).contains("FLOWYARD_TRIGGERS_SECRET_KEY");
        assertThat(call(context, "POST", "/hooks/" + hookId, "{}", false).statusCode()).isEqualTo(404);
        assertThat(call(context, "POST", "/triggers/" + hookId + "/secret", null, token).statusCode()).isEqualTo(409);
        assertThat(call(context, "POST", "/triggers/" + hookId + "/fire", null, token).statusCode()).isEqualTo(409);
        JsonNode list = mapper.readTree(call(context, "GET", "/triggers", null, token).body());
        assertThat(list.path("webhooksAvailable").asBoolean()).isFalse();
        for (JsonNode item : list.path("items")) {
            if (item.path("id").asText().equals(hookId)) {
                assertThat(item.path("webhook").path("available").asBoolean()).isFalse();
            }
        }
        // Cron triggers work in every mode.
        assertThat(call(context, "POST", "/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"},
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(
                "c-" + UUID.randomUUID().toString().substring(0, 8), workflow), token).statusCode()).isEqualTo(201);
    }

    @Test
    void webhooksNeedEnforcedAuthenticationAndASecretKey() throws Exception {
        String workflow = "avail-" + UUID.randomUUID().toString().substring(0, 8);
        String hookId;
        try (ConfigurableApplicationContext enabled = start(TestAuth.TOKEN_PROPERTY,
                TestAuth.WEBHOOK_KEY_PROPERTY)) {
            assertThat(call(enabled, "POST", "/workflows", """
                    {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(workflow), true)
                    .statusCode()).isEqualTo(201);
            HttpResponse<String> created = call(enabled, "POST", "/triggers", """
                    {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"}}""".formatted(
                    "h-" + UUID.randomUUID().toString().substring(0, 8), workflow), true);
            assertThat(created.statusCode()).isEqualTo(201);
            hookId = mapper.readTree(created.body()).path("id").asText();
            assertThat(call(enabled, "POST", "/hooks/" + hookId, "{}", false).statusCode()).isEqualTo(401);
            assertThat(mapper.readTree(call(enabled, "GET", "/triggers", null, true).body())
                    .path("webhooksAvailable").asBoolean()).isTrue();
        }
        try (ConfigurableApplicationContext enforcedWithoutKey = start(TestAuth.TOKEN_PROPERTY)) {
            unavailable(enforcedWithoutKey, true, workflow, hookId);
        }
        try (ConfigurableApplicationContext anonymous = start("flowyard.security.allow-anonymous=true")) {
            unavailable(anonymous, false, workflow, hookId);
        }
        try (ConfigurableApplicationContext anonymousWithKey = start("flowyard.security.allow-anonymous=true",
                TestAuth.WEBHOOK_KEY_PROPERTY)) {
            unavailable(anonymousWithKey, false, workflow, hookId);
        }
    }

    @Test
    void triggersCanBeSwitchedOffAndBadSettingsRefuseToStart() throws Exception {
        try (ConfigurableApplicationContext off = start(TestAuth.TOKEN_PROPERTY, TestAuth.WEBHOOK_KEY_PROPERTY,
                "flowyard.triggers.enabled=false")) {
            assertThat(call(off, "GET", "/triggers", null, true).statusCode()).isEqualTo(404);
            assertThat(call(off, "POST", "/hooks/" + UUID.randomUUID(), "{}", false).statusCode()).isEqualTo(404);
        }
        assertThatThrownBy(() -> start(TestAuth.TOKEN_PROPERTY, "flowyard.triggers.misfire-threshold=20s"))
                .hasStackTraceContaining("misfire-threshold");
        assertThatThrownBy(() -> start(TestAuth.TOKEN_PROPERTY, "flowyard.triggers.secret-key=c2hvcnQ="))
                .hasStackTraceContaining("32 random bytes");
        assertThatThrownBy(() -> start(TestAuth.TOKEN_PROPERTY,
                "flowyard.triggers.secret-key=Zmxvd3lhcmQtZXhhbXBsZS1rZXktZG8tbm90LXVzZSE="))
                .hasStackTraceContaining("example");
    }
}
