package dev.flowyard.worker.handler.builtin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskHandler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;

/**
 * {@code http.call}: sends one HTTP request with {@link HttpClient}.
 *
 * <p>Input: {@code url} (required, http or https), {@code method} (default GET), {@code body} (a string is sent
 * as-is, any other JSON value is serialized with {@code Content-Type: application/json}), {@code headers} (object
 * of strings), {@code timeoutMillis} (default 10000, at most 300000). The task's idempotency key is sent as
 * {@code Idempotency-Key}. A status of 400 or above fails the attempt. {@code timeoutMillis} bounds the whole
 * exchange, including reading the response body.
 *
 * <p>Output: {@code {"status": n, "body": ...}} where the body is parsed JSON when possible, otherwise text. At most
 * {@code flowyard.worker.http-max-response-bytes} (default 1 MiB) of the body are read; a longer body is stored as
 * that much text with {@code "truncated": true} and never parsed.
 */
@TaskHandler(BuiltInHandlers.HTTP_CALL)
public class HttpCallHandler implements Handler {

    static final long DEFAULT_TIMEOUT_MILLIS = 10_000;
    static final long MAX_TIMEOUT_MILLIS = 300_000;
    static final int DEFAULT_MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    private final HttpClient client;
    private final ObjectMapper mapper;
    private final int maxResponseBytes;

    public HttpCallHandler(HttpClient client, ObjectMapper mapper,
            @Value("${flowyard.worker.http-max-response-bytes:" + DEFAULT_MAX_RESPONSE_BYTES + "}")
            int maxResponseBytes) {
        if (maxResponseBytes < 1) {
            throw new IllegalArgumentException("flowyard.worker.http-max-response-bytes must be positive");
        }
        this.client = client;
        this.mapper = mapper;
        this.maxResponseBytes = maxResponseBytes;
    }

    @Override
    public JsonNode handle(TaskContext context) throws Exception {
        JsonNode input = context.input();
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("http.call needs an input object with a url");
        }
        String url = input.path("url").asText("");
        URI uri = URI.create(url);
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("http.call input.url must be an http or https URL");
        }
        String method = input.path("method").asText("GET").toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) {
            throw new IllegalArgumentException("http.call input.method '" + method + "' is not supported");
        }
        long timeout = input.path("timeoutMillis").asLong(DEFAULT_TIMEOUT_MILLIS);
        if (timeout < 1 || timeout > MAX_TIMEOUT_MILLIS) {
            throw new IllegalArgumentException("http.call input.timeoutMillis must be between 1 and "
                    + MAX_TIMEOUT_MILLIS);
        }

        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(timeout));
        JsonNode body = input.get("body");
        if (body == null || body.isNull()) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else if (body.isTextual()) {
            request.method(method, HttpRequest.BodyPublishers.ofString(body.asText()));
        } else {
            request.header("Content-Type", "application/json");
            request.method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        }
        if (context.idempotencyKey() != null) {
            request.header("Idempotency-Key", context.idempotencyKey());
        }
        JsonNode headers = input.get("headers");
        if (headers != null && headers.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = headers.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> header = fields.next();
                request.setHeader(header.getKey(), header.getValue().asText());
            }
        }

        context.log().info(method + " " + url);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        CompletableFuture<HttpResponse<InputStream>> exchange =
                client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response;
        try {
            response = exchange.get(timeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new HttpTimeoutException(method + " " + url + " timed out after " + timeout + " ms");
        } catch (InterruptedException e) {
            exchange.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
        Body received = readBody(response.body(), deadline, method + " " + url, timeout);
        context.log().info("HTTP " + response.statusCode() + ", " + received.bytes().length + " bytes"
                + (received.truncated() ? " (truncated)" : ""));
        if (response.statusCode() >= 400) {
            throw new IllegalStateException(method + " " + url + " returned HTTP " + response.statusCode());
        }
        ObjectNode output = mapper.createObjectNode().put("status", response.statusCode());
        String text = new String(received.bytes(), StandardCharsets.UTF_8);
        if (received.truncated()) {
            output.put("body", text);
            output.put("truncated", true);
        } else {
            output.set("body", parseBody(text));
        }
        return output;
    }

    private record Body(byte[] bytes, boolean truncated) {
    }

    /**
     * Reads at most {@code maxResponseBytes} before the deadline. The stream is closed when the deadline passes,
     * which ends a blocked read.
     */
    private Body readBody(InputStream stream, long deadline, String call, long timeout) throws IOException {
        AtomicBoolean expired = new AtomicBoolean();
        long remaining = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        CompletableFuture<Void> watchdog = CompletableFuture.runAsync(() -> {
            expired.set(true);
            closeQuietly(stream);
        }, CompletableFuture.delayedExecutor(remaining, TimeUnit.MILLISECONDS));
        try (stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            boolean truncated = false;
            int read;
            while ((read = stream.read(buffer)) != -1) {
                int room = maxResponseBytes - out.size();
                if (read > room) {
                    out.write(buffer, 0, room);
                    truncated = true;
                    break;
                }
                out.write(buffer, 0, read);
            }
            if (expired.get()) {
                throw new HttpTimeoutException(call + " timed out after " + timeout + " ms");
            }
            return new Body(out.toByteArray(), truncated);
        } catch (IOException e) {
            if (expired.get()) {
                throw new HttpTimeoutException(call + " timed out after " + timeout + " ms while reading the body");
            }
            throw e;
        } finally {
            watchdog.cancel(false);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // Closing only serves to unblock the reader.
        }
    }

    private JsonNode parseBody(String text) {
        if (text.isEmpty()) {
            return mapper.nullNode();
        }
        try {
            return mapper.readTree(text);
        } catch (JsonProcessingException e) {
            return mapper.getNodeFactory().textNode(text);
        }
    }
}
