package dev.flowyard.api;

import dev.flowyard.api.history.CreationHistory;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.run.RunCreator;
import dev.flowyard.api.run.RunRepository;
import dev.flowyard.api.trigger.TriggerFiring;
import dev.flowyard.api.trigger.TriggerService;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.api.workflow.WorkflowRepository;
import dev.flowyard.common.workflow.WorkflowDefinition;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The savepoint around run creation, with the Spring-managed beans (review finding on ADR 0008 test 8): the refusal
 * happens after the run and its tasks were inserted. The failed receipt and the cursor move commit; the partial run,
 * its tasks and their outbox events roll back; the outer transaction is not marked rollback-only. Adding a
 * transactional boundary to {@link RunCreator} (a proxy the exception crosses) or removing the savepoint fails this.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {TestAuth.TOKEN_PROPERTY,
    TestAuth.WEBHOOK_KEY_PROPERTY, "spring.main.allow-bean-definition-overriding=true",
    "flowyard.triggers.enabled=true", "flowyard.scheduler.enabled=false", "flowyard.events.enabled=false"})
@Import(TriggerSavepointIT.FailingCreatorConfig.class)
class TriggerSavepointIT {

    static final AtomicBoolean FAIL_AFTER_INSERT = new AtomicBoolean();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PostgresIT.POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", PostgresIT.POSTGRES::getUsername);
        registry.add("spring.datasource.password", PostgresIT.POSTGRES::getPassword);
    }

    /** The real creator, which inserts the run and its tasks, then refuses (when armed). */
    static class FailingRunCreator extends RunCreator {

        FailingRunCreator(WorkflowRepository workflows, RunRepository runs, JsonSupport json, LimitsProperties limits,
                CreationHistory history) {
            super(workflows, runs, json, limits, history);
        }

        @Override
        public UUID create(String workflowName, Integer version, JsonNode params, Origin origin,
                dev.flowyard.common.workflow.Scheduling override) {
            UUID run = super.create(workflowName, version, params, origin, override);
            if (FAIL_AFTER_INSERT.get()) {
                throw new BadRequestException("refused after inserting run " + run);
            }
            return run;
        }
    }

    @TestConfiguration
    static class FailingCreatorConfig {

        @Bean
        RunCreator runCreator(WorkflowRepository workflows, RunRepository runs, JsonSupport json,
                LimitsProperties limits, CreationHistory history) {
            return new FailingRunCreator(workflows, runs, json, limits, history);
        }
    }

    @Autowired
    private TriggerService triggers;

    @Autowired
    private TriggerFiring firing;

    @Autowired
    private dev.flowyard.api.workflow.WorkflowService workflows;

    @Autowired
    private JsonSupport json;

    @Autowired
    private JdbcTemplate jdbc;

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    @Test
    void aRefusalAfterTheInsertsRollsBackToTheSavepointOnly() {
        String name = "savepoint-" + UUID.randomUUID().toString().substring(0, 8);
        workflows.register(json.readStored("""
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}, {"key": "b", "handler": "echo",
                 "dependsOn": ["a"]}]}""".formatted(name), WorkflowDefinition.class));
        Map<String, Object> created = triggers.create(new TriggerService.TriggerInput(name, "CRON", true, null,
                new TriggerService.WorkflowInput(name, null), null,
                new TriggerService.CronInput("0 0 0 1 1 *", "UTC", null, null), null)).trigger();
        UUID id = (UUID) created.get("id");
        jdbc.update("UPDATE trigger_def SET next_fire_at = clock_timestamp() - interval '2 seconds' WHERE id = ?", id);
        long runs = count("SELECT count(*) FROM run");
        long tasks = count("SELECT count(*) FROM task_instance");
        long runEvents = count("SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = 'run.state_changed'");
        FAIL_AFTER_INSERT.set(true);
        TriggerFiring.UnitResult result;
        try {
            result = firing.scheduleUnit(id, 1);
        } finally {
            FAIL_AFTER_INSERT.set(false);
        }
        assertThat(result.outcome()).isEqualTo(TriggerFiring.UnitOutcome.WRITTEN);
        assertThat(result.firing().outcome()).isEqualTo("FAILED");
        assertThat(result.firing().reason()).startsWith("refused after inserting run");
        UUID partial = UUID.fromString(result.firing().reason().substring("refused after inserting run ".length()));
        assertThat(count("SELECT count(*) FROM trigger_firing WHERE trigger_id = ? AND outcome = 'FAILED'", id))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM trigger_def WHERE id = ? AND next_fire_at > clock_timestamp()", id))
                .as("cursor moved").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM run WHERE id = ?", partial)).isZero();
        assertThat(count("SELECT count(*) FROM run")).isEqualTo(runs);
        assertThat(count("SELECT count(*) FROM task_instance")).isEqualTo(tasks);
        assertThat(count("SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = 'run.state_changed'"))
                .isEqualTo(runEvents);
        assertThat(count("SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'runId' = ?",
                partial.toString())).isZero();
    }
}
