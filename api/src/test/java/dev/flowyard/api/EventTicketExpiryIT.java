package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

/** A stream ticket that is not used within its lifetime no longer opens the stream. */
@TestPropertySource(properties = "flowyard.security.ticket-ttl=300ms")
class EventTicketExpiryIT extends PostgresIT {

    @LocalServerPort
    private int port;

    @Test
    void expiredTicketIsRejected() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        String ticket = SseTestClient.ticket(client, port, mapper);

        Thread.sleep(800);

        HttpResponse<java.io.InputStream> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/events?ticket=" + ticket)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        // Status and headers only: a stream opened by mistake must fail the test, not hang it.
        response.body().close();
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
    }
}
