package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.scheduling.SchedulingRepository;
import dev.flowyard.api.scheduling.SchedulingSampler;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The API side of fair scheduling (ADR 0010): resolution of tenant and priority (tests 14 and 16), re-run inheritance
 * and the request hash across the upgrade (13, 15), weights, and the sampler behind {@code GET /scheduling} (21).
 */
class SchedulingApiIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private SchedulingSampler sampler;

    @Autowired
    private SchedulingRepository samples;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM scheduling_tenant WHERE tenant LIKE 'it-%'");
    }

    private String register(String scheduling) {
        String name = uniqueName("sched");
        String body = "{\"name\": \"" + name + "\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\"}, "
                + "{\"key\": \"b\", \"handler\": \"echo\", \"dependsOn\": [\"a\"]}]"
                + (scheduling == null ? "" : ", \"scheduling\": " + scheduling) + "}";
        ResponseEntity<String> response = postJson("/workflows", body);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
        return name;
    }

    private JsonNode start(String workflow, String body) {
        ResponseEntity<String> response = postJson("/workflows/" + workflow + "/runs", body);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.CREATED);
        return json(response);
    }

    private List<String> taskKeys(UUID runId) {
        return jdbc.queryForList("SELECT DISTINCT tenant || ':' || priority FROM task_instance WHERE run_id = ?",
                String.class, runId);
    }

    private ResponseEntity<String> put(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);
    }

    // ---- 14. Resolution order for API runs; 16. RUN_CREATED carries scheduling ----

    @Test
    void requestOverDefinitionOverWorkflowName() {
        String plain = register(null);
        JsonNode run = start(plain, "{}");
        assertThat(run.path("tenant").asText()).isEqualTo(plain);
        assertThat(run.path("priority").asInt()).isEqualTo(5);
        assertThat(taskKeys(UUID.fromString(run.path("id").asText()))).containsExactly(plain + ":5");

        String withBlock = register("{\"tenant\": \"it-team\", \"priority\": 7}");
        run = start(withBlock, null);
        assertThat(run.path("tenant").asText()).isEqualTo("it-team");
        assertThat(run.path("priority").asInt()).isEqualTo(7);
        UUID runId = UUID.fromString(run.path("id").asText());
        assertThat(taskKeys(runId)).containsExactly("it-team:7");

        run = start(withBlock, "{\"priority\": 2}");
        assertThat(run.path("tenant").asText()).isEqualTo("it-team");
        assertThat(run.path("priority").asInt()).isEqualTo(2);
        run = start(withBlock, "{\"tenant\": \"it-other\", \"priority\": 9}");
        assertThat(run.path("tenant").asText()).isEqualTo("it-other");
        assertThat(taskKeys(UUID.fromString(run.path("id").asText()))).containsExactly("it-other:9");

        for (String bad : List.of("{\"priority\": 10}", "{\"priority\": -1}", "{\"tenant\": \"no spaces\"}",
                "{\"tenant\": \"-dash-first\"}", "{\"priority\": 9.7}", "{\"priority\": 7.0}",
                "{\"priority\": \"7\"}")) {
            assertThat(postJson("/workflows/" + withBlock + "/runs", bad).getStatusCode()).as(bad)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(postJson("/workflows", "{\"name\": \"" + uniqueName("bad") + "\", \"tasks\": [{\"key\": \"a\", "
                + "\"handler\": \"echo\"}], \"scheduling\": {\"priority\": 12}}").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        for (String bad : List.of("{\"priority\": 7.5}", "{\"priority\": \"7\"}", "{\"tenant\": 3}")) {
            assertThat(postJson("/workflows", "{\"name\": \"" + uniqueName("bad") + "\", \"tasks\": [{\"key\": "
                    + "\"a\", \"handler\": \"echo\"}], \"scheduling\": " + bad + "}").getStatusCode()).as(bad)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        // The runs list filters by tenant and shows both fields.
        JsonNode listed = json(get("/runs?tenant=it-team"));
        assertThat(listed.path("items")).isNotEmpty();
        listed.path("items").forEach(item -> assertThat(item.path("tenant").asText()).isEqualTo("it-team"));
        assertThat(listed.path("items").get(0).has("priority")).isTrue();
        assertThat(get("/runs?tenant=bad%20key").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        String created = jdbc.queryForObject("""
                SELECT data->'scheduling' FROM (
                    SELECT data FROM run_history_inbox WHERE run_id = ? AND kind = 'RUN_CREATED'
                    UNION ALL SELECT data FROM run_history WHERE run_id = ? AND kind = 'RUN_CREATED') e""",
                String.class, runId, runId);
        assertThat(created).contains("\"tenant\": \"it-team\"").contains("\"priority\": 7");
    }

    // ---- 14. Triggers ----

    @Test
    void triggerValuesOverrideTheDefinitionAndWebhookMappingsCannotTargetThem() {
        String wf = register("{\"tenant\": \"it-def\", \"priority\": 3}");
        ResponseEntity<String> created = postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}, "tenant": "it-trig", "priority": 8,
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf));
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.CREATED);
        JsonNode trigger = json(created);
        assertThat(trigger.path("tenant").asText()).isEqualTo("it-trig");
        assertThat(trigger.path("priority").asInt()).isEqualTo(8);
        String id = trigger.path("id").asText();
        assertThat(postJson("/triggers/" + id + "/fire", "{}").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID runId = jdbc.queryForObject("SELECT run_id FROM trigger_firing WHERE trigger_id = ?::uuid "
                + "AND run_id IS NOT NULL", UUID.class, id);
        assertThat(jdbc.queryForObject("SELECT tenant || ':' || priority FROM run WHERE id = ?", String.class, runId))
                .isEqualTo("it-trig:8");

        // Only the priority set: the tenant comes from the definition.
        ResponseEntity<String> partial = postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}, "priority": 1,
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf));
        String partialId = json(partial).path("id").asText();
        assertThat(json(partial).path("tenant").isNull()).isTrue();
        assertThat(postJson("/triggers/" + partialId + "/fire", "{}").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(jdbc.queryForObject("SELECT r.tenant || ':' || r.priority FROM run r JOIN trigger_firing f "
                + "ON f.run_id = r.id WHERE f.trigger_id = ?::uuid", String.class, partialId)).isEqualTo("it-def:1");

        assertThat(postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}, "priority": "8",
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}, "priority": 11,
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("t"), wf)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        for (String target : List.of("tenant", "priority")) {
            ResponseEntity<String> refused = postJson("/triggers", """
                    {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"},
                     "webhook": {"mappings": {"%s": "/x"}}}""".formatted(uniqueName("w"), wf, target));
            assertThat(refused.getStatusCode()).as(target).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(refused.getBody()).contains("cannot be mapped");
        }
    }

    // ---- 13 and 15. Re-run: inheritance, override, and the hash of keys stored before the upgrade ----

    @Test
    void rerunsInheritOrOverrideAndKeepOldKeysMatching() {
        String wf = register("{\"tenant\": \"it-src\", \"priority\": 6}");
        UUID source = UUID.fromString(start(wf, "{}").path("id").asText());
        // Bring the source to rest.
        jdbc.update("UPDATE task_instance SET state = 'SUCCEEDED' WHERE run_id = ?", source);
        jdbc.update("UPDATE run SET state = 'SUCCEEDED', finished_at = now() WHERE id = ?", source);

        ResponseEntity<String> inherited = rerun(source, "{\"fromTask\": \"b\"}", "k-1");
        assertThat(inherited.getStatusCode()).as(inherited.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID first = UUID.fromString(json(inherited).path("run").path("id").asText());
        assertThat(jdbc.queryForObject("SELECT tenant || ':' || priority FROM run WHERE id = ?", String.class, first))
                .isEqualTo("it-src:6");
        // The copied row and the re-run row both carry the new run's values.
        assertThat(taskKeys(first)).containsExactly("it-src:6");
        // The stored hash is the hash of the request before tenant and priority existed.
        byte[] stored = jdbc.queryForObject("SELECT request_hash FROM run_rerun WHERE run_id = ?", byte[].class,
                first);
        byte[] old = jdbc.queryForObject("""
                SELECT sha256(convert_to(jsonb_build_object('fromTask', CAST(? AS text),
                                                            'params', CAST(NULL AS jsonb))::text, 'UTF8'))""",
                byte[].class, "b");
        assertThat(stored).isEqualTo(old);
        ResponseEntity<String> retried = rerun(source, "{\"fromTask\": \"b\"}", "k-1");
        assertThat(retried.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(retried).path("duplicate").asBoolean()).isTrue();
        assertThat(rerun(source, "{\"fromTask\": \"b\", \"tenant\": \"it-new\"}", "k-1").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<String> overridden = rerun(source, "{\"fromTask\": \"b\", \"tenant\": \"it-new\", "
                + "\"priority\": 9}", "k-2");
        assertThat(overridden.getStatusCode()).as(overridden.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID second = UUID.fromString(json(overridden).path("run").path("id").asText());
        assertThat(json(overridden).path("run").path("tenant").asText()).isEqualTo("it-new");
        assertThat(taskKeys(second)).containsExactly("it-new:9");
        assertThat(rerun(source, "{\"fromTask\": \"b\", \"tenant\": \"it-new\", \"priority\": 9}", "k-2")
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rerun(source, "{\"fromTask\": \"b\", \"priority\": 10}", "k-3").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private ResponseEntity<String> rerun(UUID source, String body, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        return http.postForEntity("/runs/" + source + "/rerun", new HttpEntity<>(body, headers), String.class);
    }

    // ---- Weights ----

    @Test
    void weightsCanBeSetListedAndReset() {
        ResponseEntity<String> set = put("/scheduling/tenants/it-w", "{\"weight\": 4, \"description\": \"team w\"}");
        assertThat(set.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(set).path("weight").asInt()).isEqualTo(4);
        assertThat(json(set).path("description").asText()).isEqualTo("team w");
        assertThat(json(put("/scheduling/tenants/it-w", "{\"weight\": 5}")).path("weight").asInt()).isEqualTo(5);
        JsonNode list = json(get("/scheduling/tenants"));
        assertThat(list.path("items").findValuesAsText("tenant")).contains("it-w");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE payload::text LIKE "
                + "'%\"tenant.changed\"%\"it-w\"%'", Long.class)).isGreaterThanOrEqualTo(2);

        for (String bad : List.of("{\"weight\": 0}", "{\"weight\": 101}", "{}")) {
            assertThat(put("/scheduling/tenants/it-w", bad).getStatusCode()).as(bad)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(put("/scheduling/tenants/bad%20key", "{\"weight\": 2}").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Void> deleted = http.exchange("/scheduling/tenants/it-w", HttpMethod.DELETE, HttpEntity.EMPTY,
                Void.class);
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduling_tenant WHERE tenant = 'it-w'", Long.class))
                .isZero();
    }

    // ---- 21. An idle system: every pass is a sample, empty when nothing is ready or running ----

    @Test
    void anIdlePassIsARecentEmptySampleAndClearsTheGauges() {
        // A database of its own: the shared one holds READY rows of other tests.
        try (dev.flowyard.api.leader.TestDatabases.Db db = dev.flowyard.api.leader.TestDatabases.create()) {
            SchedulingRepository repository = new SchedulingRepository(db.client());
            io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            SchedulingSampler own = new SchedulingSampler(repository,
                    dev.flowyard.api.scheduling.SchedulingProperties.defaults(), registry);
            own.termStarted(null);
            UUID defId = UUID.randomUUID();
            UUID runId = UUID.randomUUID();
            db.jdbc().update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, 'idle', 1, "
                    + "'{}'::jsonb)", defId);
            db.jdbc().update("INSERT INTO run (id, workflow_def_id, state) VALUES (?, ?, 'RUNNING')", runId, defId);
            db.jdbc().update("INSERT INTO task_instance (run_id, task_key, handler, state, worker_id, lease_token, "
                    + "lease_until, attempt) VALUES (?, 'a', 'echo', 'RUNNING', 'w', gen_random_uuid(), "
                    + "now() + interval '1 hour', 1)", runId);
            own.pass(() -> true);
            assertThat(registry.find("flowyard.tenant.tasks").tag("tenant", "idle").tag("state", "running")
                    .gauge().value()).isEqualTo(1.0);

            // The work ends: the next pass samples nothing, which is what the overview and the gauges show.
            db.jdbc().update("UPDATE task_instance SET state = 'SUCCEEDED', lease_until = NULL WHERE run_id = ?", runId);
            db.jdbc().update("UPDATE scheduling_sample SET ts = ts - interval '10 seconds'");
            own.pass(() -> true);
            SchedulingRepository.Sample latest = repository.latest();
            assertThat(latest.ts()).isNotNull();
            assertThat(latest.rows()).isEmpty();
            assertThat(java.time.Duration.between(latest.ts().toInstant(), java.time.Instant.now()))
                    .isLessThan(java.time.Duration.ofSeconds(5));
            assertThat(registry.find("flowyard.tenant.tasks").gauges()).isEmpty();
            dev.flowyard.api.scheduling.SchedulingService service = new dev.flowyard.api.scheduling.SchedulingService(
                    repository, dev.flowyard.api.scheduling.SchedulingProperties.defaults(),
                    new dev.flowyard.api.web.JsonSupport(mapper));
            dev.flowyard.api.scheduling.SchedulingService.Overview overview = service.overview(null);
            assertThat(overview.tenants()).isEmpty();
            assertThat(overview.sampleAgeMillis()).isLessThan(5_000L);
            List<dev.flowyard.api.scheduling.SchedulingService.SeriesPoint> series = service.series(5).samples();
            assertThat(series).hasSize(2);
            assertThat(series.get(1).tenants()).isEmpty();
            assertThat(series.get(1).runningTotal()).isZero();

            // A replica whose term ended exports nothing, even if a pass was still under way.
            db.jdbc().update("UPDATE task_instance SET state = 'RUNNING', lease_until = now() + interval '1 hour' "
                    + "WHERE run_id = ?", runId);
            own.termEnded(null, Runnable::run);
            own.pass(() -> true);
            assertThat(registry.find("flowyard.tenant.tasks").gauges()).isEmpty();
        }
    }

    // ---- 21. Sampler and overview ----

    @Test
    void theSamplerCapsCountsKeepsRunningOnlyTenantsAndTheOverviewReadsTheLatestSample() {
        jdbc.update("TRUNCATE scheduling_sample");
        UUID defId = UUID.randomUUID();
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, ?, 1, '{}'::jsonb)", defId,
                uniqueName("sample"));
        UUID runId = UUID.randomUUID();
        jdbc.update("INSERT INTO run (id, workflow_def_id, state, tenant, priority) VALUES (?, ?, 'RUNNING', "
                + "'it-sa', 5)", runId, defId);
        try {
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at) "
                    + "SELECT ?, 'a' || g, 'echo', 'READY', 'it-sa', CASE WHEN g <= 2 THEN 9 ELSE 5 END, "
                    + "now() - interval '3 seconds' FROM generate_series(1, 7) g", runId);
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at) "
                    + "SELECT ?, 'd' || g, 'echo', 'READY', 'it-sa', 5, now() + interval '1 hour' "
                    + "FROM generate_series(1, 2) g", runId);
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, worker_id, "
                    + "lease_token, lease_until, attempt) SELECT ?, 'r' || g, 'echo', 'RUNNING', 'it-sb', 5, 'w', "
                    + "gen_random_uuid(), now() + interval '1 hour', 1 FROM generate_series(1, 3) g", runId);
            jdbc.update("INSERT INTO scheduling_tenant (tenant, weight) VALUES ('it-sb', 3)");

            List<SchedulingRepository.SampleRow> latest = samples.sample(4);
            assertThat(latest.size()).isGreaterThanOrEqualTo(2);
            assertThat(samples.latest().rows()).containsExactlyInAnyOrderElementsOf(latest);
            SchedulingRepository.SampleRow a = latest.stream().filter(r -> r.tenant().equals("it-sa")).findFirst()
                    .orElseThrow();
            assertThat(a.available()).as("capped").isEqualTo(4);
            assertThat(a.delayed()).isEqualTo(2);
            assertThat(a.oldestWaitMs()).isGreaterThanOrEqualTo(2_500);
            assertThat(a.availableByPriority()).contains("\"9\": 2").contains("\"5\": 4");
            SchedulingRepository.SampleRow b = latest.stream().filter(r -> r.tenant().equals("it-sb")).findFirst()
                    .orElseThrow();
            assertThat(b.running()).isEqualTo(3);
            assertThat(b.available()).isZero();
            assertThat(b.weight()).isEqualTo(3);
            assertThat(b.oldestWaitMs()).isNull();

            // The leader's pass writes a sample with the configured cap; the overview reads the latest.
            sampler.pass(() -> true);
            JsonNode overview = json(get("/scheduling"));
            assertThat(overview.path("sampledAt").isNull()).isFalse();
            assertThat(overview.path("sampleAgeMillis").asLong()).isBetween(0L, 60_000L);
            assertThat(overview.path("sampleIntervalMillis").asLong()).isPositive();
            assertThat(overview.path("readyCountCap").asInt()).isEqualTo(10_000);
            JsonNode ta = null;
            for (JsonNode t : overview.path("tenants")) {
                if (t.path("tenant").asText().equals("it-sa")) {
                    ta = t;
                }
            }
            assertThat(ta).isNotNull();
            assertThat(ta.path("available").asInt()).isEqualTo(7);
            assertThat(ta.path("availableCapped").asBoolean()).isFalse();
            assertThat(ta.path("delayed").asInt()).isEqualTo(2);
            assertThat(ta.path("lanes").get(0).path("priority").asInt()).isEqualTo(9);
            assertThat(ta.path("lanes").get(0).path("available").asInt()).isEqualTo(2);
            assertThat(ta.has("fairShare")).isTrue();
            assertThat(ta.has("actualShare")).isTrue();
            JsonNode filtered = json(get("/scheduling?tenant=it-sb"));
            assertThat(filtered.path("tenants")).hasSize(1);
            assertThat(filtered.path("tenants").get(0).path("running").asInt()).isEqualTo(3);
            assertThat(filtered.path("tenants").get(0).path("weight").asInt()).isEqualTo(3);
            assertThat(json(get("/scheduling/samples?minutes=5")).path("samples")).isNotEmpty();
            assertThat(get("/scheduling/samples?minutes=0").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

            // Retention deletes old samples.
            jdbc.update("UPDATE scheduling_sample SET ts = ts - interval '2 hours'");
            assertThat(samples.prune(3_600_000)).isPositive();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduling_sample", Long.class)).isZero();
        } finally {
            jdbc.update("DELETE FROM run WHERE id = ?", runId);
            jdbc.update("DELETE FROM workflow_def WHERE id = ?", defId);
        }
    }
}
