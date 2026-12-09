package dev.flowyard.api.web;

/** A dependency (the database) could not answer in time; rendered as 503 problem details. */
public class ServiceUnavailableException extends RuntimeException {

    public ServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
