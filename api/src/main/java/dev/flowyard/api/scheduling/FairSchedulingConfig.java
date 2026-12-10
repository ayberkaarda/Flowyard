package dev.flowyard.api.scheduling;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Fair scheduling between tenants (ADR 0010): weights, the leader-only sampler and the overview. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SchedulingProperties.class)
class FairSchedulingConfig {
}
