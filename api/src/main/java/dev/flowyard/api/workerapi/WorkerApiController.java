package dev.flowyard.api.workerapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.api.workerapi.CredentialRepository.Credential;
import dev.flowyard.api.workerapi.SessionService.Registration;
import dev.flowyard.api.workerapi.SessionService.Session;
import dev.flowyard.api.workerapi.WorkerApiService.ClaimResult;
import dev.flowyard.api.workerapi.WorkerApiService.Lease;
import dev.flowyard.api.workerapi.WorkerApiService.LogLine;
import dev.flowyard.api.workerapi.WorkerApiService.TaskResult;
import dev.flowyard.api.workerapi.WorkerProblems.Problem;
import dev.flowyard.common.execution.FailureKind;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The worker API's routes ({@code /worker/v1}, ADR 0012), served only on the worker port. Bodies are read here, bounded
 * before parsing, and parsed strictly (duplicate members and unknown members refused, numbers kept exact). Errors are
 * worker problems with a {@code code}; task-level results are {@code 200} with a {@code result}.
 */
@RestController
@ConditionalOnProperty(name = "flowyard.worker-api.enabled", havingValue = "true")
class WorkerApiController {

    static final String SESSION_HEADER = "Flowyard-Session";
    private static final Logger log = LoggerFactory.getLogger(WorkerApiController.class);
    private static final Pattern INSTANCE = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Pattern KIND = Pattern.compile("[a-z0-9-]{1,20}");
    private static final Pattern VERSION = Pattern.compile("[\\x20-\\x7E]{1,40}");
    private static final Set<String> LEVELS = Set.of("DEBUG", "INFO", "WARN", "ERROR");
    private static final Set<String> RELEASE_REASONS = Set.of("shutdown", "stale_claim", "fan_in_unavailable");
    private static final int PROTOCOL = 1;

    private final SessionService sessions;
    private final WorkerApiService service;
    private final WorkerApiProperties properties;
    private final WorkerApiMetrics metrics;
    private final ObjectMapper mapper;
    /**
     * Requests reading a body over {@link #LARGE_BODY_BYTES} (or of unknown length) at once on this replica: a parsed
     * 4 MiB body can take tens of MB of heap, so their number is bounded and the next one is refused with 429.
     */
    private final java.util.concurrent.Semaphore largeBodies;
    /** Fan-in reads at once on this replica (each answer up to max-fan-in-bytes); the sibling of largeBodies. */
    private final java.util.concurrent.Semaphore largeFanIns;

    static final long LARGE_BODY_BYTES = 64 * 1024;
    private static final String LARGE_BODY = WorkerApiController.class.getName() + ".largeBody";

    WorkerApiController(SessionService sessions, WorkerApiService service, WorkerApiProperties properties,
            WorkerApiMetrics metrics, WorkerApiConfig.WorkerApiJson json) {
        this.sessions = sessions;
        this.service = service;
        this.properties = properties;
        this.metrics = metrics;
        this.mapper = json.mapper();
        this.largeBodies = new java.util.concurrent.Semaphore(properties.maxLargeBodies());
        this.largeFanIns = new java.util.concurrent.Semaphore(properties.maxLargeBodies());
    }

    // ---- Sessions ----

