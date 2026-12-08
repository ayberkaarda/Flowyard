package dev.flowyard.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.worker.exec.ClaimLoop;
import dev.flowyard.worker.exec.FailurePolicy;
import dev.flowyard.worker.exec.TaskRunner;
import dev.flowyard.worker.exec.TaskStore;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.random.RandomGenerator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Wires the handler registry and the claim loop. */
@Configuration(proxyBeanMethods = false)
class WorkerConfig {

    @Bean
    HandlerRegistry handlerRegistry(List<Handler> handlers) {
        return new HandlerRegistry(handlers);
    }

    /** Random source of {@code fail.randomly}; seeded when {@code flowyard.worker.random-seed} is set. */
    @Bean
    RandomGenerator taskRandom(WorkerProperties properties) {
        return properties.randomSeed() == null ? new Random() : new Random(properties.randomSeed());
    }

    @Bean
    HttpClient taskHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Bean
    TaskStore taskStore(JdbcClient jdbc, TransactionTemplate tx) {
        return new TaskStore(jdbc, tx);
    }

    @Bean
    FailurePolicy failurePolicy(TaskStore store) {
        return FailurePolicy.terminal(store);
    }

    @Bean
    TaskRunner taskRunner(TaskStore store, HandlerRegistry registry, FailurePolicy failures, ObjectMapper mapper,
            WorkerIdentity identity) {
        return new TaskRunner(store, registry, failures, mapper, identity.id());
    }

    @Bean
    ClaimLoop claimLoop(TaskStore store, TaskRunner runner, WorkerIdentity identity, WorkerProperties properties) {
        return new ClaimLoop(store, runner, identity.id(), new ClaimLoop.Settings(properties.concurrency(),
                properties.pollInterval(), properties.maxPollInterval(), properties.leaseDuration(),
                properties.shutdownGrace()));
    }
}
