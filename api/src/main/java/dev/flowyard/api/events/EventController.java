package dev.flowyard.api.events;

import dev.flowyard.api.events.EventHub.TooManySubscribersException;
import dev.flowyard.api.events.Subscription.ClosedException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /events}: server-sent events of all runs, or of one run with {@code ?runId=}.
 *
 * <p>The request thread is a virtual thread (Tomcat runs with {@code spring.threads.virtual.enabled}), so the stream
 * is written with plain blocking I/O: the thread waits on its subscription queue and parks cheaply, and a client
 * that stops reading blocks only its own thread while the hub keeps going (it drops the subscriber once its queue
 * is full). A disconnected client is noticed on the next write, at the latest with the next keepalive.
 */
@RestController
class EventController {

    static final MediaType EVENT_STREAM = new MediaType("text", "event-stream", StandardCharsets.UTF_8);

    private final EventHub hub;
    private final EventsProperties properties;

    EventController(EventHub hub, EventsProperties properties) {
        this.hub = hub;
        this.properties = properties;
    }

    @GetMapping("/events")
    void events(@RequestParam(required = false) UUID runId, HttpServletResponse response) throws IOException {
        Subscription subscription;
        try {
            subscription = hub.subscribe(runId);
        } catch (TooManySubscribersException e) {
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, "5");
            return;
        }
        try (subscription) {
            response.setStatus(HttpStatus.OK.value());
            response.setContentType(EVENT_STREAM.toString());
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
            // Tells nginx (and similar proxies) not to buffer the stream.
            response.setHeader("X-Accel-Buffering", "no");
            OutputStream out = response.getOutputStream();
            write(out, "retry: 3000\n: connected\n\n");
            stream(subscription, out);
        } catch (IOException | ClosedException e) {
            // Client went away, was too slow, or the server is shutting down: the stream just ends.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void stream(Subscription subscription, OutputStream out) throws IOException, InterruptedException {
        long keepaliveNanos = properties.keepalive().toNanos();
        long nextKeepalive = System.nanoTime() + keepaliveNanos;
        while (true) {
            long wait = nextKeepalive - System.nanoTime();
            StreamEvent event = wait > 0 ? subscription.next(wait) : null;
            if (event == null) {
                write(out, ": keepalive\n\n");
                nextKeepalive = System.nanoTime() + keepaliveNanos;
                continue;
            }
            // Send everything already queued in one flush.
            StringBuilder batch = new StringBuilder(event.format());
            StreamEvent more;
            while (batch.length() < 65_536 && (more = subscription.nextNow()) != null) {
                batch.append(more.format());
            }
            write(out, batch.toString());
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
