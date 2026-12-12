package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** ADR 0012 test 1: with {@code allow-anonymous} and no operator token, the worker port still needs a credential. */
@TestPropertySource(properties = {"flowyard.security.api-token=", "flowyard.security.allow-anonymous=true"})
class WorkerApiAnonymousIT extends WorkerApiITBase {

    @Test
    void theWorkerPortStillRequiresAWorkerCredential() {
        assertThat(new WorkerClient(workerPort.port(), null).claim(1).status()).isEqualTo(401);
        assertThat(new WorkerClient(workerPort.port(), "anything").claim(1).status()).isEqualTo(401);
        assertThat(client().register("anon", java.util.UUID.randomUUID(), 1).status()).isEqualTo(201);
    }
}
