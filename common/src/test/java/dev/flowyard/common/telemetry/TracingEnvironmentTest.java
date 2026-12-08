package dev.flowyard.common.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Map;
import org.junit.jupiter.api.Test;

class TracingEnvironmentTest {

    @Test
    void withoutAnEndpointTracingIsOffAndNothingIsSampled() {
        for (String endpoint : new String[] {null, "", "  "}) {
            Map<String, Object> properties = TracingEnvironment.properties(endpoint, null, null);
            assertEquals("false", properties.get("management.tracing.enabled"));
            assertEquals("0.0", properties.get("management.tracing.sampling.probability"));
            assertFalse(properties.containsKey("management.otlp.tracing.endpoint"));
        }
    }

    @Test
    void anEndpointExportsEverySpanOverGrpcByDefault() {
        Map<String, Object> properties = TracingEnvironment.properties("http://otel-collector:4317/", null, null);
        assertEquals("true", properties.get("management.tracing.enabled"));
        assertEquals("1.0", properties.get("management.tracing.sampling.probability"));
        assertEquals("grpc", properties.get("management.otlp.tracing.transport"));
        assertEquals("http://otel-collector:4317", properties.get("management.otlp.tracing.endpoint"));
    }

    @Test
    void httpProtocolPostsToTheTracesPathAndTheSamplerArgumentIsHonoured() {
        Map<String, Object> properties = TracingEnvironment.properties("http://collector:4318", "http/protobuf", "0.25");
        assertEquals("http", properties.get("management.otlp.tracing.transport"));
        assertEquals("http://collector:4318/v1/traces", properties.get("management.otlp.tracing.endpoint"));
        assertEquals("0.25", properties.get("management.tracing.sampling.probability"));
    }

    @Test
    void anOptionalCollectorCountsOnlyWhenItsHostResolves() {
        assertEquals(true, TracingEnvironment.hostResolves("http://otel-collector:4317", "otel-collector"::equals));
        assertEquals(false, TracingEnvironment.hostResolves("http://otel-collector:4317", host -> false));
        assertEquals(false, TracingEnvironment.hostResolves("not a uri", host -> true));
    }
}
