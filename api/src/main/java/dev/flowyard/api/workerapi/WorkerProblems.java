package dev.flowyard.api.workerapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * Problem responses of the worker port (ADR 0012): {@code application/problem+json} with a {@code code} member. The
 * worker filters and the worker API's handlers write them directly and never call {@code sendError}, so nothing on
 * the worker port is rendered by {@code /error}.
 */
public final class WorkerProblems {

    public static final String INVALID_REQUEST = "INVALID_REQUEST";
    public static final String UNAUTHORIZED = "UNAUTHORIZED";
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String SESSION_UNKNOWN = "SESSION_UNKNOWN";
    public static final String SESSION_REPLACED = "SESSION_REPLACED";
    public static final String WORKER_ID_IN_USE = "WORKER_ID_IN_USE";
    public static final String HANDLERS_MISSING = "HANDLERS_MISSING";
    public static final String OUTCOME_CONFLICT = "OUTCOME_CONFLICT";
    public static final String TOO_LARGE = "TOO_LARGE";
    public static final String PROTOCOL_VERSION = "PROTOCOL_VERSION";
    public static final String RATE_LIMITED = "RATE_LIMITED";
    public static final String UNAVAILABLE = "UNAVAILABLE";
    public static final String INTERNAL = "INTERNAL";

    private WorkerProblems() {
    }

    /** A problem raised by a worker API call; rendered by {@link #body}. */
    public static final class Problem extends RuntimeException {

        private final HttpStatus status;
        private final String code;
        private final Long retryAfterMillis;

        public Problem(HttpStatus status, String code, String detail) {
            this(status, code, detail, null);
        }

        public Problem(HttpStatus status, String code, String detail, Long retryAfterMillis) {
            super(detail, null, false, false);
            this.status = status;
            this.code = code;
            this.retryAfterMillis = retryAfterMillis;
        }

        public HttpStatus status() {
            return status;
        }

        public String code() {
            return code;
        }

        public Long retryAfterMillis() {
            return retryAfterMillis;
        }
    }

    /** The problem object. */
    public static Map<String, Object> body(HttpStatus status, String code, String detail, Long retryAfterMillis) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", URI.create("urn:flowyard:problem:worker-api:" + code.toLowerCase(java.util.Locale.ROOT).replace('_', '-')));
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("code", code);
        if (detail != null) {
            body.put("detail", detail);
        }
        if (retryAfterMillis != null) {
            body.put("retryAfterMillis", retryAfterMillis);
        }
        return body;
    }

    /** Writes the problem to {@code response}, with {@code Retry-After} when given. */
    public static void write(HttpServletResponse response, ObjectMapper mapper, HttpStatus status, String code,
            String detail, Long retryAfterMillis) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.resetBuffer();
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (status == HttpStatus.UNAUTHORIZED) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        if (retryAfterMillis != null) {
            response.setHeader("Retry-After", Long.toString(Math.max(1, (retryAfterMillis + 999) / 1000)));
        }
        mapper.writeValue(response.getOutputStream(), body(status, code, detail, retryAfterMillis));
    }

    /** The code of an HTTP status on the worker port, for errors raised outside the worker API's handlers. */
    public static String codeFor(int status) {
        return switch (status) {
            case 400 -> INVALID_REQUEST;
            case 401 -> UNAUTHORIZED;
            case 404 -> NOT_FOUND;
            case 413 -> TOO_LARGE;
            case 429 -> RATE_LIMITED;
            case 503 -> UNAVAILABLE;
            default -> status >= 500 ? INTERNAL : INVALID_REQUEST;
        };
    }
}
