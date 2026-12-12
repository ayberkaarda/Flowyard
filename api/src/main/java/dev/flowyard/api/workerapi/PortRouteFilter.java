package dev.flowyard.api.workerapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps the two ports apart (ADR 0012), before any other filter: on the worker port only the worker API's exact
 * paths exist, and on the operator port no worker API path does. Everything else is answered {@code 404} here.
 * Registered for the {@code REQUEST} and {@code ERROR} dispatches: an error on the worker port (one raised by Tomcat
 * itself, or an exception) is answered with a worker problem and never rendered by {@code /error}.
 */
public class PortRouteFilter extends OncePerRequestFilter {

    /** The worker API's paths, compared with the raw request URI, so no spelling can reach another route. */
    static final Pattern WORKER_PATHS = Pattern.compile("^/worker/v1/(sessions|sessions/end|claims|heartbeats|"
            + "tasks/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/(fan-in|logs|complete|fail|release))$");

    private final WorkerPort workerPort;
    private final ObjectMapper mapper;

    public PortRouteFilter(WorkerPort workerPort, ObjectMapper mapper) {
        this.workerPort = workerPort;
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String uri = request.getRequestURI().substring(request.getContextPath().length());
        if (workerPort.isWorkerRequest(request)) {
            if (request.getDispatcherType() == DispatcherType.ERROR) {
                Object status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
                int code = status instanceof Integer s ? s : 500;
                HttpStatus httpStatus = HttpStatus.resolve(code) == null ? HttpStatus.INTERNAL_SERVER_ERROR
                        : HttpStatus.valueOf(code);
                WorkerProblems.write(response, mapper, httpStatus, WorkerProblems.codeFor(code), null, null);
                return;
            }
            if (!WORKER_PATHS.matcher(uri).matches()) {
                WorkerProblems.write(response, mapper, HttpStatus.NOT_FOUND, WorkerProblems.NOT_FOUND,
                        "no such worker API route", null);
                return;
            }
            request.setAttribute(WorkerPort.WORKER_REQUEST, Boolean.TRUE);
            chain.doFilter(request, response);
            return;
        }
        if (isWorkerPath(request, uri)) {
            WorkerProblems.write(response, mapper, HttpStatus.NOT_FOUND, WorkerProblems.NOT_FOUND,
                    "the worker API is served on its own port", null);
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * A worker API path on the operator port, raw or as the container decoded and normalised it. The worker API's
     * controller also refuses any request this filter did not mark as one of the worker port, so a spelling that
     * slipped past both checks still finds no route.
     */
    private static boolean isWorkerPath(HttpServletRequest request, String uri) {
        String raw = uri.toLowerCase(Locale.ROOT);
        String decoded = (request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo()))
                .toLowerCase(Locale.ROOT);
        return raw.startsWith("/worker/") || decoded.startsWith("/worker/");
    }
}
