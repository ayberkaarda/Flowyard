package dev.flowyard.api.web;

/**
 * A run would contain tasks whose handler is not in the server's effective handler set (ADR 0012, N8): a definition
 * stored before {@code flowyard.handlers.known} was narrowed. Rendered as 409 with {@code code}
 * {@code HANDLER_UNAVAILABLE}.
 */
public class HandlerUnavailableException extends ConflictException {

    public static final String CODE = "HANDLER_UNAVAILABLE";

    public HandlerUnavailableException(String message) {
        super(message);
    }
}
