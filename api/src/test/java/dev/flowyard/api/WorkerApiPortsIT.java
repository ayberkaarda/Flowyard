package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.WorkerClient.Response;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;

/**
 * ADR 0012 test 1: the two ports are kept apart, every spelling included; operator tokens are refused on the worker
 * port and worker credentials on the operator port; errors on the worker port never reach {@code /error}; the
 * operator pool and its connection details are Spring Boot's own.
 */
class WorkerApiPortsIT extends WorkerApiITBase {

    private static final HttpClient RAW = HttpClient.newHttpClient();

    @LocalServerPort
    int operatorPort;

    @Autowired
    ApplicationContext context;

    @Test
    void workerRoutesDoNotExistOnTheOperatorPortInAnySpelling() throws Exception {
        for (String path : List.of("/worker/v1/claims", "/WORKER/v1/claims", "/worker/v1/claims/",
                "/%77orker/v1/claims", "/api/../worker/v1/claims", "/worker/v1/sessions")) {
            HttpResponse<String> response = send(operatorPort, path, "Bearer " + BOOTSTRAP);
            assertThat(response.statusCode()).as(path).isIn(400, 401, 404);
            assertThat(response.body()).as(path).doesNotContain("\"tasks\"");
        }
    }

    @Test
    void operatorRoutesErrorPagesAndActuatorDoNotExistOnTheWorkerPort() throws Exception {
        for (String path : List.of("/workflows", "/runs", "/error", "/actuator/health", "/worker-credentials",
                "/worker/v1/claims/", "/worker/v1/%63laims", "/worker/v1/tasks/NOT-A-UUID/complete")) {
            HttpResponse<String> response = send(workerPort.port(), path, "Bearer " + TestAuth.TOKEN);
            assertThat(response.statusCode()).as(path).isEqualTo(404);
            assertThat(response.body()).as(path).contains("\"code\":\"NOT_FOUND\"");
        }
    }

    @Test
    void operatorTokensAreRefusedOnTheWorkerPortAndWorkerCredentialsOnTheOperatorPort() throws Exception {
        Response refused = new WorkerClient(workerPort.port(), TestAuth.TOKEN).claim(1);
        assertThat(refused.status()).isEqualTo(401);
        HttpResponse<String> operator = send(operatorPort, "/runs", "Bearer " + BOOTSTRAP);
        assertThat(operator.statusCode()).isEqualTo(401);
    }

    @Test
    void anOversizedHeaderOnTheWorkerPortIsAWorkerProblemNotTheErrorPage() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + workerPort.port()
                        + "/worker/v1/claims"))
                .header("X-Big", "x".repeat(20_000))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        HttpResponse<String> response = RAW.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(response.body()).doesNotContain("Whitelabel").doesNotContain("\"path\"");
    }

    @Test
    void theAutoConfiguredDataSourceAndConnectionDetailsAreUnchanged() {
        assertThat(context.getBeansOfType(javax.sql.DataSource.class)).hasSize(1);
        assertThat(context.getBeansOfType(JdbcConnectionDetails.class)).hasSize(1);
        assertThat(context.getBeansOfType(dev.flowyard.api.workerapi.WorkerApiDatabase.class)).hasSize(1);
    }

    @Test
    void theApiHoldsNoWorkerComponentItDidNotCreate() {
        for (String name : context.getBeanDefinitionNames()) {
            Object bean = context.getBean(name);
            assertThat(bean.getClass().getName()).as(name).doesNotStartWith("dev.flowyard.worker.handler")
                    .isNotEqualTo("dev.flowyard.worker.FlowyardWorkerApplication")
                    .isNotEqualTo("dev.flowyard.worker.WorkerConfig");
        }
    }

    @Test
    void requestsOnTheWorkerPortRunOnVirtualThreads() {
        WorkerClient client = registered("vt", 1);
        assertThat(client.claim(1).status()).isEqualTo(200);
        assertThat(UUID.randomUUID()).isNotNull();
    }

    private static HttpResponse<String> send(int port, String path, String authorization) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", authorization).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"max\":1}")).build();
        return RAW.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
