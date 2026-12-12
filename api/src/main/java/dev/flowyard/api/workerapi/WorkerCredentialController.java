package dev.flowyard.api.workerapi;

import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.api.workerapi.CredentialRepository.Listed;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator routes for worker credentials (ADR 0012), behind the operator token on the operator port: create (the
 * token is shown once), list (never a secret or digest) and revoke. There is no update: rotation is a new credential.
 */
@RestController
class WorkerCredentialController {

    record CreateRequest(String name, OffsetDateTime expiresAt, Integer maxLeases, String note) {
    }

    record Created(String name, String token, int maxLeases, String note, OffsetDateTime expiresAt) {
    }

    record Revoked(String name, OffsetDateTime revokedAt) {
    }

    private final CredentialRepository credentials;

    WorkerCredentialController(JdbcClient jdbc) {
        this.credentials = new CredentialRepository(jdbc);
    }

    @PostMapping(path = "/worker-credentials", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Created create(@RequestBody CreateRequest request) {
        if (request == null || request.name() == null || !WorkerTokens.NAME.matcher(request.name()).matches()) {
            throw new BadRequestException("name must match " + WorkerTokens.NAME.pattern());
        }
        int maxLeases = request.maxLeases() == null ? 256 : request.maxLeases();
        if (maxLeases < 1 || maxLeases > 100_000) {
            throw new BadRequestException("maxLeases must be between 1 and 100000");
        }
        if (request.note() != null && request.note().length() > 200) {
            throw new BadRequestException("note must be at most 200 characters");
        }
        if (request.expiresAt() != null && !request.expiresAt().isAfter(OffsetDateTime.now())) {
            throw new BadRequestException("expiresAt must be in the future");
        }
        String token = WorkerTokens.generate(request.name());
        String secret = WorkerTokens.parse(token).secret();
        if (!credentials.insert(request.name(), WorkerTokens.digest(secret), maxLeases, request.note(),
                request.expiresAt())) {
            if (credentials.find(request.name()).isPresent()) {
                throw new ConflictException("worker credential '" + request.name() + "' already exists; rotation is "
                        + "a new credential under another name");
            }
            throw new ConflictException("at most " + CredentialRepository.MAX_CREDENTIALS
                    + " worker credentials may exist (revoked ones included)");
        }
        return new Created(request.name(), token, maxLeases, request.note(), request.expiresAt());
    }

    @GetMapping("/worker-credentials")
    Map<String, List<Listed>> list() {
        return Map.of("credentials", credentials.list());
    }

    @PostMapping("/worker-credentials/{name}/revoke")
    Revoked revoke(@PathVariable String name) {
        if (!WorkerTokens.NAME.matcher(name).matches() || !credentials.revoke(name)) {
            throw new NotFoundException("worker credential '" + name + "' not found");
        }
        return new Revoked(name, credentials.find(name).orElseThrow().revokedAt());
    }
}
