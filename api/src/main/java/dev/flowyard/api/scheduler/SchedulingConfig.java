package dev.flowyard.api.scheduler;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Enables the fixed-interval scheduler loops of the control plane. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SchedulingConfig {
}
