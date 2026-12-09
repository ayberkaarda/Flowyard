package dev.flowyard.api.trigger;

import dev.flowyard.api.trigger.TriggerService.FireInput;
import dev.flowyard.api.trigger.TriggerService.PreviewInput;
import dev.flowyard.api.trigger.TriggerService.TriggerInput;
import dev.flowyard.api.web.NotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /triggers} (operator token) and {@code POST /hooks/{triggerId}} (signed, no token): ADR 0008. */
@RestController
@ConditionalOnProperty(prefix = "flowyard.triggers", name = "enabled", havingValue = "true", matchIfMissing = true)
class TriggerController {

    private final TriggerService triggers;
    private final WebhookService webhooks;

    TriggerController(TriggerService triggers, WebhookService webhooks) {
        this.triggers = triggers;
        this.webhooks = webhooks;
    }

    @GetMapping("/triggers")
    Map<String, Object> list(@RequestParam(required = false) String kind,
            @RequestParam(required = false) String workflow) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", triggers.list(kind, workflow));
        // Whether webhook triggers can be created and called on this deployment (enforced auth and a secret key).
        body.put("webhooksAvailable", triggers.webhooksAvailable());
        return body;
    }

    @PostMapping("/triggers")
    ResponseEntity<Map<String, Object>> create(@RequestBody TriggerInput input) {
        TriggerService.Created created = triggers.create(input);
        Map<String, Object> body = new LinkedHashMap<>(created.trigger());
        if (created.secret() != null) {
            body.put("secret", created.secret());
        }
        return ResponseEntity.created(URI.create("/triggers/" + created.trigger().get("id"))).body(body);
    }

    @PostMapping("/triggers/preview")
    Map<String, Object> preview(@RequestBody PreviewInput input) {
        return triggers.preview(input);
    }

    @GetMapping("/triggers/{id}")
    Map<String, Object> get(@PathVariable UUID id) {
        return triggers.get(id);
    }

    @PutMapping("/triggers/{id}")
    Map<String, Object> update(@PathVariable UUID id, @RequestBody TriggerInput input) {
        return triggers.update(id, input);
    }

    @DeleteMapping("/triggers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable UUID id) {
        triggers.delete(id);
    }

    @PostMapping("/triggers/{id}/pause")
    Map<String, Object> pause(@PathVariable UUID id) {
        return triggers.pause(id);
    }

    @PostMapping("/triggers/{id}/resume")
    Map<String, Object> resume(@PathVariable UUID id) {
        return triggers.resume(id);
    }

    @PostMapping("/triggers/{id}/fire")
    ResponseEntity<Map<String, Object>> fire(@PathVariable UUID id,
            @RequestBody(required = false) FireInput input) {
        return ResponseEntity.status(HttpStatus.CREATED).body(triggers.fire(id, input));
    }

    @PostMapping("/triggers/{id}/secret")
    Map<String, Object> rotate(@PathVariable UUID id) {
        return triggers.rotate(id);
    }

    @GetMapping("/triggers/{id}/firings")
    Map<String, Object> firings(@PathVariable UUID id, @RequestParam(required = false) Long beforeId,
            @RequestParam(defaultValue = "50") int limit) {
        return triggers.firings(id, beforeId, limit);
    }

    /** Only reached through {@link WebhookIngressFilter}, which bounded the body and checked the headers. */
    @PostMapping("/hooks/{triggerId}")
    ResponseEntity<Object> hook(HttpServletRequest request) {
        Object id = request.getAttribute(WebhookIngressFilter.TRIGGER_ID);
        if (!(id instanceof UUID triggerId)) {
            throw new NotFoundException("no such route");
        }
        @SuppressWarnings("unchecked")
        List<byte[]> signatures = (List<byte[]>) request.getAttribute(WebhookIngressFilter.SIGNATURES);
        return webhooks.handle(triggerId, (String) request.getAttribute(WebhookIngressFilter.TIMESTAMP),
                signatures, (byte[]) request.getAttribute(dev.flowyard.api.web.RequestSizeFilter.BOUNDED_BODY),
                request.getContentType(), request.getRemoteAddr());
    }
}
