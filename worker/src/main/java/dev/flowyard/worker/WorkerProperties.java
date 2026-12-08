package dev.flowyard.worker;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Worker settings.
 *
 * @param id explicit worker id; when blank, one is derived from the host name and process id
 */
@ConfigurationProperties(prefix = "flowyard.worker")
public record WorkerProperties(String id) {
}
