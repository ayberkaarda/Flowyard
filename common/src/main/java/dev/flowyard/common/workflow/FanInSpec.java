package dev.flowyard.common.workflow;

import java.util.List;

/**
 * Stored on a join row ({@code task_instance.fan_in}): the fan-outs whose children's outputs the worker hands to the
 * join's handler, and the most bytes of output it hands over (ADR 0006).
 *
 * @param keys     fan-out keys, in the order of the join's {@code dependsOn}
 * @param maxBytes sum of the serialized child outputs above which every output is left out
 */
public record FanInSpec(List<String> keys, int maxBytes) {
}
