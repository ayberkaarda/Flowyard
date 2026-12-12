package dev.flowyard.api.leader;

import dev.flowyard.api.security.ApiTokenFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code X-Flowyard-Instance: <instanceId>} on every response to a request that passed authentication (a valid token
 * or stream ticket, marked by {@link ApiTokenFilter}). Registered right after the token filter; rejected requests and
 * the open health probes never carry it, so the container id is not shown to anyone without the token. In anonymous
 * mode (no token filter) every request but the health probes carries it.
 */
public class InstanceHeaderFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Flowyard-Instance";

    private final String instanceId;
    private final boolean authenticationEnforced;

    /** Requests that never get the header: those of the worker API's port (ADR 0012); none by default. */
    private final java.util.function.Predicate<HttpServletRequest> skip;

    public InstanceHeaderFilter(String instanceId, boolean authenticationEnforced) {
        this(instanceId, authenticationEnforced, request -> false);
    }

    public InstanceHeaderFilter(String instanceId, boolean authenticationEnforced,
            java.util.function.Predicate<HttpServletRequest> skip) {
        this.instanceId = instanceId;
        this.authenticationEnforced = authenticationEnforced;
        this.skip = skip;
    }

    /** The worker port never shows the instance id, not even in anonymous mode. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return skip.test(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean authenticated = Boolean.TRUE.equals(request.getAttribute(ApiTokenFilter.AUTHENTICATED));
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (authenticated || (!authenticationEnforced && !path.startsWith("/actuator/health"))) {
            response.setHeader(HEADER, instanceId);
        }
        chain.doFilter(request, response);
    }
}
