package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.security.ApiTokenFilter;
import dev.flowyard.api.trigger.TriggerConfig;
import dev.flowyard.api.trigger.WebhookIngressFilter;
import dev.flowyard.api.web.RequestSizeFilter;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.OrderUtils;

/**
 * Only {@code POST /hooks/<lower-case canonical UUID>} is open without the operator token; every other spelling needs
 * the token and then gets 404 or 405 (ADR 0008, test 14, directly against the API; the proxy variant runs in
 * {@code TriggerFailoverContainerIT}). Requests are written on a raw socket so no client normalizes the path.
 */
class WebhookPathIT extends PostgresIT {

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    /** Status line and the WWW-Authenticate header of a raw HTTP/1.1 request. */
    record Answer(int status, boolean bearerChallenge) {
    }

    private Answer raw(String method, String target, boolean token) throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            OutputStream out = socket.getOutputStream();
            String request = method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Type: application/json\r\nContent-Length: 2\r\n"
                    + (token ? "Authorization: Bearer " + TestAuth.TOKEN + "\r\n" : "") + "\r\n{}";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII));
            int status = Integer.parseInt(in.readLine().split(" ")[1]);
            boolean bearer = false;
            for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {
                bearer |= line.toLowerCase().startsWith("www-authenticate: bearer");
            }
            return new Answer(status, bearer);
        }
    }

    @Test
    void onlyThePostOnTheExactLowerCasePathIsOpen() throws Exception {
        String id = UUID.randomUUID().toString();
        Answer exact = raw("POST", "/hooks/" + id, false);
        assertThat(exact.status()).isEqualTo(401);
        assertThat(exact.bearerChallenge()).as("answered by the webhook, not the token filter").isFalse();

        String[] spellings = {"/hooks/" + id.toUpperCase(), "/hooks/" + id + "/", "/hooks/" + id + ";x=1",
            "/hooks/x/../" + id, "/hooks/./" + id, "/hooks/%2F" + id, "/hooks/" + id.replace("-", "%2D"),
            "/hooks", "/hooks/", "/Hooks/" + id};
        for (String spelling : spellings) {
            Answer open = raw("POST", spelling, false);
            assertThat(open.status()).as(spelling + " without the token").isIn(400, 401);
            if (open.status() == 401) {
                assertThat(open.bearerChallenge()).as(spelling).isTrue();
            }
            assertThat(raw("POST", spelling, true).status()).as(spelling + " with the token").isIn(400, 404);
        }
        Answer get = raw("GET", "/hooks/" + id, false);
        assertThat(get.status()).isEqualTo(401);
        assertThat(get.bearerChallenge()).isTrue();
        assertThat(raw("GET", "/hooks/" + id, true).status()).isEqualTo(405);
        assertThat(raw("PUT", "/hooks/" + id, true).status()).isEqualTo(405);
    }

    @Test
    void theFilterOrderIsTokenThenIngressThenBodySize() {
        int token = Integer.MIN_VALUE;
        int ingress = Integer.MIN_VALUE;
        for (FilterRegistrationBean<?> registration : context.getBeansOfType(FilterRegistrationBean.class).values()) {
            if (registration.getFilter() instanceof ApiTokenFilter) {
                token = registration.getOrder();
            } else if (registration.getFilter() instanceof WebhookIngressFilter) {
                ingress = registration.getOrder();
            }
        }
        assertThat(token).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
        assertThat(ingress).isEqualTo(TriggerConfig.INGRESS_ORDER).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 5);
        assertThat(OrderUtils.getOrder(RequestSizeFilter.class)).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 10);
    }
}
