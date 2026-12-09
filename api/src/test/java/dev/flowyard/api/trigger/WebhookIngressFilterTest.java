package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.web.RequestSizeFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** The webhook ingress filter (ADR 0008, tests 11 and 14): body bound, header syntax, prefilter, routes. */
class WebhookIngressFilterTest {

    private final TriggerMetrics metrics = new TriggerMetrics(new SimpleMeterRegistry());

    private WebhookIngressFilter filter(boolean available) {
        return new WebhookIngressFilter(available, new WebhookThrottle(1000, 1000),
                TriggerProperties.Webhook.defaults(), metrics, new ObjectMapper(), Clock.systemUTC());
    }

    /** An endless chunked body: the filter must stop after the limit + 1 byte. */
    private static InputStream endless() {
        return new InputStream() {
            @Override
            public int read() {
                return 'x';
            }
        };
    }

    @Test
    void aChunkedBodyIsReadUpToTheLimitPlusOneByte() throws Exception {
        WebhookReplicasIT.CountingRequest request = new WebhookReplicasIT.CountingRequest(UUID.randomUUID(),
                endless());
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(true).doFilter(request, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(request.read).isEqualTo(65_536 + 1);
    }

    @Test
    void aDeclaredLengthAboveTheLimitIsRefusedUnread() throws Exception {
        MockHttpServletRequest request = signed(UUID.randomUUID());
        request.setContent(new byte[70_000]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter(true).doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aBodyWithinTheLimitIsHandedOnBounded() throws Exception {
        MockHttpServletRequest request = signed(UUID.randomUUID());
        request.setContent("{\"a\":1}".getBytes());
        MockFilterChain chain = new MockFilterChain();
        filter(true).doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isNotNull();
        assertThat((byte[]) chain.getRequest().getAttribute(RequestSizeFilter.BOUNDED_BODY)).hasSize(7);
        assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo("{\"a\":1}".getBytes());
    }

    private static MockHttpServletRequest signed(UUID id) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/hooks/" + id);
        request.addHeader("X-Flowyard-Timestamp", Long.toString(Instant.now().getEpochSecond()));
        request.addHeader("X-Flowyard-Signature", "v1=" + "a".repeat(64));
        request.setContentType("application/json");
        return request;
    }

    private int status(WebhookIngressFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void malformedHeadersAreUnauthorized() throws Exception {
        UUID id = UUID.randomUUID();
        MockHttpServletRequest none = new MockHttpServletRequest("POST", "/hooks/" + id);
        assertThat(status(filter(true), none)).isEqualTo(401);
        MockHttpServletRequest upper = signed(id);
        upper.removeHeader("X-Flowyard-Signature");
        upper.addHeader("X-Flowyard-Signature", "v1=" + "A".repeat(64));
        assertThat(status(filter(true), upper)).isEqualTo(401);
        MockHttpServletRequest five = signed(id);
        five.removeHeader("X-Flowyard-Signature");
        five.addHeader("X-Flowyard-Signature", String.join(",", java.util.Collections.nCopies(5,
                "v1=" + "a".repeat(64))));
        assertThat(status(filter(true), five)).isEqualTo(401);
        MockHttpServletRequest longTs = signed(id);
        longTs.removeHeader("X-Flowyard-Timestamp");
        longTs.addHeader("X-Flowyard-Timestamp", "1234567890123");
        assertThat(status(filter(true), longTs)).isEqualTo(401);
        MockHttpServletRequest four = signed(id);
        four.removeHeader("X-Flowyard-Signature");
        four.addHeader("X-Flowyard-Signature", String.join(", ", java.util.Collections.nCopies(4,
                "v1=" + "a".repeat(64))));
        assertThat(status(filter(true), four)).isEqualTo(200);
        assertThat(metrics.webhookCount(TriggerMetrics.WebhookResult.UNAUTHORIZED)).isEqualTo(4.0);
    }

    @Test
    void theTimestampPrefilterUsesThisReplicasClock() throws Exception {
        UUID id = UUID.randomUUID();
        WebhookIngressFilter skewed = filter(true);
        skewed.setClock(Clock.fixed(Instant.now().plus(Duration.ofMinutes(7)), ZoneOffset.UTC));
        assertThat(status(skewed, signed(id))).isEqualTo(401);
        assertThat(metrics.webhookCount(TriggerMetrics.WebhookResult.STALE)).isEqualTo(1.0);
        skewed.setClock(Clock.fixed(Instant.now().plus(Duration.ofMinutes(5)), ZoneOffset.UTC));
        assertThat(status(skewed, signed(id))).isEqualTo(200);
    }

    @Test
    void onlyAPostOnTheExactPathIsServedAndNothingWhenUnavailable() throws Exception {
        UUID id = UUID.randomUUID();
        assertThat(status(filter(true), new MockHttpServletRequest("GET", "/hooks/" + id))).isEqualTo(405);
        assertThat(status(filter(true), new MockHttpServletRequest("POST", "/hooks/" + id + "/"))).isEqualTo(404);
        assertThat(status(filter(true), new MockHttpServletRequest("POST",
                "/hooks/" + id.toString().toUpperCase()))).isEqualTo(404);
        assertThat(status(filter(true), new MockHttpServletRequest("POST", "/hooks"))).isEqualTo(404);
        assertThat(status(filter(false), signed(id))).isEqualTo(404);
        assertThat(WebhookIngressFilter.belowHooks("/hooksx")).isFalse();
        assertThat(WebhookIngressFilter.belowHooks("/HOOKS/x")).isTrue();
    }
}
