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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Requires the operator token ({@code Authorization: Bearer <token>}) on every request, default deny. Open without
 * it: {@code GET} of the health probes, and {@code GET /events} with a valid single-use ticket. The paths are compared
 * exactly against the raw request URI, so no spelling (trailing slash, case, encoding, dot segments, path
 * parameters) can reach a protected route through an open one; anything unexpected just needs the token.
 */
public class ApiTokenFilter extends OncePerRequestFilter {

    static final Set<String> OPEN_PROBES = Set.of("/actuator/health", "/actuator/health/liveness",
            "/actuator/health/readiness");
    static final String EVENTS = "/events";
    private static final String BEARER = "Bearer ";

    private final byte[] tokenDigest;
    private final EventTickets tickets;
    private final ObjectMapper mapper;

    public ApiTokenFilter(String token, EventTickets tickets, ObjectMapper mapper) {
        this.tokenDigest = digest(token);
        this.tickets = tickets;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean get = "GET".equals(request.getMethod());
        if ((get && OPEN_PROBES.contains(path)) || hasValidToken(request)
                || (get && EVENTS.equals(path) && tickets.redeem(request.getParameter("ticket")))) {
            chain.doFilter(request, response);
            return;
        }
        unauthorized(response);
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
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.UNAUTHORIZED);
        problem.setType(ProblemHandler.UNAUTHORIZED);
        problem.setTitle("Unauthorized");
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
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
