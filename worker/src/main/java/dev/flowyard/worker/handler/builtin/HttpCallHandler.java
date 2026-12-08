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
import java.net.InetAddress;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

/**
 * {@code http.call}: sends one HTTP request.
 *
 * <p>Input: {@code url} (required, http or https), {@code method} (default GET), {@code body} (a string is sent
 * as-is, any other JSON value is serialized with {@code Content-Type: application/json}), {@code headers} (object
 * of strings), {@code timeoutMillis} (default 10000, at most 300000). The task's idempotency key is sent as
 * {@code Idempotency-Key}. A status of 400 or above fails the attempt. {@code timeoutMillis} bounds the whole
 * exchange, including redirects and reading the response body.
 *
 * <p>Destinations: only public addresses unless allowed by {@code flowyard.worker.http.allow-hosts} or
 * {@code allow-cidrs} ({@link HttpDestinationPolicy}). The check runs on the resolved address the connection uses.
 *
 * <p>Redirects (301, 302, 303, 307, 308) are followed by this handler, at most
 * {@code flowyard.worker.http.max-redirects} (default 5), and every hop is checked against the destination policy
 * again. 303, and 301/302 after a method other than GET or HEAD, continue as GET without a body; 307 and 308 keep
 * method and body, but only within the origin: a 307 or 308 that would send the body to another origin fails the
 * attempt, and so does any redirect from https to http. Once a redirect leaves the origin (scheme, host and port) of the original URL, only
 * {@code Accept}, {@code Accept-Language}, {@code User-Agent} and, while a body is still sent, {@code Content-Type}
 * are sent on; every other author header, including {@code Authorization}, {@code Cookie} and
 * {@code Idempotency-Key}, is dropped. Redirects within the origin keep all headers.
 *
 * <p>Output: {@code {"status": n, "body": ...}} where the body is parsed JSON when possible, otherwise text. A body
 * that is not valid UTF-8 or contains a NUL character is stored as base64 with {@code "bodyEncoding": "base64"}; JSON
 * that contains a NUL character is kept as its raw text. At most {@code flowyard.worker.http-max-response-bytes}
 * (default 1 MiB) of the body are read; a longer body is stored as that much text (or base64) with
 * {@code "truncated": true} and never parsed.
 */
@TaskHandler(BuiltInHandlers.HTTP_CALL)
public class HttpCallHandler implements Handler, AutoCloseable {

    static final long DEFAULT_TIMEOUT_MILLIS = 10_000;
    static final long MAX_TIMEOUT_MILLIS = 300_000;
    static final int DEFAULT_MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    /** Headers the HTTP layer owns; setting them would break framing or the connection. */
    private static final Set<String> RESTRICTED_HEADERS = Set.of("host", "connection", "content-length", "expect",
            "upgrade", "transfer-encoding", "te", "trailer", "keep-alive", "proxy-connection");
    /** Author headers sent on after a redirect has left the original origin. */
    private static final Set<String> CROSS_ORIGIN_HEADERS = Set.of("accept", "accept-language", "user-agent");
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    private final CloseableHttpClient client;
    private final HttpDestinationPolicy policy;
    private final int maxRedirects;
    private final ObjectMapper mapper;
    private final int maxResponseBytes;
    private final long watchdogSlackMillis;

    @Autowired
    public HttpCallHandler(HttpCallProperties properties, ObjectMapper mapper,
            @Value("${flowyard.worker.http-max-response-bytes:" + DEFAULT_MAX_RESPONSE_BYTES + "}")
            int maxResponseBytes) {
        this(HttpDestinationPolicy.of(properties), properties.maxRedirects(), mapper, maxResponseBytes);
    }

    HttpCallHandler(HttpDestinationPolicy policy, int maxRedirects, ObjectMapper mapper, int maxResponseBytes) {
        this(policy, maxRedirects, mapper, maxResponseBytes, 0);
    }

