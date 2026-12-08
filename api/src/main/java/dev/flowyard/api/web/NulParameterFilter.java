package dev.flowyard.api.web;

import com.fasterxml.jackson.databind.ObjectMapper;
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
 * Rejects a query string carrying U+0000 ({@code %00}) with 400 problem details. PostgreSQL text cannot hold the
 * character, so such a parameter would otherwise fail in SQL as a 500. Bodies are checked where they are parsed
 * ({@link NulCharacters}); in the path, Tomcat itself rejects {@code %00} (and raw NUL bytes) with its own 400.
 */
@Component
// After the token check (ApiTokenFilter), before the body size check.
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class NulParameterFilter extends OncePerRequestFilter {

    private final ObjectMapper mapper;

    public NulParameterFilter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String query = request.getQueryString();
        if (query != null && query.contains("%00")) {
            ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                    "a query parameter contains the character U+0000, which cannot be stored");
            problem.setType(ProblemHandler.BAD_REQUEST);
            problem.setTitle("Bad request");
            problem.setInstance(URI.create(request.getRequestURI()));
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            mapper.writeValue(response.getOutputStream(), problem);
            return;
        }
        chain.doFilter(request, response);
    }
}
