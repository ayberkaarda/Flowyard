package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.WorkerClient.Response;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** ADR 0012 test 13: rates, body limits before parsing, strict members. */
@TestPropertySource(properties = {"flowyard.worker-api.requests-per-second=5",
        "flowyard.worker-api.max-request-bytes=2048"})
class WorkerApiLimitsIT extends WorkerApiITBase {

    @Test
    void overTheCredentialsRateIs429WithRetryAfter() {
        WorkerClient client = client();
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
