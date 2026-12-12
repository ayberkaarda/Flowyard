package dev.flowyard.api.leader;

import dev.flowyard.api.security.SecurityProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.support.TransactionTemplate;

/** Leader election, the leader-only loops, {@code GET /cluster} and the instance header (ADR 0007). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LeaderProperties.class)
class LeaderConfig {

    private static final Logger log = LoggerFactory.getLogger(LeaderConfig.class);

    @Bean
    InstanceId instanceId(@Value("${flowyard.instance-id:}") String configured) {
        InstanceId id = InstanceId.resolve(configured);
        log.info("Control-plane instance id: {}", id);
        return id;
    }

    @Bean
    LoopPasses loopPasses(MeterRegistry registry) {
        return new LoopPasses(registry);
    }

    @Bean
    LeaderJobs leaderJobs(TaskScheduler scheduler, ObjectProvider<LeaderTask> tasks, LoopPasses passes) {
        return new LeaderJobs(scheduler, tasks.orderedStream().toList(), passes);
    }

    @Bean
    @ConditionalOnProperty(prefix = "flowyard.leader", name = "enabled", havingValue = "true", matchIfMissing = true)
    LeaderElector leaderElector(JdbcConnectionDetails database, LeaderProperties properties, InstanceId instanceId,
            LeaderJobs jobs, MeterRegistry registry) {
        return new LeaderElector(database, properties, instanceId.value(), List.of(jobs), registry);
    }

    @Bean
    @ConditionalOnProperty(prefix = "flowyard.leader", name = "enabled", havingValue = "false")
    StaticLeadership staticLeadership(InstanceId instanceId, LeaderJobs jobs) {
        return new StaticLeadership(instanceId.value(), List.of(jobs));
    }

    @Bean
    ClusterService clusterService(JdbcClient jdbc, TransactionTemplate tx, InstanceId instanceId,
            LeaderProperties properties) {
        return new ClusterService(jdbc, tx, instanceId.value(), properties);
    }

    /** Right after the token filter ({@code HIGHEST_PRECEDENCE}): rejected requests never get the header. */
    @Bean
    FilterRegistrationBean<InstanceHeaderFilter> instanceHeaderFilter(InstanceId instanceId,
            SecurityProperties security,
            org.springframework.beans.factory.ObjectProvider<dev.flowyard.api.workerapi.WorkerPort> workerPort) {
        FilterRegistrationBean<InstanceHeaderFilter> registration = new FilterRegistrationBean<>(
                new InstanceHeaderFilter(instanceId.value(), security.enforced(), request -> {
                    dev.flowyard.api.workerapi.WorkerPort port = workerPort.getIfAvailable();
                    return port != null && port.isWorkerRequest(request);
                }));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        return registration;
    }
}
