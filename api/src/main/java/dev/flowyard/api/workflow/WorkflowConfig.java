package dev.flowyard.api.workflow;

import dev.flowyard.common.workflow.WorkflowValidator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({HandlerProperties.class, LimitsProperties.class})
class WorkflowConfig {

    @Bean
    WorkflowValidator workflowValidator(HandlerProperties handlers, LimitsProperties limits) {
        return new WorkflowValidator(handlers.effective(), limits.workflowLimits());
    }
}
