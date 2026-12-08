package dev.flowyard.api.web;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import java.net.URI;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Renders every API error as RFC 7807 problem details ({@code application/problem+json}). */
@RestControllerAdvice
public class ProblemHandler extends ResponseEntityExceptionHandler {

    public static final URI INVALID_WORKFLOW = URI.create("urn:flowyard:problem:invalid-workflow");
    public static final URI NOT_FOUND = URI.create("urn:flowyard:problem:not-found");
    public static final URI BAD_REQUEST = URI.create("urn:flowyard:problem:bad-request");
    public static final URI CONFLICT = URI.create("urn:flowyard:problem:conflict");
    public static final URI INTERNAL = URI.create("urn:flowyard:problem:internal");

    private static final Logger log = LoggerFactory.getLogger(ProblemHandler.class);

    @ExceptionHandler(InvalidWorkflowException.class)
    ProblemDetail invalidWorkflow(InvalidWorkflowException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.violations().stream()
                .map(v -> v.path().isEmpty() ? v.message() : v.path() + ": " + v.message())
                .collect(Collectors.joining("; ")));
        problem.setType(INVALID_WORKFLOW);
        problem.setTitle("Invalid workflow definition");
        problem.setProperty("violations", ex.violations());
        return problem;
    }

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail notFound(NotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, NOT_FOUND, "Not found", ex.getMessage());
    }

    @ExceptionHandler(BadRequestException.class)
    ProblemDetail badRequest(BadRequestException ex) {
        return problem(HttpStatus.BAD_REQUEST, BAD_REQUEST, "Bad request", ex.getMessage());
    }

    @ExceptionHandler(ConflictException.class)
    ProblemDetail stateConflict(ConflictException ex) {
        return problem(HttpStatus.CONFLICT, CONFLICT, "Conflict", ex.getMessage());
    }

    /** A concurrent write won a unique constraint even after retries; the client may simply retry. */
    @ExceptionHandler(DuplicateKeyException.class)
    ProblemDetail conflict(DuplicateKeyException ex) {
        log.warn("Unique constraint conflict", ex);
        return problem(HttpStatus.CONFLICT, CONFLICT, "Conflict",
                "a concurrent request changed the same resource; retry the request");
    }

    /** Anything unexpected: logged in full, answered without internals. */
    @ExceptionHandler(Exception.class)
    ProblemDetail unexpected(Exception ex) {
        log.error("Unhandled error", ex);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, INTERNAL, "Internal error",
                "the request could not be processed");
    }

    /** Points at the offending JSON field without exposing parser or Java type details. */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problem(HttpStatus.BAD_REQUEST, BAD_REQUEST, "Malformed request body",
                describe(ex.getCause()));
        return handleExceptionInternal(ex, problem, headers, status, request);
    }

    static String describe(Throwable cause) {
        if (cause instanceof JsonParseException parse && parse.getLocation() != null) {
            return "body is not valid JSON (line " + parse.getLocation().getLineNr()
                    + ", column " + parse.getLocation().getColumnNr() + ")";
        }
        if (!(cause instanceof JsonMappingException mapping)) {
            return cause instanceof JsonProcessingException
                    ? "body is not valid JSON"
                    : "request body is missing or is not valid JSON";
        }
        String path = mapping.getPath().stream()
                .map(ref -> ref.getFieldName() != null ? "." + ref.getFieldName() : "[" + ref.getIndex() + "]")
                .collect(Collectors.joining())
                .replaceFirst("^\\.", "");
        String reason;
        if (mapping instanceof UnrecognizedPropertyException) {
            reason = "unknown field";
        } else if (mapping instanceof InvalidFormatException) {
            reason = "invalid value for this field";
        } else if (mapping instanceof MismatchedInputException) {
            reason = "value has the wrong JSON type";
        } else {
            reason = "invalid value";
        }
        return path.isEmpty() ? reason : path + ": " + reason;
    }

    private static ProblemDetail problem(HttpStatus status, URI type, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(type);
        problem.setTitle(title);
        return problem;
    }
}
