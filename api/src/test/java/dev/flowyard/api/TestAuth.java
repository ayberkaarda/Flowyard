package dev.flowyard.api;

import java.util.List;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpRequestInterceptor;

/** The operator token the integration tests run with, and a way to send it on every TestRestTemplate request. */
final class TestAuth {

    static final String TOKEN = "test-operator-token-0123456789abcdef";

    /** Spring property that configures the API with {@link #TOKEN}. */
    static final String TOKEN_PROPERTY = "flowyard.security.api-token=" + TOKEN;

    /** Webhook secret key of the shared test context (base64 of 32 bytes), so webhooks are available (ADR 0008). */
    static final String WEBHOOK_KEY = "dGVzdC13ZWJob29rLWtleS0wMTIzNDU2Nzg5YWJjZGU=";
    static final String WEBHOOK_KEY_PROPERTY = "flowyard.triggers.secret-key=" + WEBHOOK_KEY;

    private TestAuth() {
    }

    /** Adds {@code Authorization: Bearer <token>} to every request of {@code http} that has none yet. */
    static void authorize(TestRestTemplate http) {
        ClientHttpRequestInterceptor bearer = (request, body, execution) -> {
            if (!request.getHeaders().containsKey(HttpHeaders.AUTHORIZATION)) {
                request.getHeaders().setBearerAuth(TOKEN);
            }
            return execution.execute(request, body);
        };
        http.getRestTemplate().setInterceptors(List.of(bearer));
    }
}
