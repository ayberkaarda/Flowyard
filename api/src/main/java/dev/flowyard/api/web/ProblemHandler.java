package dev.flowyard.api.web;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import java.net.URI;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import dev.flowyard.api.security.EventTickets;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Renders every API error as RFC 7807 problem details ({@code application/problem+json}). */
@RestControllerAdvice
public class ProblemHandler extends ResponseEntityExceptionHandler {

    public static final URI INVALID_WORKFLOW = URI.create("urn:flowyard:problem:invalid-workflow");
    public static final URI NOT_FOUND = URI.create("urn:flowyard:problem:not-found");
    public static final URI BAD_REQUEST = URI.create("urn:flowyard:problem:bad-request");
    public static final URI CONFLICT = URI.create("urn:flowyard:problem:conflict");
    public static final URI INTERNAL = URI.create("urn:flowyard:problem:internal");
    public static final URI UNAUTHORIZED = URI.create("urn:flowyard:problem:unauthorized");
    public static final URI METHOD_NOT_ALLOWED = URI.create("urn:flowyard:problem:method-not-allowed");
    public static final URI NOT_ACCEPTABLE = URI.create("urn:flowyard:problem:not-acceptable");
    public static final URI UNSUPPORTED_MEDIA_TYPE = URI.create("urn:flowyard:problem:unsupported-media-type");
    public static final URI TOO_MANY_REQUESTS = URI.create("urn:flowyard:problem:too-many-requests");
    public static final URI UNAVAILABLE = URI.create("urn:flowyard:problem:unavailable");

    private static final URI ABOUT_BLANK = URI.create("about:blank");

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

    @ExceptionHandler(MalformedBodyException.class)
    ProblemDetail malformedBody(MalformedBodyException ex) {
        return problem(HttpStatus.BAD_REQUEST, BAD_REQUEST, "Malformed request body", ex.getMessage());
    }

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail notFound(NotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, NOT_FOUND, "Not found", ex.getMessage());
    }

    @ExceptionHandler(BadRequestException.class)
    ProblemDetail badRequest(BadRequestException ex) {
        return problem(HttpStatus.BAD_REQUEST, BAD_REQUEST, "Bad request", ex.getMessage());
    }

    @ExceptionHandler(HandlerUnavailableException.class)
    ProblemDetail handlerUnavailable(HandlerUnavailableException ex) {
        ProblemDetail problem = problem(HttpStatus.CONFLICT, CONFLICT, "Handler unavailable", ex.getMessage());
        problem.setProperty("code", HandlerUnavailableException.CODE);
        return problem;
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

    @ExceptionHandler(EventTickets.TooManyTicketsException.class)
    ProblemDetail tooManyTickets(EventTickets.TooManyTicketsException ex) {
        return problem(HttpStatus.TOO_MANY_REQUESTS, TOO_MANY_REQUESTS, "Too many requests", ex.getMessage());
    }

    @ExceptionHandler(EventTickets.StoreUnavailableException.class)
    ProblemDetail ticketStoreUnavailable(EventTickets.StoreUnavailableException ex) {
        log.warn("Event ticket store unavailable: {}", ex.getCause() == null ? "" : ex.getCause().getMessage());
        return problem(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE, "Service unavailable", ex.getMessage());
    }

    @ExceptionHandler(ServiceUnavailableException.class)
    ProblemDetail unavailable(ServiceUnavailableException ex) {
        log.warn("{}: {}", ex.getMessage(), ex.getCause() == null ? "" : ex.getCause().getMessage());
        return problem(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE, "Service unavailable", ex.getMessage());
    }

    @ExceptionHandler(HttpProblemException.class)
    ResponseEntity<ProblemDetail> httpProblem(HttpProblemException ex) {
        ProblemDetail problem = problem(ex.status(), typeFor(ex.status()), ex.title(), ex.getMessage());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(ex.status());
        ex.headers().forEach(response::header);
        return response.body(problem);
    }

    /** Anything unexpected: logged in full, answered without internals. */
    @ExceptionHandler(Exception.class)
    ProblemDetail unexpected(Exception ex) {
        log.error("Unhandled error", ex);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, INTERNAL, "Internal error",
                "the request could not be processed");
    }

    /**
     * Every error the framework handles (type mismatch, unknown route, wrong verb or media type, missing parameter,
     * ...) passes here: its problem gets one of our types instead of {@code about:blank}, and conversion errors name
     * the parameter without echoing Java types or the rejected value.
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem
                && (problem.getType() == null || ABOUT_BLANK.equals(problem.getType()))) {
            problem.setType(typeFor(response.getStatusCode()));
            if (ex instanceof TypeMismatchException mismatch) {
                String name = mismatch instanceof MethodArgumentTypeMismatchException argument
                        ? argument.getName() : mismatch.getPropertyName();
                problem.setDetail(name == null ? "a parameter has an invalid value"
                        : "parameter '" + name + "' has an invalid value");
            }
        }
        return response;
    }

    public static URI typeFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> BAD_REQUEST;
            case 401 -> UNAUTHORIZED;
            case 404 -> NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 406 -> NOT_ACCEPTABLE;
            case 409 -> CONFLICT;
            case 413 -> RequestSizeFilter.PAYLOAD_TOO_LARGE;
            case 415 -> UNSUPPORTED_MEDIA_TYPE;
            case 429 -> TOO_MANY_REQUESTS;
            case 503 -> UNAVAILABLE;
            default -> status.is5xxServerError() ? INTERNAL : URI.create("urn:flowyard:problem:http-" + status.value());
        };
    }

    /** YAML media types that {@code POST /workflows} answers with a pointer to the compiler (ADR 0011). */
    private static final List<MediaType> YAML = List.of(MediaType.parseMediaType("application/yaml"),
            MediaType.parseMediaType("application/x-yaml"), MediaType.parseMediaType("text/yaml"));

    static final String YAML_DETAIL = "POST /workflows takes application/json. Compile YAML with the flowyard CLI "
            + "(flowyard compile or flowyard register), or paste it into the dashboard's Register page.";

    @Override
    protected ResponseEntity<Object> handleHttpMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        MediaType type = ex.getContentType();
        if (type != null && YAML.stream().anyMatch(y -> y.equalsTypeAndSubtype(type))
                && request instanceof ServletWebRequest servlet
                && "/workflows".equals(servlet.getRequest().getRequestURI())) {
            ex.getBody().setDetail(YAML_DETAIL);
        }
        return super.handleHttpMediaTypeNotSupported(ex, headers, status, request);
    }

    /** Points at the offending JSON field without exposing parser or Java type details. */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problem(HttpStatus.BAD_REQUEST, BAD_REQUEST, "Malformed request body",
                describe(ex.getCause()));
        return handleExceptionInternal(ex, problem, headers, status, request);
    }

    public static String describe(Throwable cause) {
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
