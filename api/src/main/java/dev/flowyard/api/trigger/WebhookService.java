package dev.flowyard.api.trigger;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import dev.flowyard.api.trigger.TriggerFiring.Delivery;
import dev.flowyard.api.trigger.TriggerFiring.WebhookAnswer;
import dev.flowyard.api.trigger.TriggerMetrics.WebhookResult;
import dev.flowyard.api.trigger.TriggerRepository.FiringRow;
import dev.flowyard.api.web.HttpProblemException;
import dev.flowyard.api.web.NulCharacters;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

/**
 * Steps 6 to 9 of a webhook request (ADR 0008, "Processing order"), after the ingress filter: the signature against
 * the cached secrets (reloaded once when nothing matches and the entry is older than 1 s), the body, the deduplication
 * key, and the final decision under the row lock ({@link TriggerFiring#webhook}). Every 401 has the same body.
 */
public class WebhookService {

    private final WebhookSecretCache cache;
    private final TriggerFiring firing;
    private final TriggerMetrics metrics;
    private final WebhookIngressFilter ingress;
    private final ObjectMapper mapper;

    public WebhookService(WebhookSecretCache cache, TriggerFiring firing, TriggerMetrics metrics,
            WebhookIngressFilter ingress, ObjectMapper mapper) {
        this.cache = cache;
        this.firing = firing;
        this.metrics = metrics;
        this.ingress = ingress;
        this.mapper = mapper;
    }

    public ResponseEntity<Object> handle(UUID id, String timestamp, List<byte[]> signatures, byte[] body,
            String contentType, String client) {
        // 6. Trigger and secret from the cache; a mismatch reloads the entry once (coalesced with a reload another
        // request already made), so a secret rotated a moment ago on another replica is never refused.
        byte[] signed = signedBytes(timestamp, body);
        WebhookSecretCache.Entry entry = cache.get(id);
        if (!matches(entry, signed, signatures)) {
            entry = cache.reloadNewerThan(id, entry);
        }
        if (!matches(entry, signed, signatures)) {
            boolean keyMismatch = entry.webhook() && entry.current() == null;
            return reject(id, client, keyMismatch ? WebhookResult.KEY_MISMATCH : WebhookResult.UNAUTHORIZED);
        }
        // 7. Body: zero bytes is JSON null; anything else must be one JSON document.
        JsonNode parsed;
        if (body.length == 0) {
            parsed = NullNode.getInstance();
        } else {
            if (!isJson(contentType)) {
                return problem(id, client, WebhookResult.UNSUPPORTED_MEDIA_TYPE, HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                        "Unsupported media type", "Content-Type must be application/json", Map.of());
            }
            try {
                parsed = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            } catch (IOException e) {
                parsed = null;
            }
            if (parsed == null || parsed.isMissingNode()) {
                return problem(id, client, WebhookResult.BAD_REQUEST, HttpStatus.BAD_REQUEST, "Bad request",
                        "body is not valid JSON", Map.of());
            }
            if (NulCharacters.contains(parsed)) {
                return problem(id, client, WebhookResult.BAD_REQUEST, HttpStatus.BAD_REQUEST, "Bad request",
                        "body contains the character U+0000, which cannot be stored", Map.of());
            }
        }
        // 8. Deduplication key over the signed bytes, 9. the decision under the row lock.
        Delivery delivery = new Delivery(timestamp, signatures, body, parsed, Delivery.dedupeKey(timestamp, body));
        WebhookAnswer answer;
        try {
            try {
                answer = firing.webhook(id, delivery);
            } catch (DuplicateKeyException e) {
                // A concurrent copy of this delivery committed first (only possible without the row lock): the
                // unique receipt rolled this one back, run included; answer with the committed receipt.
                answer = firing.webhook(id, delivery);
            }
        } catch (TriggerFiring.TriggerBusyException e) {
            return problem(id, client, WebhookResult.BUSY, HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable",
                    e.getMessage(), Map.of(HttpHeaders.RETRY_AFTER, "1"));
        } catch (HttpProblemException e) {
            WebhookResult result = e.status() == HttpStatus.PAYLOAD_TOO_LARGE ? WebhookResult.TOO_LARGE
                    : WebhookResult.BAD_REQUEST;
            return problem(id, client, result, e.status(), e.title(), e.getMessage(), e.headers());
        }
        return switch (answer.status()) {
            case STARTED -> accepted(id, answer.firing(), WebhookResult.ACCEPTED, HttpStatus.ACCEPTED, false);
            case FAILED -> accepted(id, answer.firing(), WebhookResult.FAILED, HttpStatus.ACCEPTED, false);
            case DUPLICATE -> accepted(id, answer.firing(), WebhookResult.DUPLICATE, HttpStatus.OK, true);
            case UNAUTHORIZED -> reject(id, client, WebhookResult.UNAUTHORIZED);
            case KEY_MISMATCH -> reject(id, client, WebhookResult.KEY_MISMATCH);
            case STALE -> reject(id, client, WebhookResult.STALE);
            case PAUSED -> problem(id, client, WebhookResult.PAUSED, HttpStatus.CONFLICT, "Conflict",
                    "the trigger is paused", Map.of());
            case RATE_LIMITED -> problem(id, client, WebhookResult.RATE_LIMITED, HttpStatus.TOO_MANY_REQUESTS,
                    "Too many requests", "the trigger's rate limit is reached",
                    Map.of(HttpHeaders.RETRY_AFTER, Long.toString(answer.retryAfterSeconds())));
        };
    }

