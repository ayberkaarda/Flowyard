package dev.flowyard.api.workerapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.workerapi.CredentialRepository.Credential;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates every request of the worker port with a worker credential (ADR 0012), whatever
 * {@code flowyard.security.allow-anonymous} says: the check is a lookup in the {@link CredentialSnapshot}. A valid
 * credential is then held to its request rate per replica: {@code requests-per-second} plus one per lease it may hold
 * ({@code maxLeases}), burst 2x. The rate is for calls that get nothing done: a call that handed out tasks or recorded
 * an outcome gives its token back ({@link #productive}): it took a task from the queue or ended an attempt, and a
 * fleet of short tasks must not be slowed by the number of its calls. A claim that reconciles always counts, since it
 * can hand back and claim the same tasks without end. Failed checks are counted per replica: beyond {@code
 * max-auth-failures-per-second} their {@code 401} is delayed by up to one second, and beyond {@code max-auth-delayed}
 * delayed answers at once they are refused with {@code 429}. A valid token is never delayed or refused by that
 * throttle.
 */
public class WorkerAuthFilter extends OncePerRequestFilter {

    /** Request attribute holding the authenticated {@link Credential}. */
    public static final String CREDENTIAL = WorkerAuthFilter.class.getName() + ".credential";

    private static final String RATE = WorkerAuthFilter.class.getName() + ".rate";

    private static final Logger log = LoggerFactory.getLogger(WorkerAuthFilter.class);
    private static final String BEARER = "Bearer ";
    private static final Duration LOG_WINDOW = Duration.ofMinutes(1);
    private static final Duration FAILURE_DELAY = Duration.ofSeconds(1);

    private final CredentialSnapshot credentials;
    private final WorkerApiProperties properties;
    private final WorkerApiMetrics metrics;
    private final ObjectMapper mapper;
    private final TokenBucket failures;
    private final AtomicInteger delayed = new AtomicInteger();
    private final Map<String, TokenBucket> rates = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, TokenBucket> eldest) {
                    return size() > CredentialRepository.MAX_CREDENTIALS;
                }
            });
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong nextLogAt = new AtomicLong(System.nanoTime());

    public WorkerAuthFilter(CredentialSnapshot credentials, WorkerApiProperties properties, WorkerApiMetrics metrics,
            ObjectMapper mapper) {
        this.credentials = credentials;
        this.properties = properties;
        this.metrics = metrics;
        this.mapper = mapper;
        this.failures = new TokenBucket(properties.maxAuthFailuresPerSecond(), properties.maxAuthFailuresPerSecond());
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !WorkerPort.marked(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Credential credential = credentials.authenticate(bearer(request));
        if (credential == null) {
            refuse(request, response);
            return;
        }
        double perSecond = (double) properties.requestsPerSecond() + credential.maxLeases();
        TokenBucket rate = rates.computeIfAbsent(credential.name(), n -> new TokenBucket(perSecond, 2 * perSecond));
        long wait = rate.tryTake();
        if (wait > 0) {
            metrics.rejected("rate_limited");
            WorkerProblems.write(response, mapper, HttpStatus.TOO_MANY_REQUESTS, WorkerProblems.RATE_LIMITED,
                    "over the credential's request rate", wait);
            return;
        }
        request.setAttribute(CREDENTIAL, credential);
        request.setAttribute(RATE, rate);
        chain.doFilter(request, response);
    }

    /** Gives the request's token back: the call claimed tasks (without reconciling) or recorded an outcome. */
    static void productive(HttpServletRequest request) {
        if (request.getAttribute(RATE) instanceof TokenBucket rate) {
            rate.giveBack();
        }
    }

    private static String bearer(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
        if (values.size() != 1) {
            return null;
        }
        String value = values.getFirst();
        if (value.length() <= BEARER.length() || !value.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return null;
        }
        return value.substring(BEARER.length());
    }

    /** {@code 401}, delayed when failures exceed their rate, or {@code 429} when too many are delayed already. */
    private void refuse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        logRejection(request);
        if (failures.tryTake() > 0) {
            if (delayed.incrementAndGet() > properties.maxAuthDelayed()) {
                delayed.decrementAndGet();
                metrics.rejected("auth_throttled");
                WorkerProblems.write(response, mapper, HttpStatus.TOO_MANY_REQUESTS, WorkerProblems.RATE_LIMITED,
                        "too many failed authentications", FAILURE_DELAY.toMillis());
                return;
            }
            try {
                Thread.sleep(FAILURE_DELAY);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                delayed.decrementAndGet();
            }
        }
        metrics.rejected("unauthorized");
        WorkerProblems.write(response, mapper, HttpStatus.UNAUTHORIZED, WorkerProblems.UNAUTHORIZED,
                "a valid worker credential is required", null);
    }

    /** At most one log line per minute, with a count; never a header or a token. */
    private void logRejection(HttpServletRequest request) {
        rejected.incrementAndGet();
        long now = System.nanoTime();
        long next = nextLogAt.get();
        if (now - next >= 0 && nextLogAt.compareAndSet(next, now + LOG_WINDOW.toNanos())) {
            log.warn("Rejected {} worker API request(s) without a valid worker credential since the last report "
                    + "(at most one report per {} s); latest: {} {} from {}", rejected.getAndSet(0),
                    LOG_WINDOW.toSeconds(), request.getMethod(), request.getRequestURI(), request.getRemoteAddr());
        }
    }

    /** A token bucket; {@link #tryTake} answers 0 when a token was taken, else the millis until the next one. */
    static final class TokenBucket {

        private final double rate;
        private final double burst;
        private double tokens;
        private long lastNanos;

        TokenBucket(double rate, double burst) {
            this.rate = rate;
            this.burst = burst;
            this.tokens = burst;
            this.lastNanos = System.nanoTime();
        }

        synchronized long tryTake() {
            long now = System.nanoTime();
            tokens = Math.min(burst, tokens + (now - lastNanos) / 1e9 * rate);
            lastNanos = now;
            if (tokens >= 1) {
                tokens -= 1;
                return 0;
            }
            return Math.max(1, (long) Math.ceil((1 - tokens) / rate * 1000));
        }

        synchronized void giveBack() {
            giveBack(1);
        }

        synchronized void giveBack(int n) {
            tokens = Math.min(burst, tokens + n);
        }

        /** Takes {@code n} tokens if available (0), else the millis until they would be. */
        synchronized long tryTake(int n) {
            long now = System.nanoTime();
            tokens = Math.min(burst, tokens + (now - lastNanos) / 1e9 * rate);
            lastNanos = now;
            if (tokens >= n) {
                tokens -= n;
                return 0;
            }
            return Math.max(1, (long) Math.ceil((n - tokens) / rate * 1000));
        }
    }
}
