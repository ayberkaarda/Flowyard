package dev.flowyard.api.chaos;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.web.ProblemHandler;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/** Chaos settings, and the filter that hides every chaos action while chaos is off. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChaosProperties.class)
class ChaosConfig {

    /**
     * With chaos off, every request below {@code /chaos/} (any verb, any parameters, any spelling Spring would map)
     * is {@code 404} before routing, verb checks or parameter binding, so the actions cannot even be discovered.
     * Runs right after the token filter; {@code GET /chaos} itself stays, it reports {@code enabled: false}.
     */
    @Bean
    FilterRegistrationBean<OncePerRequestFilter> chaosDisabledFilter(ChaosService service, ObjectMapper mapper) {
        OncePerRequestFilter filter = new OncePerRequestFilter() {
            @Override
            protected boolean shouldNotFilter(HttpServletRequest request) {
                return service.enabled();
            }

            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                    FilterChain chain) throws ServletException, IOException {
                if (!isChaosAction(request)) {
                    chain.doFilter(request, response);
                    return;
                }
                ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND,
                        "chaos actions are disabled");
                problem.setType(ProblemHandler.NOT_FOUND);
                problem.setTitle("Not found");
                response.setStatus(HttpStatus.NOT_FOUND.value());
                response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                mapper.writeValue(response.getOutputStream(), problem);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    /** The raw path and the path Spring matches routes with, so neither spelling slips past. */
    static boolean isChaosAction(HttpServletRequest request) {
        String raw = request.getRequestURI().substring(request.getContextPath().length());
        String lookup = UrlPathHelper.defaultInstance.getLookupPathForRequest(request);
        return isBelowChaos(raw) || isBelowChaos(lookup);
    }

    private static boolean isBelowChaos(String path) {
        return path != null && (path.startsWith("/chaos/") || path.startsWith("/chaos;"));
    }
}