    /**
     * {@code watchdogSlackMillis} delays the overall-deadline watchdog behind the socket timeouts; tests use it to
     * make a socket timeout, not the watchdog, end the exchange.
     */
    HttpCallHandler(HttpDestinationPolicy policy, int maxRedirects, ObjectMapper mapper, int maxResponseBytes,
            long watchdogSlackMillis) {
        this.watchdogSlackMillis = watchdogSlackMillis;
        if (maxResponseBytes < 1) {
            throw new IllegalArgumentException("flowyard.worker.http-max-response-bytes must be positive");
        }
        this.policy = policy;
        this.maxRedirects = maxRedirects;
        this.mapper = mapper;
        this.maxResponseBytes = maxResponseBytes;
        this.client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        // Connections go only to addresses the policy returned: checked and used in one step.
                        .setDnsResolver(new PolicyDnsResolver(policy))
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(Timeout.ofSeconds(10))
                                .setSocketTimeout(Timeout.ofMilliseconds(MAX_TIMEOUT_MILLIS))
                                .build())
                        .setMaxConnTotal(200)
                        .setMaxConnPerRoute(50)
                        .build())
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableAuthCaching()
                .setUserAgent("flowyard-worker")
                .build();
    }

    /** DNS resolution through the destination policy. */
    private record PolicyDnsResolver(HttpDestinationPolicy policy) implements DnsResolver {

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            return policy.resolve(host);
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            InetAddress[] addresses = resolve(host);
            return addresses.length == 0 ? host : addresses[0].getCanonicalHostName();
        }
    }

    @Override
    public void close() throws IOException {
        client.close();
    }

    @Override
    public JsonNode handle(TaskContext context) throws Exception {
        JsonNode input = context.input();
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("http.call needs an input object with a url");
        }
        String url = input.path("url").asText("");
        URI uri = checkedUri(URI.create(url), "input.url");
        String method = input.path("method").asText("GET").toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) {
            throw new IllegalArgumentException("http.call input.method '" + method + "' is not supported");
        }
        long timeout = input.path("timeoutMillis").asLong(DEFAULT_TIMEOUT_MILLIS);
        if (timeout < 1 || timeout > MAX_TIMEOUT_MILLIS) {
            throw new IllegalArgumentException("http.call input.timeoutMillis must be between 1 and "
                    + MAX_TIMEOUT_MILLIS);
        }

        // Header names in insertion order, keyed case-insensitively; later values replace earlier ones.
        Map<String, Map.Entry<String, String>> headers = new LinkedHashMap<>();
        byte[] body = null;
        JsonNode bodyNode = input.get("body");
        if (bodyNode != null && !bodyNode.isNull()) {
            if (bodyNode.isTextual()) {
                body = bodyNode.asText().getBytes(StandardCharsets.UTF_8);
            } else {
                putHeader(headers, "Content-Type", "application/json");
                body = mapper.writeValueAsBytes(bodyNode);
            }
        }
        if (context.idempotencyKey() != null) {
            putHeader(headers, "Idempotency-Key", context.idempotencyKey());
        }
        JsonNode authorHeaders = input.get("headers");
        if (authorHeaders != null && authorHeaders.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = authorHeaders.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> header = fields.next();
                checkHeader(header.getKey(), header.getValue().asText());
                putHeader(headers, header.getKey(), header.getValue().asText());
            }
        }

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        AtomicReference<HttpUriRequestBase> current = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean();
        CompletableFuture<Void> watchdog = CompletableFuture.runAsync(() -> {
            expired.set(true);
            HttpUriRequestBase request = current.get();
            if (request != null) {
                request.cancel();
            }
        }, CompletableFuture.delayedExecutor(timeout + watchdogSlackMillis, TimeUnit.MILLISECONDS));
        String call = method + " " + url;
        try {
            return exchange(context, uri, method, body, headers, deadline, current, expired, call, timeout);
        } catch (IOException e) {
            throw asTimeout(e, expired, deadline, call + " timed out after " + timeout + " ms");
        } finally {
            watchdog.cancel(false);
        }
    }

    /**
     * Every way the exchange can run out of time (connect timeout, socket read timeout, the overall-deadline
     * watchdog cancelling the request, reading the body) surfaces as one {@link HttpTimeoutException} with the same
     * message, whichever timer happens to fire first. Other I/O errors are returned unchanged.
     */
    private static IOException asTimeout(IOException error, AtomicBoolean expired, long deadline, String message) {
        if (error instanceof HttpTimeoutException) {
            return error;
        }
        boolean timedOut = expired.get() || System.nanoTime() - deadline >= 0;
        for (Throwable t = error; t != null && !timedOut; t = t.getCause() == t ? null : t.getCause()) {
            timedOut = t instanceof SocketTimeoutException || t instanceof ConnectTimeoutException;
        }
        if (!timedOut) {
            return error;
        }
        HttpTimeoutException timeout = new HttpTimeoutException(message);
        timeout.initCause(error);
        return timeout;
    }

    private JsonNode exchange(TaskContext context, URI start, String startMethod, byte[] startBody,
            Map<String, Map.Entry<String, String>> headers, long deadline, AtomicReference<HttpUriRequestBase> current,
            AtomicBoolean expired, String call, long timeout) throws Exception {
        URI uri = start;
        String method = startMethod;
        byte[] body = startBody;
        boolean crossOrigin = false;
        for (int hop = 0; ; hop++) {
            // Literal addresses are refused here; host names when the connection resolves them.
            policy.resolve(uri.getHost());
            HttpUriRequestBase request = new HttpUriRequestBase(method, uri);
            long remaining = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            request.setConfig(RequestConfig.custom()
                    // Every timer of the hop ends at the call's deadline, so none can report a different limit.
                    .setConnectTimeout(Timeout.ofMilliseconds(Math.min(remaining, 10_000)))
                    .setResponseTimeout(Timeout.ofMilliseconds(remaining))
                    .setConnectionRequestTimeout(Timeout.ofMilliseconds(remaining))
                    .setRedirectsEnabled(false)
                    .build());
            for (Map.Entry<String, String> header : headers.values()) {
                String name = header.getKey().toLowerCase(Locale.ROOT);
                boolean keep = !crossOrigin || CROSS_ORIGIN_HEADERS.contains(name)
                        || (name.equals("content-type") && body != null);
                if (keep && !(name.equals("content-type") && body == null)) {
                    request.setHeader(header.getKey(), header.getValue());
                }
            }
            if (body != null) {
                request.setEntity(new ByteArrayEntity(body, null));
            }
            current.set(request);
            if (expired.get()) {
                throw new HttpTimeoutException(call + " timed out after " + timeout + " ms");
            }
            context.log().info(method + " " + uri);
            try (CloseableHttpResponse response = client.execute(request)) {
                int status = response.getCode();
                Header location = response.getFirstHeader("Location");
                if (REDIRECTS.contains(status) && location != null) {
                    if (hop >= maxRedirects) {
                        throw new IOException(call + " stopped: too many redirects (more than " + maxRedirects + ")");
                    }
                    URI next = redirectTarget(uri, location.getValue());
                    context.log().info("HTTP " + status + ", redirect to " + next);
                    if (status == 303 && !method.equals("HEAD")
                            || (status == 301 || status == 302) && !method.equals("GET") && !method.equals("HEAD")) {
                        method = "GET";
                        body = null;
                    }
                    checkRedirect(uri, next, status, body != null);
                    crossOrigin |= !sameOrigin(start, next);
                    uri = next;
                    continue;
                }
                Body received = readBody(response.getEntity(), expired, deadline, call, timeout);
                context.log().info("HTTP " + status + ", " + received.bytes().length + " bytes"
                        + (received.truncated() ? " (truncated)" : ""));
                if (status >= 400) {
                    throw new IllegalStateException(call + " returned HTTP " + status);
                }
                return output(status, received);
            }
        }
    }

    private URI checkedUri(URI uri, String what) {
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("http.call " + what + " must be an http or https URL");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("http.call " + what + " has no valid host");
        }
        return uri;
    }

    private URI redirectTarget(URI from, String location) throws IOException {
        URI next;
        try {
            next = from.resolve(new URI(location.strip()));
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IOException("http.call got an invalid redirect location: " + e.getMessage());
        }
        try {
            return checkedUri(next, "redirect location");
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage() + ": " + next);
        }
    }

    /**
     * Refuses a redirect from https to http (the response and anything sent on would travel in clear text), and a
     * 307 or 308 that would carry the request body to another origin.
     */
    static void checkRedirect(URI from, URI to, int status, boolean bodyCarried) throws IOException {
        if ("https".equalsIgnoreCase(from.getScheme()) && "http".equalsIgnoreCase(to.getScheme())) {
            throw new IOException("http.call refuses a redirect from https to http: " + from + " -> " + to);
        }
        if (bodyCarried && (status == 307 || status == 308) && !sameOrigin(from, to)) {
            throw new IOException("http.call refuses a " + status + " redirect that would send the request body to "
                    + "another origin: " + from + " -> " + to);
        }
    }

    /** Same scheme, host and effective port. */
    static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && HttpDestinationPolicy.normalize(a.getHost()).equals(HttpDestinationPolicy.normalize(b.getHost()))
                && port(a) == port(b);
    }

    private static int port(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static void putHeader(Map<String, Map.Entry<String, String>> headers, String name, String value) {
        headers.put(name.toLowerCase(Locale.ROOT), Map.entry(name, value));
    }

    private static void checkHeader(String name, String value) {
        if (!TOKEN.matcher(name).matches()) {
            throw new IllegalArgumentException("http.call header name '" + name + "' is not valid");
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (RESTRICTED_HEADERS.contains(lower) || lower.startsWith("proxy-")) {
            throw new IllegalArgumentException("http.call header '" + name + "' is set by the worker and cannot be "
                    + "overridden");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) {
                throw new IllegalArgumentException("http.call header '" + name + "' contains a control character");
            }
        }
    }

    private ObjectNode output(int status, Body received) {
        ObjectNode output = mapper.createObjectNode().put("status", status);
        String text = decode(received.bytes(), !received.truncated());
        if (text == null || text.indexOf((char) 0) >= 0) {
            output.put("body", Base64.getEncoder().encodeToString(received.bytes()));
            output.put("bodyEncoding", "base64");
        } else if (received.truncated()) {
            output.put("body", text);
        } else {
            output.set("body", parseBody(text));
        }
        if (received.truncated()) {
            output.put("truncated", true);
        }
        return output;
    }

    /** Strict UTF-8; {@code null} when the bytes are not valid. A cut-off sequence at the end of a truncated body is dropped. */
    private static String decode(byte[] bytes, boolean complete) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer out = CharBuffer.allocate(bytes.length);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        CoderResult result = decoder.decode(in, out, complete);
        if (result.isError() || (complete && (decoder.flush(out).isError() || in.hasRemaining()))) {
            return null;
        }
        if (!complete && in.remaining() > 3) {
            return null;
        }
        out.flip();
        return out.toString();
    }

    private record Body(byte[] bytes, boolean truncated) {
    }

    /** Reads at most {@code maxResponseBytes}; the watchdog cancels the exchange when the deadline passes. */
    private Body readBody(HttpEntity entity, AtomicBoolean expired, long deadline, String call, long timeout)
            throws IOException {
        if (entity == null) {
            return new Body(new byte[0], false);
        }
        try (InputStream stream = entity.getContent()) {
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
            throw asTimeout(e, expired, deadline, call + " timed out after " + timeout + " ms while reading the body");
        }
    }

    private JsonNode parseBody(String text) {
        if (text.isEmpty()) {
            return mapper.nullNode();
        }
        try {
            JsonNode parsed = mapper.readTree(text);
            // JSON whose strings hold U+0000 cannot be stored as jsonb: keep the raw text, which has the escape only.
            return parsed == null || containsNul(parsed) ? mapper.getNodeFactory().textNode(text) : parsed;
        } catch (JsonProcessingException e) {
            return mapper.getNodeFactory().textNode(text);
        }
    }

    private static boolean containsNul(JsonNode node) {
        if (node.isTextual()) {
            return node.textValue().indexOf((char) 0) >= 0;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getKey().indexOf((char) 0) >= 0 || containsNul(field.getValue())) {
                return true;
            }
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                if (containsNul(element)) {
                    return true;
                }
            }
        }
        return false;
    }
}
