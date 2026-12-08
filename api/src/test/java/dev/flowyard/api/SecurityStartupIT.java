package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/** The API fails closed: it does not start without a usable operator token unless anonymous access is explicit. */
class SecurityStartupIT {

    private static ConfigurableApplicationContext start(String... extra) {
        List<String> properties = new ArrayList<>(List.of(
                "server.port=0",
                "spring.datasource.url=" + PostgresIT.POSTGRES.getJdbcUrl(),
                "spring.datasource.username=" + PostgresIT.POSTGRES.getUsername(),
                "spring.datasource.password=" + PostgresIT.POSTGRES.getPassword(),
                "flowyard.scheduler.enabled=false",
                "flowyard.events.enabled=false"));
        properties.addAll(List.of(extra));
        if (properties.stream().noneMatch(p -> p.startsWith("flowyard.security.api-token="))) {
            // The environment of the machine running the tests must not supply a token.
            properties.add("flowyard.security.api-token=");
        }
        // Command-line arguments outrank application.yml and the environment.
        return new SpringApplicationBuilder(FlowyardApiApplication.class)
                .run(properties.stream().map(p -> "--" + p).toArray(String[]::new));
    }

    @Test
    void refusesToStartWithoutAToken() {
        assertThatThrownBy(SecurityStartupIT::start)
                .hasStackTraceContaining("FLOWYARD_API_TOKEN");
    }

    @Test
    void refusesToStartWithAShortToken() {
        assertThatThrownBy(() -> start("flowyard.security.api-token=only-twenty-three-chars"))
                .hasStackTraceContaining("at least 24 characters");
    }

    @Test
    void explicitAnonymousModeOpensEveryRoute() throws Exception {
        try (ConfigurableApplicationContext context = start("flowyard.security.allow-anonymous=true")) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                            URI.create("http://localhost:" + port + "/runs")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
        }
    }
}
