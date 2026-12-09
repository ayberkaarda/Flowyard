package dev.flowyard.api.trigger;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.trigger.TriggerMetrics.WebhookResult;
import dev.flowyard.api.web.BufferedBodyRequest;
import dev.flowyard.api.web.ProblemHandler;
import dev.flowyard.api.web.RequestSizeFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The ingress of {@code POST /hooks/{triggerId}} (ADR 0008, "Filter chain"), before any body buffering: exact raw
 * path and method, the per-replica pre-body throttle, header syntax, a timestamp prefilter on this replica's clock
 * and the body size cap (a declared length is refused without reading; a chunked body is read up to the limit + 1
 * byte). Then the bounded bytes go on as a request attribute and a replaying request; the controller verifies the
 * signature over exactly these bytes. Answers 404 for everything below {@code /hooks} when webhooks are unavailable.
 * Rejected requests write nothing; they are counted and logged at most once per minute.
 */
public class WebhookIngressFilter extends OncePerRequestFilter {

    public static final String TIMESTAMP_HEADER = "X-Flowyard-Timestamp";
    public static final String SIGNATURE_HEADER = "X-Flowyard-Signature";
    public static final String TRIGGER_ID = WebhookIngressFilter.class.getName() + ".triggerId";
    public static final String TIMESTAMP = WebhookIngressFilter.class.getName() + ".timestamp";
    public static final String SIGNATURES = WebhookIngressFilter.class.getName() + ".signatures";

