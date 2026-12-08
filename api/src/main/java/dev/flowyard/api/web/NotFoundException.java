package dev.flowyard.api.web;

/** A requested resource does not exist; rendered as 404 problem details. */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
