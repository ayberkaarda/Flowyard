package dev.flowyard.api.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.workflow.LimitsProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Rejects request bodies above {@code flowyard.limits.max-body-bytes} with 413 problem details, before any
 * JSON is parsed. Bodies without a declared length are read up to the limit and replayed.
 */
@Component
// After the token check (ApiTokenFilter): bodies of unauthenticated requests are never read.
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestSizeFilter extends OncePerRequestFilter {

    public static final URI PAYLOAD_TOO_LARGE = URI.create("urn:flowyard:problem:payload-too-large");

    /**
     * Request attribute holding a body another filter already read and bounded (the webhook ingress, ADR 0008): such
     * a request is not checked again.
     */
    public static final String BOUNDED_BODY = RequestSizeFilter.class.getName() + ".boundedBody";

    private final long maxBytes;
    private final ObjectMapper mapper;

    public RequestSizeFilter(LimitsProperties limits, ObjectMapper mapper) {
        this.maxBytes = limits.maxBodyBytes();
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getAttribute(BOUNDED_BODY) != null || dev.flowyard.api.workerapi.WorkerPort.marked(request)) {
            // The worker API bounds its own bodies (ADR 0012).
            chain.doFilter(request, response);
            return;
        }
        long declared = request.getContentLengthLong();
        if (declared > maxBytes) {
            reject(request, response);
            return;
        }
        if (declared >= 0) {
            chain.doFilter(request, response);
            return;
        }
        byte[] body = request.getInputStream().readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxBytes + 1));
        if (body.length > maxBytes) {
            reject(request, response);
            return;
        }
        chain.doFilter(new BufferedBodyRequest(request, body), response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.PAYLOAD_TOO_LARGE,
                "request body exceeds " + maxBytes + " bytes");
        problem.setType(PAYLOAD_TOO_LARGE);
        problem.setTitle("Payload too large");
        problem.setInstance(URI.create(request.getRequestURI()));
        response.setStatus(HttpStatus.PAYLOAD_TOO_LARGE.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        // The unread body is not drained; ask the client to drop the connection.
        response.setHeader("Connection", "close");
        mapper.writeValue(response.getOutputStream(), problem);
    }
}