    @PostMapping("/worker/v1/sessions")
    ResponseEntity<ObjectNode> register(HttpServletRequest request) throws IOException {
        return timed(request, "register", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxRequestBytes(),
                    Set.of("protocol", "instance", "incarnation", "kind", "version", "handlers", "concurrency"));
            int protocol = body.integer("protocol", true);
            if (protocol != PROTOCOL) {
                throw new Problem(HttpStatus.UPGRADE_REQUIRED, WorkerProblems.PROTOCOL_VERSION,
                        "this server speaks protocol " + PROTOCOL);
            }
            String instance = body.text("instance", INSTANCE, true);
            UUID incarnation = body.uuid("incarnation", true);
            String kind = body.text("kind", KIND, true);
            String version = body.text("version", VERSION, false);
            List<String> handlers = body.texts("handlers", 1000);
            int concurrency = body.integer("concurrency", true);
            if (concurrency < 1 || concurrency > properties.maxClaimBatch()) {
                throw invalid("concurrency must be between 1 and " + properties.maxClaimBatch());
            }
            Session session = sessions.register(credential.name(),
                    new Registration(instance, incarnation, kind, version, handlers, concurrency));
            ObjectNode out = mapper.createObjectNode();
            out.put("sessionId", session.sessionId().toString());
            out.put("workerId", session.workerId());
            out.put("leaseMillis", properties.leaseDuration().toMillis());
            out.put("heartbeatMillis", properties.heartbeatInterval().toMillis());
            out.put("pollMillis", properties.pollInterval().toMillis());
            out.put("maxPollMillis", properties.maxPollInterval().toMillis());
            out.put("maxClaimBatch", properties.maxClaimBatch());
            out.put("maxOutputBytes", properties.maxOutputBytes());
            out.put("maxLogLinesPerCall", properties.maxLogLinesPerCall());
            out.put("maxLogMessageChars", properties.maxLogMessageChars());
            out.putArray("features").add("log-seq");
            return ResponseEntity.status(HttpStatus.CREATED).body(out);
        }, r -> "created");
    }

    @PostMapping("/worker/v1/sessions/end")
    ResponseEntity<Void> end(HttpServletRequest request) throws IOException {
        return timed(request, "end", () -> {
            Credential credential = credential(request);
            body(request, properties.maxRequestBytes(), Set.of()).allowEmpty();
            Session session = sessions.identify(sessionId(request), credential.name());
            sessions.end(session);
            return ResponseEntity.noContent().<Void>build();
        }, r -> "ended");
    }

    // ---- Claims and heartbeats ----

    @PostMapping("/worker/v1/claims")
    ResponseEntity<ObjectNode> claim(HttpServletRequest request) throws IOException {
        return timed(request, "claim", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxRequestBytes(), Set.of("max", "reconcile", "held"));
            int max = body.integer("max", true);
            if (max < 1 || max > 1000) {
                throw invalid("max must be between 1 and 1000");
            }
            boolean reconcile = body.bool("reconcile");
            List<UUID> held = body.uuids("held", 1000);
            Session session = sessions.requireCurrent(sessionId(request), credential.name());
            if (held.size() > session.concurrency()) {
                throw invalid("held lists more tasks than the session's concurrency");
            }
            ClaimResult result = service.claim(session, credential.maxLeases(), max, reconcile, held);
            // A reconciling claim always counts: it can hand back and claim the same tasks for ever without spending an
            // attempt, so the request rate is what bounds it.
            if (!reconcile && !result.tasks().isEmpty()) {
                WorkerAuthFilter.productive(request);
            }
            ObjectNode out = mapper.createObjectNode();
            ArrayNode tasks = out.putArray("tasks");
            result.tasks().forEach(tasks::add);
            ArrayNode millis = out.putArray("claimMillis");
            result.claimMillis().forEach(millis::add);
            out.put("tailRows", result.tailRows());
            out.put("fallback", result.fallback());
            out.put("capped", result.capped());
            return ResponseEntity.ok(out);
        }, r -> r.getBody() == null || !r.getBody().path("tasks").isEmpty() ? "claimed"
                : r.getBody().path("capped").asBoolean() ? "capped" : "empty");
    }

    @PostMapping("/worker/v1/heartbeats")
    ResponseEntity<ObjectNode> heartbeat(HttpServletRequest request) throws IOException {
        return timed(request, "heartbeat", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxRequestBytes(), Set.of("leases"));
            Session session = sessions.identify(sessionId(request), credential.name());
            List<Lease> leases = new ArrayList<>();
            for (Body lease : body.objects("leases", Math.max(session.concurrency(), 1),
                    Set.of("taskId", "leaseToken"))) {
                leases.add(new Lease(lease.uuid("taskId", true), lease.uuid("leaseToken", true)));
            }
            sessions.seen(session);
            ObjectNode out = mapper.createObjectNode();
            ArrayNode items = out.putArray("leases");
            service.heartbeat(session, leases).values().forEach(items::add);
            out.putArray("directives");
            return ResponseEntity.ok(out);
        }, r -> "ok");
    }

    // ---- Task calls ----

    @PostMapping("/worker/v1/tasks/{taskId}/fan-in")
    ResponseEntity<ObjectNode> fanIn(@PathVariable UUID taskId, HttpServletRequest request) throws IOException {
        return timed(request, "fan_in", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxRequestBytes(), Set.of("leaseToken"));
            Session session = sessions.identify(sessionId(request), credential.name());
            // A fan-in answer can be as large as max-fan-in-bytes (built as a tree here): as many are served at once
            // per replica as there are permits, beyond that 429.
            if (!largeFanIns.tryAcquire()) {
                metrics.rejected("large_bodies");
                throw new Problem(HttpStatus.TOO_MANY_REQUESTS, WorkerProblems.RATE_LIMITED,
                        "too many fan-in reads at once on this server; retry", 1000L);
            }
            try {
                return ResponseEntity.ok(service.fanIn(session, taskId, body.uuid("leaseToken", true)));
            } finally {
                largeFanIns.release();
            }
        }, r -> r.getBody() == null ? "error" : r.getBody().path("result").asText());
    }

    @PostMapping("/worker/v1/tasks/{taskId}/logs")
    ResponseEntity<ObjectNode> logs(@PathVariable UUID taskId, HttpServletRequest request) throws IOException {
        return timed(request, "logs", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxRequestBytes(), Set.of("leaseToken", "attempt", "seq", "lines"));
            UUID token = body.uuid("leaseToken", true);
            int attempt = body.integer("attempt", true);
            Integer seq = body.node.hasNonNull("seq") ? body.integer("seq", true) : null;
            if (seq != null && (seq < 1 || seq > LeaseReceipts.MAX_SEQ)) {
                throw invalid("seq must be between 1 and " + LeaseReceipts.MAX_SEQ);
            }
            List<LogLine> lines = lines(body, "lines", true);
            Session session = sessions.identify(sessionId(request), credential.name());
            ObjectNode out = service.logs(session, taskId, token, attempt, seq, lines);
            if ("budget_exhausted".equals(out.path("result").asText())) {
                metrics.rejected("log_budget");
            }
            return ResponseEntity.ok(out);
        }, r -> r.getBody() == null ? "error" : r.getBody().path("result").asText());
    }

    @PostMapping("/worker/v1/tasks/{taskId}/complete")
    ResponseEntity<ObjectNode> complete(@PathVariable UUID taskId, HttpServletRequest request) throws IOException {
        return timed(request, "complete", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxOutputBytes(), Set.of("leaseToken", "attempt", "output", "logs"));
            UUID token = body.uuid("leaseToken", true);
            int attempt = body.integer("attempt", true);
            JsonNode output = body.node.get("output");
            List<LogLine> lines = lines(body, "logs", false);
            Session session = sessions.identify(sessionId(request), credential.name());
            return ResponseEntity.ok(outcome(request,
                    service.complete(session, taskId, token, attempt, output, lines)));
        }, r -> r.getBody() == null ? "error" : r.getBody().path("result").asText());
    }

    @PostMapping("/worker/v1/tasks/{taskId}/fail")
    ResponseEntity<ObjectNode> fail(@PathVariable UUID taskId, HttpServletRequest request) throws IOException {
        return timed(request, "fail", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxOutputBytes(),
                    Set.of("leaseToken", "attempt", "kind", "error", "logs"));
            UUID token = body.uuid("leaseToken", true);
            int attempt = body.integer("attempt", true);
            String kindName = body.text("kind", null, true);
            FailureKind kind = switch (kindName) {
                case "handler_error" -> FailureKind.HANDLER_ERROR;
                case "timeout" -> FailureKind.ATTEMPT_TIMEOUT;
                default -> throw invalid("kind must be handler_error or timeout");
            };
            String error = body.text("error", null, true);
            List<LogLine> lines = lines(body, "logs", false);
            Session session = sessions.identify(sessionId(request), credential.name());
            return ResponseEntity.ok(outcome(request,
                    service.fail(session, taskId, token, attempt, kind, error, lines)));
        }, r -> r.getBody() == null ? "error" : r.getBody().path("result").asText());
    }

    @PostMapping("/worker/v1/tasks/{taskId}/release")
    ResponseEntity<ObjectNode> release(@PathVariable UUID taskId, HttpServletRequest request) throws IOException {
        return timed(request, "release", () -> {
            Credential credential = credential(request);
            Body body = body(request, properties.maxRequestBytes(), Set.of("leaseToken", "attempt", "reason"));
            UUID token = body.uuid("leaseToken", true);
            int attempt = body.integer("attempt", true);
            String reason = body.text("reason", null, true);
            if (!RELEASE_REASONS.contains(reason)) {
                throw invalid("reason must be one of " + RELEASE_REASONS);
            }
            Session session = sessions.identify(sessionId(request), credential.name());
            return ResponseEntity.ok(json(service.release(session, taskId, token, attempt, reason)));
        }, r -> r.getBody() == null ? "error" : r.getBody().path("result").asText());
    }

    // ---- Errors ----

    @ExceptionHandler(Problem.class)
    ResponseEntity<Map<String, Object>> problem(Problem problem, HttpServletResponse response) {
        if (problem.status() == HttpStatus.BAD_REQUEST) {
            metrics.rejected("invalid");
        } else if (problem.status() == HttpStatus.PAYLOAD_TOO_LARGE) {
            metrics.rejected("too_large");
            response.setHeader("Connection", "close");
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(problem.status())
                .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON);
        if (problem.retryAfterMillis() != null) {
            builder.header("Retry-After", Long.toString(Math.max(1, (problem.retryAfterMillis() + 999) / 1000)));
        }
        return builder.body(WorkerProblems.body(problem.status(), problem.code(), problem.getMessage(),
                problem.retryAfterMillis()));
    }

    /** The database failed or no connection of the worker API's pool was free in time: retry. */
    @ExceptionHandler({DataAccessException.class, org.springframework.transaction.TransactionException.class})
    ResponseEntity<Map<String, Object>> database(RuntimeException e) {
        log.warn("Worker API call failed in the database: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                .header("Retry-After", "1")
                .body(WorkerProblems.body(HttpStatus.SERVICE_UNAVAILABLE, WorkerProblems.UNAVAILABLE,
                        "the database could not be reached; retry", 1000L));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> unexpected(Exception e) {
        log.error("Worker API call failed", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                .body(WorkerProblems.body(HttpStatus.INTERNAL_SERVER_ERROR, WorkerProblems.INTERNAL,
                        "the request could not be processed", null));
    }

    // ---- Helpers ----

    /** Runs a call, recording its duration and result; problems are recorded by their HTTP status class. */
    private <T> ResponseEntity<T> timed(HttpServletRequest request, String call, Supplier<ResponseEntity<T>> body,
            java.util.function.Function<ResponseEntity<T>, String> result) {
        long started = System.nanoTime();
        try {
            ResponseEntity<T> response = body.get();
            metrics.request(call, result.apply(response), System.nanoTime() - started);
            return response;
        } catch (Problem p) {
            metrics.request(call, p.status().series().name().toLowerCase(java.util.Locale.ROOT),
                    System.nanoTime() - started);
            throw p;
        } catch (RuntimeException e) {
            metrics.request(call, "error", System.nanoTime() - started);
            throw e;
        } finally {
            if (Boolean.TRUE.equals(request.getAttribute(LARGE_BODY))) {
                request.removeAttribute(LARGE_BODY);
                largeBodies.release();
            }
        }
    }

    /** The credential the worker filter authenticated; a request that did not pass it does not exist here. */
    private static Credential credential(HttpServletRequest request) {
        Object credential = request.getAttribute(WorkerAuthFilter.CREDENTIAL);
        if (!WorkerPort.marked(request) || !(credential instanceof Credential c)) {
            throw new Problem(HttpStatus.NOT_FOUND, WorkerProblems.NOT_FOUND, "no such route");
        }
        return c;
    }

    private static UUID sessionId(HttpServletRequest request) {
        String value = request.getHeader(SESSION_HEADER);
        if (value == null) {
            throw new Problem(HttpStatus.NOT_FOUND, WorkerProblems.SESSION_UNKNOWN,
                    "the " + SESSION_HEADER + " header is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new Problem(HttpStatus.NOT_FOUND, WorkerProblems.SESSION_UNKNOWN, "no such session");
        }
    }

    /** The answer to an outcome call; one that ended the attempt, not a repeat, is free of the request rate. */
    private ObjectNode outcome(HttpServletRequest request, TaskResult result) {
        boolean ended = !Boolean.TRUE.equals(result.replayed())
                && (WorkerApiService.SUCCEEDED.equals(result.result())
                        || WorkerApiService.RETRY_SCHEDULED.equals(result.result())
                        || WorkerApiService.DEAD.equals(result.result()));
        if (ended) {
            WorkerAuthFilter.productive(request);
        }
        return json(result);
    }

    private ObjectNode json(TaskResult result) {
        ObjectNode out = mapper.createObjectNode();
        out.put("result", result.result());
        if (result.replayed() != null) {
            out.put("replayed", result.replayed());
        }
        if (result.retryInMillis() != null) {
            out.put("retryInMillis", result.retryInMillis());
        }
        if (result.attempt() != null) {
            out.put("attempt", result.attempt());
            out.put("maxAttempts", result.maxAttempts());
        }
        if (result.recordMillis() != null) {
            out.put("recordMillis", result.recordMillis());
        }
        if (result.readied() != null) {
            out.put("readied", result.readied());
        }
        return out;
    }

    private List<LogLine> lines(Body body, String member, boolean required) {
        List<LogLine> lines = new ArrayList<>();
        if (!required && !body.node.has(member)) {
            return lines;
        }
        for (Body line : body.objects(member, properties.maxLogLinesPerCall(), Set.of("level", "message"))) {
            String level = line.text("level", null, true);
            if (!LEVELS.contains(level)) {
                throw invalid(member + "[].level must be one of " + LEVELS);
            }
            lines.add(new LogLine(level, line.text("message", null, true)));
        }
        return lines;
    }

    private static Problem invalid(String detail) {
        return new Problem(HttpStatus.BAD_REQUEST, WorkerProblems.INVALID_REQUEST, detail);
    }

    /** Reads at most {@code limit} bytes of the body and parses it strictly; {@code 413} beyond, before parsing. */
    private Body body(HttpServletRequest request, int limit, Set<String> allowed) {
        byte[] bytes;
        try {
            long declared = request.getContentLengthLong();
            if (declared > limit) {
                throw new Problem(HttpStatus.PAYLOAD_TOO_LARGE, WorkerProblems.TOO_LARGE,
                        "request body exceeds " + limit + " bytes");
            }
            if ((declared < 0 || declared > LARGE_BODY_BYTES) && limit > LARGE_BODY_BYTES
                    && request.getAttribute(LARGE_BODY) == null) {
                if (!largeBodies.tryAcquire()) {
                    metrics.rejected("large_bodies");
                    throw new Problem(HttpStatus.TOO_MANY_REQUESTS, WorkerProblems.RATE_LIMITED,
                            "too many large request bodies at once on this server; retry", 1000L);
                }
                // Released when the call ends (timed).
                request.setAttribute(LARGE_BODY, Boolean.TRUE);
            }
            try (InputStream in = request.getInputStream()) {
                bytes = in.readNBytes(limit + 1);
            }
        } catch (IOException e) {
            throw invalid("the request body could not be read");
        }
        if (bytes.length > limit) {
            throw new Problem(HttpStatus.PAYLOAD_TOO_LARGE, WorkerProblems.TOO_LARGE,
                    "request body exceeds " + limit + " bytes");
        }
        if (bytes.length == 0) {
            return new Body(mapper.createObjectNode(), "", true);
        }
        JsonNode tree;
        try {
            tree = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        } catch (JsonProcessingException e) {
            throw invalid("malformed JSON: " + e.getOriginalMessage());
        } catch (IOException e) {
            throw invalid("malformed JSON");
        }
        if (!(tree instanceof ObjectNode object)) {
            throw invalid("the body must be a JSON object");
        }
        Body body = new Body(object, "", false);
        body.allowOnly(allowed);
        return body;
    }

    /** A JSON object of a request with typed, strict accessors; paths in errors as {@code a.b[0].c}. */
    static final class Body {

        final ObjectNode node;
        private final String path;
        private final boolean empty;

        Body(ObjectNode node, String path, boolean empty) {
            this.node = node;
            this.path = path;
            this.empty = empty;
        }

        void allowEmpty() {
            // An empty body (no bytes) or an empty object.
        }

        void allowOnly(Set<String> allowed) {
            Iterator<String> names = node.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (!allowed.contains(name)) {
                    throw invalid(at(name) + ": unknown field");
                }
            }
        }

        private String at(String member) {
            return path.isEmpty() ? member : path + "." + member;
        }

        private JsonNode value(String member, boolean required) {
            JsonNode value = node.get(member);
            if (value == null || value.isNull()) {
                if (required) {
                    throw invalid(at(member) + ": required");
                }
                return null;
            }
            return value;
        }

        int integer(String member, boolean required) {
            JsonNode value = value(member, required);
            if (value == null) {
                return 0;
            }
            if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                throw invalid(at(member) + ": must be an integer");
            }
            return value.intValue();
        }

        boolean bool(String member) {
            JsonNode value = value(member, false);
            if (value == null) {
                return false;
            }
            if (!value.isBoolean()) {
                throw invalid(at(member) + ": must be a boolean");
            }
            return value.booleanValue();
        }

        String text(String member, Pattern pattern, boolean required) {
            JsonNode value = value(member, required);
            if (value == null) {
                return null;
            }
            if (!value.isTextual()) {
                throw invalid(at(member) + ": must be a string");
            }
            if (pattern != null && !pattern.matcher(value.textValue()).matches()) {
                throw invalid(at(member) + ": must match " + pattern.pattern());
            }
            return value.textValue();
        }

        UUID uuid(String member, boolean required) {
            String text = text(member, null, required);
            if (text == null) {
                return null;
            }
            try {
                UUID uuid = UUID.fromString(text);
                if (!uuid.toString().equals(text.toLowerCase(java.util.Locale.ROOT))) {
                    throw new IllegalArgumentException();
                }
                return uuid;
            } catch (IllegalArgumentException e) {
                throw invalid(at(member) + ": must be a UUID");
            }
        }

        List<String> texts(String member, int max) {
            List<String> out = new ArrayList<>();
            for (JsonNode element : array(member, max, true)) {
                if (!element.isTextual() || element.textValue().isEmpty() || element.textValue().length() > 100) {
                    throw invalid(at(member) + ": must be non-empty strings of at most 100 characters");
                }
                out.add(element.textValue());
            }
            return out;
        }

        List<UUID> uuids(String member, int max) {
            List<UUID> out = new ArrayList<>();
            int i = 0;
            for (JsonNode element : array(member, max, false)) {
                ObjectNode holder = JsonNodeHolder.of(element);
                out.add(new Body(holder, at(member) + "[" + i++ + "]", false).uuid("v", true));
            }
            return out;
        }

        List<Body> objects(String member, int max, Set<String> allowed) {
            List<Body> out = new ArrayList<>();
            int i = 0;
            for (JsonNode element : array(member, max, true)) {
                if (!(element instanceof ObjectNode object)) {
                    throw invalid(at(member) + "[" + i + "]: must be an object");
                }
                Body body = new Body(object, at(member) + "[" + i++ + "]", false);
                body.allowOnly(allowed);
                out.add(body);
            }
            return out;
        }

        private List<JsonNode> array(String member, int max, boolean required) {
            JsonNode value = value(member, required);
            if (value == null) {
                return List.of();
            }
            if (!value.isArray()) {
                throw invalid(at(member) + ": must be an array");
            }
            if (value.size() > max) {
                throw invalid(at(member) + ": at most " + max + " entries");
            }
            List<JsonNode> out = new ArrayList<>();
            value.forEach(out::add);
            return out;
        }
    }

    /** Wraps a bare value as {@code {"v": value}} so the typed accessors can check it. */
    private static final class JsonNodeHolder {
        static ObjectNode of(JsonNode value) {
            ObjectNode holder = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            holder.set("v", value);
            return holder;
        }
    }
}