    private static byte[] signedBytes(String timestamp, byte[] body) {
        return new Delivery(timestamp, List.of(), body, null, null).signedBytes();
    }

    /**
     * A readable current secret is required (an unreadable one is a key mismatch even when the previous one still
     * decrypts); the previous one counts only within its grace by this replica's clock. Every candidate is compared,
     * so the time taken does not tell which one matched.
     */
    private static boolean matches(WebhookSecretCache.Entry entry, byte[] signed, List<byte[]> signatures) {
        if (!entry.webhook() || entry.current() == null) {
            return false;
        }
        byte[] previous = entry.previous() != null && entry.previousUntil() != null
                && entry.previousUntil().isAfter(Instant.now()) ? entry.previous() : null;
        boolean match = false;
        for (byte[] secret : new byte[][] {entry.current(), previous}) {
            if (secret == null) {
                continue;
            }
            byte[] expected = SecretBox.hmac(secret, signed);
            for (byte[] signature : signatures) {
                match |= MessageDigest.isEqual(expected, signature);
            }
        }
        return match;
    }

    static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            MediaType type = MediaType.parseMediaType(contentType);
            return type.isCompatibleWith(MediaType.APPLICATION_JSON) && !type.isWildcardSubtype()
                    && !type.isWildcardType()
                    || (!type.isWildcardType() && type.getSubtype().endsWith("+json"));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    private ResponseEntity<Object> accepted(UUID id, FiringRow firing, WebhookResult result, HttpStatus status,
            boolean duplicate) {
        metrics.webhook(result);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("triggerId", id);
        body.put("firingId", firing.id());
        body.put("outcome", firing.outcome());
        body.put("runId", firing.runId());
        body.put("reason", firing.reason());
        body.put("duplicate", duplicate);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private ResponseEntity<Object> reject(UUID id, String client, WebhookResult result) {
        return problem(id, client, result, HttpStatus.UNAUTHORIZED, "Unauthorized", null, Map.of());
    }

    private ResponseEntity<Object> problem(UUID id, String client, WebhookResult result, HttpStatus status,
            String title, String detail, Map<String, String> headers) {
        metrics.webhook(result);
        ingress.logRejection(id, client, result);
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(dev.flowyard.api.web.ProblemHandler.typeFor(status));
        problem.setTitle(title);
        if (detail != null) {
            problem.setDetail(detail);
        }
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        headers.forEach(response::header);
        return response.body(problem);
    }

    /** For tests: the bytes a sender signs. */
    public static byte[] signedBytesFor(String timestamp, String body) {
        return signedBytes(timestamp, body.getBytes(StandardCharsets.UTF_8));
    }
}
