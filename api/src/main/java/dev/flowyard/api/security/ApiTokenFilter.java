package dev.flowyard.api.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.web.ProblemHandler;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Requires the operator token ({@code Authorization: Bearer <token>}) on every request, default deny. Open without
 * it: {@code GET} and {@code HEAD} of the health probes, {@code GET /events} with a valid single-use ticket, and
 * {@code POST /hooks/<lower-case canonical UUID>} (a webhook, signed per trigger, ADR 0008). The paths are compared
 * exactly against the raw request URI, so no spelling (trailing slash, case, encoding, dot segments, path
 * parameters) can reach a protected route through an open one; anything unexpected just needs the token.
 */
public class ApiTokenFilter extends OncePerRequestFilter {

    static final Set<String> OPEN_PROBES = Set.of("/actuator/health", "/actuator/health/liveness",
            "/actuator/health/readiness");
    static final String EVENTS = "/events";
    /** The only spelling of a webhook path that is open; every other spelling below /hooks needs the token. */
    static final java.util.regex.Pattern WEBHOOK = java.util.regex.Pattern.compile(
            "^/hooks/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    /** Request attribute set to {@code TRUE} when the request presented a valid token or ticket. */
    public static final String AUTHENTICATED = ApiTokenFilter.class.getName() + ".authenticated";
    private static final String BEARER = "Bearer ";

    static final Duration LOG_WINDOW = Duration.ofMinutes(1);
    private static final Logger log = LoggerFactory.getLogger(ApiTokenFilter.class);

    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong nextLogAt = new AtomicLong(System.nanoTime());
    private final byte[] tokenDigest;
    private final EventTickets tickets;
    private final ObjectMapper mapper;

    /** Requests this filter leaves to another (the worker API's port, ADR 0012); none by default. */
    private final java.util.function.Predicate<HttpServletRequest> elsewhere;

    public ApiTokenFilter(String token, EventTickets tickets, ObjectMapper mapper) {
        this(token, tickets, mapper, request -> false);
    }

    public ApiTokenFilter(String token, EventTickets tickets, ObjectMapper mapper,
            java.util.function.Predicate<HttpServletRequest> elsewhere) {
        this.tokenDigest = digest(token);
        this.tickets = tickets;
        this.mapper = mapper;
        this.elsewhere = elsewhere;
    }

    /** Requests of the worker port are authenticated by the worker API's own filter (ADR 0012). */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return elsewhere.test(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean get = "GET".equals(request.getMethod());
        boolean read = get || "HEAD".equals(request.getMethod());
        if (read && OPEN_PROBES.contains(path)) {
            chain.doFilter(request, response);
            return;
        }
        if ("POST".equals(request.getMethod()) && WEBHOOK.matcher(path).matches()) {
            // Authenticated by the trigger's signature (WebhookIngressFilter and the firing under the row lock).
            chain.doFilter(request, response);
            return;
        }
        if (hasValidToken(request)) {
            request.setAttribute(AUTHENTICATED, Boolean.TRUE);
            chain.doFilter(request, response);
            return;
        }
        if (get && EVENTS.equals(path)) {
            boolean redeemed;
            try {
                redeemed = tickets.redeem(request.getParameter("ticket"));
            } catch (EventTickets.StoreUnavailableException e) {
                log.warn("Event stream ticket could not be checked: {}", e.getCause().getMessage());
                problem(response, HttpStatus.SERVICE_UNAVAILABLE, ProblemHandler.UNAVAILABLE, "Service unavailable",
                        e.getMessage());
                return;
            }
            if (redeemed) {
                request.setAttribute(AUTHENTICATED, Boolean.TRUE);
                chain.doFilter(request, response);
                return;
            }
        }
        logRejection(request, path);
        unauthorized(response);
    }

    /**
     * Logs rejected requests at most once per {@link #LOG_WINDOW}: the first one at once, later ones as a count with
     * the latest request, so a flood (or a scanner) cannot flood the log. Never logs headers, the query string (it
     * may carry a ticket) or anything the client presented as a token.
     */
    private void logRejection(HttpServletRequest request, String path) {
        rejected.incrementAndGet();
        long now = System.nanoTime();
        long next = nextLogAt.get();
        if (now - next >= 0 && nextLogAt.compareAndSet(next, now + LOG_WINDOW.toNanos())) {
            String shownPath = path.length() > 200 ? path.substring(0, 200) + "..." : path;
            log.warn("Rejected {} unauthenticated request(s) since the last report (at most one report per {} s); "
                            + "latest: {} {} from {}", rejected.getAndSet(0), LOG_WINDOW.toSeconds(),
                    request.getMethod(), shownPath, request.getRemoteAddr());
        }
    }

    private boolean hasValidToken(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
        if (values.size() != 1) {
            return false;
        }
        String value = values.getFirst();
        if (value.length() <= BEARER.length() || !value.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return false;
        }
        // Digests have a fixed length, so the comparison time says nothing about the token's length or content.
        return MessageDigest.isEqual(tokenDigest, digest(value.substring(BEARER.length())));
    }

    private void unauthorized(HttpServletResponse response) throws IOException {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        problem(response, HttpStatus.UNAUTHORIZED, ProblemHandler.UNAUTHORIZED, "Unauthorized", null);
    }

    private void problem(HttpServletResponse response, HttpStatus status, java.net.URI type, String title,
            String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(type);
        problem.setTitle(title);
        if (detail != null) {
            problem.setDetail(detail);
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), problem);
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
