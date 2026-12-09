package dev.flowyard.api.web;

import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * An error with a status the other exceptions do not cover (401, 413, 415, 429, 503 with {@code Retry-After}),
 * rendered as problem details with the type of its status ({@link ProblemHandler#typeFor}) and the given headers.
 */
public class HttpProblemException extends RuntimeException {

    private final HttpStatus status;
    private final String title;
    private final Map<String, String> headers;

    public HttpProblemException(HttpStatus status, String title, String detail, Map<String, String> headers) {
        super(detail, null, false, false);
        this.status = status;
        this.title = title;
        this.headers = Map.copyOf(headers);
    }

    public HttpProblemException(HttpStatus status, String title, String detail) {
        this(status, title, detail, Map.of());
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }

    public Map<String, String> headers() {
        return headers;
    }
}
