package dev.flowyard.api.history;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.run.RunService;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.DriverManager;
import java.util.Properties;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Run history (ADR 0009): the lineage check at startup, the sequencer and pruner loops, the read service. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HistoryProperties.class)
public class HistoryConfig {

    @Bean
    HistoryMetrics historyMetrics(MeterRegistry registry) {
        return new HistoryMetrics(registry);
    }

    /**
     * Checks the database lineage (and rebases after a logical restore) while the context starts: before the API
     * serves and before the leader loops run, which start only after every singleton exists.
     */
    @Bean
    HistoryLineage historyLineage(JdbcClient jdbc, PlatformTransactionManager transactions,
            HistoryProperties properties) {
        properties.validate();
        HistoryLineage lineage = new HistoryLineage(jdbc, new TransactionTemplate(transactions), properties);
        lineage.check();
        return lineage;
    }

    /** The sequencer holds one dedicated connection outside the pool (application_name flowyard-history). */
    @Bean
    HistorySequencer historySequencer(JdbcConnectionDetails database, HistoryProperties properties,
            HistoryMetrics metrics, HistoryLineage lineage) {
        return new HistorySequencer(() -> {
            Properties props = new Properties();
            props.setProperty("user", database.getUsername());
            if (database.getPassword() != null) {
                props.setProperty("password", database.getPassword());
            }
            props.setProperty("ApplicationName", HistorySequencer.APPLICATION_NAME);
            props.setProperty("connectTimeout", "10");
            props.setProperty("socketTimeout", "60");
            return DriverManager.getConnection(database.getJdbcUrl(), props);
        }, properties, metrics);
    }

    @Bean
    HistoryPruner historyPruner(JdbcClient jdbc, PlatformTransactionManager transactions,
            HistoryProperties properties, HistoryMetrics metrics) {
        return new HistoryPruner(jdbc, new TransactionTemplate(transactions), properties, metrics);
    }

    @Bean
    HistoryService historyService(JdbcClient jdbc, DataSource dataSource, PlatformTransactionManager transactions,
            RunService runs, HistoryProperties properties, ObjectMapper mapper) {
        JdbcTemplate streaming = new JdbcTemplate(dataSource);
        streaming.setFetchSize(1000);
        TransactionTemplate readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);
        return new HistoryService(jdbc, streaming, readOnly, runs, properties, mapper);
    }
}
