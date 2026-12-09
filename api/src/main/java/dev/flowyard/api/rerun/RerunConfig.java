package dev.flowyard.api.rerun;

import dev.flowyard.api.history.CreationHistory;
import dev.flowyard.api.history.HistoryMetrics;
import dev.flowyard.api.run.RunCreator;
import dev.flowyard.api.run.RunRepository;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.workflow.LimitsProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Re-run from a node (ADR 0009). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RerunProperties.class)
public class RerunConfig {

    @Bean
    RerunService rerunService(JdbcClient jdbc, PlatformTransactionManager transactions, RunCreator creator,
            RunRepository runs, CreationHistory history, LimitsProperties limits, RerunProperties properties,
            HistoryMetrics metrics, JsonSupport json) {
        properties.validate();
        return new RerunService(jdbc, new TransactionTemplate(transactions), creator, runs, history, limits,
                properties, metrics, json);
    }
}
