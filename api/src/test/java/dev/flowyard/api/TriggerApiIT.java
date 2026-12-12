package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** The {@code /triggers} contract (ADR 0008, test 19): CRUD, validation per field, preview, history, run links. */
class TriggerApiIT extends PostgresIT {

    private static final String MS = "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z";

    private static List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private ResponseEntity<String> exchange(HttpMethod method, String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    private String workflow() {
        String name = uniqueName("trig-wf");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(name)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        return name;
    }

    private String cron(String name, String workflow, String extra) {
        return """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s", "version": null}, "params": {"region": "eu"},
                 "description": "Load yesterday's orders",
                 "cron": {"expression": "0 2 * * *", "timezone": "Europe/Istanbul"%s}}""".formatted(name, workflow,
                extra);
    }

    @Test
    void cronTriggersHaveTheDocumentedShapeAndLifecycle() {
        String wf = workflow();
        String name = uniqueName("nightly");
        ResponseEntity<String> created = postJson("/triggers", cron(name, wf, ""));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode trigger = json(created);
        String id = trigger.path("id").asText();
        assertThat(created.getHeaders().getLocation()).hasToString("/triggers/" + id);
        assertThat(fields(trigger)).containsExactly("id", "name", "kind", "enabled", "description", "workflow",
                "params", "tenant", "priority", "cron", "webhook", "lastFiring", "createdAt", "updatedAt");
        assertThat(fields(trigger.path("cron"))).containsExactly("expression", "normalized", "timezone",
                "missedRunPolicy", "catchUpLimit", "nextFireAt");
        assertThat(trigger.path("cron").path("expression").asText()).isEqualTo("0 2 * * *");
        assertThat(trigger.path("cron").path("normalized").asText()).isEqualTo("0 0 2 * * *");
        assertThat(trigger.path("cron").path("missedRunPolicy").asText()).isEqualTo("RUN_ONCE");
        assertThat(trigger.path("cron").path("catchUpLimit").asInt()).isEqualTo(10);
        assertThat(trigger.path("cron").path("nextFireAt").asText()).matches(MS).endsWith("T23:00:00.000Z");
        assertThat(trigger.path("workflow").path("version").isNull()).isTrue();
        assertThat(trigger.path("webhook").isNull()).isTrue();
        assertThat(trigger.path("lastFiring").isNull()).isTrue();
        assertThat(trigger.path("createdAt").asText()).matches(MS);
        assertThat(trigger.has("secret")).isFalse();

        JsonNode detail = json(get("/triggers/" + id));
        assertThat(detail.path("upcoming")).hasSize(5);
        assertThat(detail.path("upcoming").get(0).asText()).isEqualTo(trigger.path("cron").path("nextFireAt").asText());

        JsonNode list = json(get("/triggers?workflow=" + wf));
        assertThat(fields(list)).containsExactly("items", "webhooksAvailable");
        assertThat(list.path("webhooksAvailable").asBoolean()).isTrue();
        assertThat(list.path("items")).hasSize(1);
        assertThat(list.path("items").get(0).has("upcoming")).isFalse();
        assertThat(get("/triggers?kind=NOPE").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<String> renamed = exchange(HttpMethod.PUT, "/triggers/" + id, cron(name + "-x", wf, ""));
        assertThat(renamed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(renamed).path("name").asText()).isEqualTo(name + "-x");
        assertThat(json(renamed).path("cron").path("nextFireAt")).isEqualTo(trigger.path("cron").path("nextFireAt"));
        JsonNode paused = json(postJson("/triggers/" + id + "/pause", ""));
        assertThat(paused.path("enabled").asBoolean()).isFalse();
        assertThat(json(get("/triggers/" + id)).path("upcoming")).isEmpty();
        assertThat(json(postJson("/triggers/" + id + "/resume", "")).path("enabled").asBoolean()).isTrue();

        assertThat(exchange(HttpMethod.DELETE, "/triggers/" + id, null).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<String> gone = get("/triggers/" + id);
        assertThat(gone.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(gone).path("type").asText()).isEqualTo("urn:flowyard:problem:not-found");
        for (String route : List.of("/pause", "/resume", "/fire", "/secret")) {
            assertThat(postJson("/triggers/" + id + route, "").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(get("/triggers/" + id + "/firings").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void webhookTriggersShowTheirSecretOnlyOnce() {
        String wf = workflow();
        ResponseEntity<String> created = postJson("/triggers", """
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"}, "params": {},
                 "webhook": {"bodyParam": "payload", "mappings": {"ref": "/ref", "sha": "/head_commit/id"},
                             "rateLimitPerMinute": 60}}""".formatted(uniqueName("on-push"), wf));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode trigger = json(created);
        String secret = trigger.path("secret").asText();
        assertThat(secret).startsWith("fys_").hasSize(47);
        assertThat(trigger.path("cron").isNull()).isTrue();
        JsonNode webhook = trigger.path("webhook");
        assertThat(fields(webhook)).containsExactly("path", "available", "secretReadable", "bodyParam", "mappings",
                "rateLimitPerMinute", "secretHint", "secretRevision", "secretRotatedAt", "previousSecretValidUntil");
        assertThat(webhook.path("path").asText()).isEqualTo("/hooks/" + trigger.path("id").asText());
        assertThat(webhook.path("available").asBoolean()).isTrue();
        assertThat(webhook.path("secretReadable").asBoolean()).isTrue();
        assertThat(webhook.path("secretHint").asText()).isEqualTo(secret.substring(secret.length() - 4));
        assertThat(webhook.path("secretRevision").asInt()).isEqualTo(1);
        assertThat(get("/triggers/" + trigger.path("id").asText()).getBody()).doesNotContain("fys_");
        JsonNode omitted = json(postJson("/triggers", """
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"}, "webhook": {"bodyParam": null}}"""
                .formatted(uniqueName("no-body"), wf)));
        assertThat(omitted.path("webhook").path("bodyParam").isNull()).isTrue();
        assertThat(omitted.path("webhook").path("rateLimitPerMinute").asInt()).isEqualTo(60);
        JsonNode defaulted = json(postJson("/triggers", """
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"}}""".formatted(uniqueName("dflt"), wf)));
        assertThat(defaulted.path("webhook").path("bodyParam").asText()).isEqualTo("payload");
        ResponseEntity<String> cronSecret = postJson("/triggers", cron(uniqueName("c"), wf, ""));
        assertThat(postJson("/triggers/" + json(cronSecret).path("id").asText() + "/secret", "").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    private void refused(String body, String detailStart) {
        ResponseEntity<String> response = postJson("/triggers", body);
        assertThat(response.getStatusCode()).as(body).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).path("detail").asText()).as(body).startsWith(detailStart);
    }

    /** ADR 0011, test 1a: strict definition parsing does not reach trigger bodies; a numeric string still binds. */
    @Test
    void aNumericStringVersionStillBinds() {
        String wf = workflow();
        ResponseEntity<String> response = postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s", "version": "1"},
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(json(response).path("workflow").path("version").asInt()).isEqualTo(1);
    }

    @Test
    void validationNamesTheField() {
        String wf = workflow();
        refused(cron("Bad Name", wf, ""), "name:");
        refused("""
                {"name": "x", "kind": "OTHER", "workflow": {"name": "%s"}}""".formatted(wf), "kind:");
        refused(cron(uniqueName("t"), "no-such-workflow", ""), "workflow.name:");
        refused("""
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s", "version": 99},
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf),
                "workflow.version:");
        refused("""
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}, "params": [1],
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf),
                "params:");
        refused("""
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}}""".formatted(uniqueName("t"), wf), "cron:");
        String base = """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}, "cron": %s}""";
        refused(base.formatted(uniqueName("t"), wf, "{\"expression\": \"61 * * * *\", \"timezone\": \"UTC\"}"),
                "cron.expression:");
        refused(base.formatted(uniqueName("t"), wf, "{\"expression\": \"*/5 * * * * *\", \"timezone\": \"UTC\"}"),
                "cron.expression: fires more often than every 10 s");
        refused(base.formatted(uniqueName("t"), wf, "{\"expression\": \"0 0 30 2 *\", \"timezone\": \"UTC\"}"),
                "cron.expression: never fires");
        refused(base.formatted(uniqueName("t"), wf, "{\"expression\": \"0 2 * * *\", \"timezone\": \"+02:00\"}"),
                "cron.timezone:");
        refused(base.formatted(uniqueName("t"), wf, "{\"expression\": \"0 2 * * *\", \"timezone\": \"UTC\", "
                + "\"missedRunPolicy\": \"SOMETIMES\"}"), "cron.missedRunPolicy:");
        refused(base.formatted(uniqueName("t"), wf, "{\"expression\": \"0 2 * * *\", \"timezone\": \"UTC\", "
                + "\"catchUpLimit\": 0}"), "cron.catchUpLimit:");
        String hook = """
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"}, "webhook": %s}""";
        refused(hook.formatted(uniqueName("t"), wf, "{\"mappings\": {\"ref\": \"ref\"}}"), "webhook.mappings.ref:");
        refused(hook.formatted(uniqueName("t"), wf, "{\"mappings\": {\"1bad\": \"/ref\"}}"), "webhook.mappings:");
        refused(hook.formatted(uniqueName("t"), wf, "{\"rateLimitPerMinute\": 0}"), "webhook.rateLimitPerMinute:");
        refused(hook.formatted(uniqueName("t"), wf, "{\"bodyParam\": \"1x\"}"), "webhook.bodyParam:");
        refused("""
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"},
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf), "cron:");
        refused(cron(uniqueName("t"), wf, ", \"unknown\": 1"), "cron.unknown: unknown field");

        String name = uniqueName("dup");
        assertThat(postJson("/triggers", cron(name, wf, "")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<String> duplicate = postJson("/triggers", cron(name, wf, ""));
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(duplicate).path("detail").asText()).contains("already taken");
        String id = json(get("/triggers?workflow=" + wf)).path("items").get(0).path("id").asText();
        ResponseEntity<String> kindChange = exchange(HttpMethod.PUT, "/triggers/" + id, """
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"}}""".formatted(name, wf));
        assertThat(kindChange.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(kindChange).path("detail").asText()).startsWith("kind:");
    }

    @Test
    void previewNormalizesAndExplainsRefusals() {
        JsonNode preview = json(postJson("/triggers/preview", """
                {"expression": "0 2 * * *", "timezone": "Europe/Istanbul", "count": 3}"""));
        assertThat(fields(preview)).containsExactly("normalized", "minIntervalSeconds", "nextFireTimes");
        assertThat(preview.path("normalized").asText()).isEqualTo("0 0 2 * * *");
        assertThat(preview.path("minIntervalSeconds").asLong()).isEqualTo(86_400);
        assertThat(preview.path("nextFireTimes")).hasSize(3);
        assertThat(preview.path("nextFireTimes").get(0).asText()).matches(MS).endsWith("T23:00:00.000Z");
        for (int i = 0; i < 2; i++) {
            ResponseEntity<String> refused = postJson("/triggers/preview", """
                    {"expression": "0,59 0,59 0,23 * * *", "timezone": "UTC"}""");
            assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(json(refused).path("detail").asText()).contains("23:59:59 -> 00:00:00 is 1 s");
        }
        assertThat(postJson("/triggers/preview", """
                {"expression": "0 2 * * *", "timezone": "UTC", "count": 21}""").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // Ordinary slots on both sides of a spring gap (review finding): 01:59:55 CET and 03:00:00 CEST are 5 s apart.
        ResponseEntity<String> gap = postJson("/triggers/preview", """
                {"expression": "0,55 0,59 1,3 * * *", "timezone": "Europe/Berlin"}""");
        assertThat(gap.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(gap).path("detail").asText()).contains("01:59:55 -> 03:00:00 is 5 s");
        assertThat(postJson("/triggers/preview", """
                {"expression": "0,55 0,59 1,3 * * *", "timezone": "UTC"}""").getStatusCode()).isEqualTo(HttpStatus.OK);
        String wf = workflow();
        ResponseEntity<String> created = postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"},
                 "cron": {"expression": "0,55 0,59 1,3 * * *", "timezone": "Europe/Berlin"}}"""
                .formatted(uniqueName("gap"), wf));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(created).path("detail").asText()).startsWith("cron.expression: fires more often");
    }

    @Test
    void fireNowHistoryPagingAndRunLinks() {
        String wf = workflow();
        String id = json(postJson("/triggers", cron(uniqueName("fire"), wf, ""))).path("id").asText();
        List<String> runs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ResponseEntity<String> fired = postJson("/triggers/" + id + "/fire", "{\"params\": {\"i\": " + i + "}}");
            assertThat(fired.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            JsonNode body = json(fired);
            assertThat(fields(body.path("firing"))).containsExactly("id", "triggerId", "source", "scheduledFor",
                    "firedAt", "outcome", "reason", "runId", "missedCount", "missedCountCapped", "leaderEpoch");
            assertThat(body.path("run").path("state").asText()).isEqualTo("RUNNING");
            runs.add(body.path("run").path("id").asText());
        }
        JsonNode page = json(get("/triggers/" + id + "/firings?limit=2"));
        assertThat(page.path("items")).hasSize(2);
        assertThat(page.path("items").get(0).path("runId").asText()).isEqualTo(runs.get(4));
        List<String> seen = new ArrayList<>();
        page.path("items").forEach(f -> seen.add(f.path("runId").asText()));
        while (!page.path("nextBeforeId").isNull()) {
            page = json(get("/triggers/" + id + "/firings?limit=2&beforeId=" + page.path("nextBeforeId").asLong()));
            page.path("items").forEach(f -> seen.add(f.path("runId").asText()));
        }
        assertThat(seen).containsExactlyElementsOf(runs.reversed());
        assertThat(get("/triggers/" + id + "/firings?limit=201").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        JsonNode run = json(get("/runs/" + runs.get(0)));
        assertThat(run.path("params").path("i").asInt()).isZero();
        assertThat(run.path("params").path("region").asText()).isEqualTo("eu");
        JsonNode link = run.path("trigger");
        assertThat(fields(link)).containsExactly("id", "name", "kind", "firingId", "source", "scheduledFor");
        assertThat(link.path("id").asText()).isEqualTo(id);
        assertThat(link.path("source").asText()).isEqualTo("MANUAL");
        assertThat(json(get("/runs?trigger=" + id)).path("total").asLong()).isEqualTo(5);
        String plain = json(postJson("/workflows/" + wf + "/runs", "{}")).path("id").asText();
        assertThat(json(get("/runs/" + plain)).path("trigger").isNull()).isTrue();
        JsonNode detail = json(get("/triggers/" + id));
        assertThat(detail.path("lastFiring").path("runId").asText()).isEqualTo(runs.get(4));
    }
}
