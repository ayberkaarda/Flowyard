package dev.flowyard.api.scheduler;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.RunCancellation;
import java.util.Random;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The shared execution components from {@code common}: retry policy, lease reaper, dead-letter requeue
 * and run cancellation.
 */
@Configuration(proxyBeanMethods = false)
class ExecutionConfig {

    @Bean
    AttemptFailures attemptFailures(JdbcClient jdbc) {
        return new AttemptFailures(jdbc, new Random());
    }

    @Bean
    LeaseReaper leaseReaper(JdbcClient jdbc, TransactionTemplate tx, AttemptFailures failures,
            @Value("${flowyard.scheduler.reaper-batch-size:100}") int batchSize,
            @Value("${flowyard.scheduler.reaper-max-batches:10}") int maxBatches) {
        return new LeaseReaper(jdbc, tx, failures, batchSize, maxBatches);
    }

    @Bean
    DeadLetters deadLetters(JdbcClient jdbc) {
        return new DeadLetters(jdbc);
    }

    @Bean
    RunCancellation runCancellation(JdbcClient jdbc) {
        return new RunCancellation(jdbc);
    }
}
