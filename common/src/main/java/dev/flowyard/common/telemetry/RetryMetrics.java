package dev.flowyard.common.telemetry;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.FailureKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;

/** {@code flowyard.retries.scheduled{kind}}: retries scheduled by the shared retry policy in this process. */
public final class RetryMetrics {

    private RetryMetrics() {
    }

    /** Registers the counter for every failure kind (so each series exists from the start) and counts into it. */
    public static AttemptFailures.Listener bind(MeterRegistry registry) {
        Map<FailureKind, Counter> counters = new EnumMap<>(FailureKind.class);
        for (FailureKind kind : FailureKind.values()) {
            counters.put(kind, Counter.builder("flowyard.retries.scheduled")
                    .description("Retries scheduled by the retry policy, by the kind of the failed attempt")
                    .tag("kind", kind.name())
                    .register(registry));
        }
        return kind -> counters.get(kind).increment();
    }
}
