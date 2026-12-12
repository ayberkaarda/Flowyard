package dev.flowyard.api.web;

/** A request body that could not be read; rendered as a {@code 400} "Malformed request body" problem. */
public class MalformedBodyException extends RuntimeException {

    public MalformedBodyException(String detail, Throwable cause) {
        super(detail, cause);
    }
}
