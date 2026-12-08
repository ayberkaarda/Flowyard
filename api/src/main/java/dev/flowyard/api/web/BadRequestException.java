package dev.flowyard.api.web;

/** The request is well-formed JSON but semantically invalid; rendered as 400 problem details. */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }
}
