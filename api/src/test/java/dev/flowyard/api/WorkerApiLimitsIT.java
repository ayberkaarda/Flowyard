package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.WorkerClient.Response;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** ADR 0012 test 13: rates, body limits before parsing, strict members. */
@TestPropertySource(properties = {"flowyard.worker-api.requests-per-second=5",
        "flowyard.worker-api.max-request-bytes=2048"})
class WorkerApiLimitsIT extends WorkerApiITBase {

    @Test
    void overTheCredentialsRateIs429WithRetryAfter() {
        // 5 per second and one per lease it may hold: 6, burst 12.
        WorkerClient client = new WorkerClient(workerPort.port(), newCredential("rate", 1));
        boolean limited = false;
        for (int i = 0; i < 30 && !limited; i++) {
            Response response = client.claim(1);
            if (response.status() == 429) {
                limited = true;
                assertThat(response.code()).isEqualTo("RATE_LIMITED");
                assertThat(response.headers().firstValue("Retry-After")).isPresent();
            }
        }
        assertThat(limited).isTrue();
    }

    /** 120 productive calls at a rate of 6 per second (burst 12) pass; calls that get nothing done do not. */
    @Test
    void callsThatClaimTasksOrRecordOutcomesDoNotCountAgainstTheRate() {
        WorkerClient client = new WorkerClient(workerPort.port(), newCredential("work", 1));
        assertThat(client.register("w", UUID.randomUUID(), 1).status()).isEqualTo(201);
        startEchoTasks(60);
        com.fasterxml.jackson.databind.JsonNode last = null;
        for (int i = 0; i < 60; i++) {
            Response claimed = client.claim(1);
            assertThat(claimed.status()).isEqualTo(200);
            last = claimed.body().path("tasks").get(0);
            assertThat(client.complete(last, "1").result()).isEqualTo("succeeded");
        }
        int refused = 0;
        for (int i = 0; i < 40; i++) {
            // A replay records nothing: it counts.
            refused += client.complete(last, "1").status() == 429 ? 1 : 0;
        }
        assertThat(refused).isPositive();
    }

    /** Handing back and claiming the same tasks again spends no attempt: the request rate has to end such a loop. */
    @Test
    void reconcilingClaimsCountAgainstTheRateEvenWhenTheyClaimTasks() {
        WorkerClient client = new WorkerClient(workerPort.port(), newCredential("loop", 1));
        assertThat(client.register("w", UUID.randomUUID(), 1).status()).isEqualTo(201);
        startEchoTasks(1);
        // What an honest worker does: the first claim of a session reconciles, and so does the one after a lost reply.
        Response first = client.reconcile(1, List.of());
        assertThat(first.body().path("tasks").size()).isEqualTo(1);
        Response recovered = client.reconcile(1, List.of());
        assertThat(recovered.body().path("tasks").size()).isEqualTo(1);
        assertThat(recovered.body().path("tasks").get(0).path("attempt").asInt()).isEqualTo(1);
        int claimed = 0;
        int refused = 0;
        for (int i = 0; i < 60; i++) {
            Response response = client.reconcile(1, List.of());
            if (response.status() == 429) {
                refused++;
            } else {
                assertThat(response.status()).isEqualTo(200);
                claimed += response.body().path("tasks").size();
            }
        }
        assertThat(claimed).as("the loop does claim tasks").isPositive();
        assertThat(refused).isPositive();
        // Once the bucket has tokens again the same session goes on, and its outcome is recorded.
        sleep(1000);
        Response after = client.reconcile(1, List.of());
        assertThat(after.body().path("tasks").size()).isEqualTo(1);
        assertThat(client.complete(after.body().path("tasks").get(0), "1").result()).isEqualTo("succeeded");
    }

    @Test
    void bodiesOverTheLimitDuplicateAndUnknownMembersAreRefused() {
        sleep(2500); // let the rate bucket of the bootstrap credential refill
        WorkerClient client = client();
        client.validate = false;
        Response large = client.post("/worker/v1/claims", "{\"max\":1,\"held\":[\"" + "a".repeat(3000) + "\"]}");
        assertThat(large.status()).isEqualTo(413);
        assertThat(large.code()).isEqualTo("TOO_LARGE");
        sleep(400);
        Response duplicate = client.post("/worker/v1/sessions", "{\"protocol\":1,\"protocol\":1}");
        assertThat(duplicate.status()).isEqualTo(400);
        sleep(400);
        Response unknown = client.post("/worker/v1/sessions", "{\"protocol\":1,\"instance\":\"w\",\"incarnation\":\""
                + UUID.randomUUID() + "\",\"kind\":\"go\",\"handlers\":[],\"concurrency\":1,\"extra\":1}");
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.body().path("detail").asText()).contains("extra");
    }
}
