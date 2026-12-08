package dev.flowyard.api.web;

/** The request conflicts with the current state of the resource; rendered as 409 problem details. */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