    /** The only open path: {@code /hooks/} and a lower-case canonical UUID. */
    public static final Pattern EXACT_PATH = Pattern.compile(
            "^/hooks/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern TIMESTAMP_VALUE = Pattern.compile("^[0-9]{1,12}$");
    private static final Pattern SIGNATURE_VALUE = Pattern.compile("^v1=[0-9a-f]{64}$");
    static final int MAX_SIGNATURES = 4;
    static final Duration PREFILTER_SLACK = Duration.ofSeconds(60);
    static final Duration LOG_WINDOW = Duration.ofMinutes(1);

    private static final Logger log = LoggerFactory.getLogger(WebhookIngressFilter.class);

    private final boolean available;
    private final WebhookThrottle throttle;
    private final TriggerProperties.Webhook settings;
    private final TriggerMetrics metrics;
    private final ObjectMapper mapper;
    private volatile Clock clock;
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong nextLogAt = new AtomicLong(System.nanoTime());

    public WebhookIngressFilter(boolean available, WebhookThrottle throttle, TriggerProperties.Webhook settings,
            TriggerMetrics metrics, ObjectMapper mapper, Clock clock) {
        this.available = available;
        this.throttle = throttle;
        this.settings = settings;
        this.metrics = metrics;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** For tests: the replica's clock used by the timestamp prefilter. */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Whether the raw path is {@code /hooks} or below it (any spelling this filter is responsible for). */
    static boolean belowHooks(String path) {
        if (!path.regionMatches(true, 0, "/hooks", 0, 6)) {
            return false;
        }
        return path.length() == 6 || path.charAt(6) == '/' || path.charAt(6) == ';';
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !belowHooks(rawPath(request));
    }

    private static String rawPath(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = rawPath(request);
        if (!available || !EXACT_PATH.matcher(path).matches()) {
            problem(request, response, HttpStatus.NOT_FOUND, "Not found", "no such route");
            return;
        }
        if (!"POST".equals(request.getMethod())) {
            response.setHeader(HttpHeaders.ALLOW, "POST");
            problem(request, response, HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", "only POST is supported");
            return;
        }
        UUID id = UUID.fromString(path.substring("/hooks/".length()));
        // 2. Throttle before a byte of the body is read.
        if (!throttle.tryAcquire(id)) {
            reject(request, id, WebhookResult.THROTTLED);
            response.setHeader(HttpHeaders.RETRY_AFTER, "1");
            response.setHeader(HttpHeaders.CONNECTION, "close");
            problem(request, response, HttpStatus.TOO_MANY_REQUESTS, "Too many requests", "too many requests; retry later");
            return;
        }
        // 3. Headers.
        String timestamp = single(request, TIMESTAMP_HEADER);
        String signature = single(request, SIGNATURE_HEADER);
        List<byte[]> signatures = signatures(signature);
        if (timestamp == null || !TIMESTAMP_VALUE.matcher(timestamp).matches() || signatures == null) {
            reject(request, id, WebhookResult.UNAUTHORIZED);
            unauthorized(request, response);
            return;
        }
        // 4. Prefilter on this replica's clock (the binding check is under the lock, by the database clock).
        long skew = Math.abs(clock.instant().getEpochSecond() - Long.parseLong(timestamp));
        if (skew > settings.timestampTolerance().plus(PREFILTER_SLACK).toSeconds()) {
            reject(request, id, WebhookResult.STALE);
            unauthorized(request, response);
            return;
        }
        // 5. Size: a declared length is refused unread, anything else is read up to the limit + 1 byte.
        int max = settings.maxBodyBytes();
        if (request.getContentLengthLong() > max) {
            tooLarge(request, response, id, max);
            return;
        }
        InputStream in = request.getInputStream();
        byte[] body = in.readNBytes(max + 1);
        if (body.length > max) {
            tooLarge(request, response, id, max);
            return;
        }
        request.setAttribute(TRIGGER_ID, id);
        request.setAttribute(TIMESTAMP, timestamp);
        request.setAttribute(SIGNATURES, signatures);
        request.setAttribute(RequestSizeFilter.BOUNDED_BODY, body);
        chain.doFilter(new BufferedBodyRequest(request, body), response);
    }

    private static String single(HttpServletRequest request, String name) {
        List<String> values = Collections.list(request.getHeaders(name));
        return values.size() == 1 ? values.getFirst().strip() : null;
    }

    /** 1 to 4 comma-separated {@code v1=<64 lowercase hex>} values, or null when malformed. */
    static List<byte[]> signatures(String header) {
        if (header == null || header.isEmpty()) {
            return null;
        }
        String[] parts = header.split(",", -1);
        if (parts.length > MAX_SIGNATURES) {
            return null;
        }
        List<byte[]> macs = new ArrayList<>(parts.length);
        for (String part : parts) {
            String value = part.strip();
            if (!SIGNATURE_VALUE.matcher(value).matches()) {
                return null;
            }
            macs.add(HexFormat.of().parseHex(value.substring(3)));
        }
        return macs;
    }

    private void tooLarge(HttpServletRequest request, HttpServletResponse response, UUID id, int max)
            throws IOException {
        reject(request, id, WebhookResult.TOO_LARGE);
        response.setHeader(HttpHeaders.CONNECTION, "close");
        problem(request, response, HttpStatus.PAYLOAD_TOO_LARGE, "Payload too large", "request body exceeds " + max + " bytes");
    }

    private void unauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        problem(request, response, HttpStatus.UNAUTHORIZED, "Unauthorized", null);
    }

    void reject(HttpServletRequest request, UUID id, WebhookResult result) {
        metrics.webhook(result);
        logRejection(id, request.getRemoteAddr(), result);
    }

    /** At most one line per minute with the count, the latest trigger id and client; never headers or body. */
    void logRejection(UUID id, String client, WebhookResult result) {
        rejected.incrementAndGet();
        long now = System.nanoTime();
        long next = nextLogAt.get();
        if (now - next >= 0 && nextLogAt.compareAndSet(next, now + LOG_WINDOW.toNanos())) {
            log.warn("Rejected {} webhook request(s) since the last report (at most one report per {} s); latest: "
                            + "trigger {} from {} ({})", rejected.getAndSet(0), LOG_WINDOW.toSeconds(), id, client,
                    result.name().toLowerCase(Locale.ROOT));
        }
    }

    private void problem(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String title,
            String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        // As a controller's problem would carry it, so a 401 from here equals one from the controller.
        problem.setInstance(java.net.URI.create(request.getRequestURI()));
        problem.setType(ProblemHandler.typeFor(status));
        problem.setTitle(title);
        if (detail != null) {
            problem.setDetail(detail);
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), problem);
    }
}
