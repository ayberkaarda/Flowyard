package dev.flowyard.api.observability;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Spans of the API beyond the automatic HTTP server spans, and the trace context handed to workers. With tracing
 * off (no {@code OTEL_EXPORTER_OTLP_ENDPOINT}) spans are not sampled and {@link #currentTraceParent()} is null.
 */
public class Tracing {

    private final Tracer tracer;

    public Tracing(OpenTelemetry openTelemetry) {
        this.tracer = openTelemetry.getTracer("dev.flowyard.api");
    }

    /** Runs {@code work} in a child span of the current one named {@code name}. */
    public <T> T inSpan(String name, Map<String, String> attributes, Supplier<T> work) {
        var builder = tracer.spanBuilder(name);
        attributes.forEach(builder::setAttribute);
        Span span = builder.startSpan();
        try (Scope ignored = span.makeCurrent()) {
            return work.get();
        } catch (RuntimeException | Error e) {
            span.recordException(e);
            span.setStatus(StatusCode.ERROR);
            throw e;
        } finally {
            span.end();
        }
    }

    /**
     * The W3C {@code traceparent} of the current span when it is sampled (the value stored with each task so the
     * worker continues the trace), otherwise null.
     */
    public static String currentTraceParent() {
        SpanContext context = Span.current().getSpanContext();
        if (!context.isValid() || !context.isSampled()) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        W3CTraceContextPropagator.getInstance().inject(Context.current(), carrier, Map::put);
        return carrier.get("traceparent");
    }
}
