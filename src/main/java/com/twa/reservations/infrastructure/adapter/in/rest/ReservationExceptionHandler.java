package com.twa.reservations.infrastructure.adapter.in.rest;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.DuplicateReservationException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.exception.UnknownAirportException;
import com.twa.reservations.application.exception.UnknownUserException;
import com.twa.reservations.domain.access.ReservationAccessDeniedException;
import com.twa.reservations.domain.exception.DomainException;
import com.twa.reservations.domain.exception.InvalidPassengerException;
import com.twa.reservations.domain.exception.InvalidReservationException;
import com.twa.reservations.domain.exception.InvalidUserException;
import com.twa.reservations.domain.exception.ItineraryAlreadyDepartedException;
import com.twa.reservations.domain.exception.ReservationAlreadyCancelledException;
import com.twa.reservations.domain.exception.ReservationNotModifiableException;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ApiErrorCode;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.FieldErrorResponse;
import com.twa.reservations.infrastructure.adapter.out.airport.CachingAirportCatalog;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.RequestLogFilter;
import com.twa.reservations.infrastructure.logging.Throwables;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Translates exceptions into HTTP responses with a uniform body.
 *
 * <p>It is the counterpart of the persistence adapter: there, Hibernate errors
 * are translated into application exceptions, and here the application and
 * domain ones are translated into status codes. Thanks to that, the use cases
 * do not know a single HTTP code.
 *
 * <h2>A single error format</h2>
 * All error responses (the business ones and the ones Spring itself
 * generates, such as an unsupported method or malformed JSON) go out as
 * {@link ProblemDetail} (RFC 7807, {@code application/problem+json}). That is
 * why the class extends {@link ResponseEntityExceptionHandler}: without it,
 * framework errors would go out in the default format and the client would
 * have to know how to parse two different things.
 *
 * <p>A stable {@code code} is added to every response. It is what lets the
 * client decide without reading the {@code detail}, which is text for humans.
 *
 * <h2>What does not leak</h2>
 * A stack trace or the message of an unexpected exception never goes out: what
 * is exposed is the business message, which talks about the request data. An
 * unforeseen error is logged in full on the server side and on the client side
 * it is a generic 500.
 *
 * <h2>Mapping</h2>
 * <table>
 *   <caption>Exception to status code</caption>
 *   <tr><th>Exception</th><th>Status</th></tr>
 *   <tr><td>{@code DomainException} (includes itinerary already departed)</td><td>400</td></tr>
 *   <tr><td>{@code UnknownAirportException}, {@code UnknownUserException}</td><td>400</td></tr>
 *   <tr><td>DTO validation</td><td>400</td></tr>
 *   <tr><td>{@code ReservationNotFoundException}</td><td>404</td></tr>
 *   <tr><td>{@code ConcurrentUpdateException}</td><td>409</td></tr>
 *   <tr><td>{@code ReservationAlreadyCancelledException}</td><td>409</td></tr>
 *   <tr><td>{@code ReservationNotModifiableException}</td><td>409</td></tr>
 *   <tr><td>{@code DuplicateReservationException}</td><td>409</td></tr>
 * </table>
 */
@RestControllerAdvice
public class ReservationExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ReservationExceptionHandler.class);

    /** Window suggested to the client when the airport master does not respond. */
    private static final int CATALOG_RETRY_AFTER_SECONDS = 5;

    /**
     * One second. Pool saturation is absorbed or becomes visible within that
     * order of time; telling the client to come back in five would keep it
     * waiting for something that either is already resolved or will not
     * resolve on its own.
     */
    private static final int DATABASE_RETRY_AFTER_SECONDS = 1;

    // ------------------------------------------------------------------
    // 404
    // ------------------------------------------------------------------

    @ExceptionHandler(ReservationNotFoundException.class)
    public ProblemDetail handleReservationNotFound(ReservationNotFoundException e, WebRequest request) {
        return problem(HttpStatus.NOT_FOUND, ApiErrorCode.RESERVATION_NOT_FOUND, e.getMessage(), request);
    }

    // ------------------------------------------------------------------
    // 409: the request is valid, but it conflicts with the current state of the resource
    // ------------------------------------------------------------------

    /**
     * Version conflict of the optimistic locking.
     *
     * <p>It leaves a log line, contrary to what §2.2 of the design said. The
     * argument was "its volume is a metric, not a log line", and it pointed to
     * {@code http.server.requests} with {@code status}, which does not tell
     * this 409 apart from the reused idempotency key one: they are two problems
     * with two different owners. Now the metric that separates them exists
     * ({@code reservations.operations{outcome=conflict}}), and the line is
     * still written but at {@code INFO} and with both versions as fields: a
     * frontend that sends an old {@code If-Match} repeatedly is diagnosed by
     * seeing that the expected version is always the same, and that does not
     * show in any counter.
     */
    @ExceptionHandler(ConcurrentUpdateException.class)
    public ProblemDetail handleConcurrentUpdate(ConcurrentUpdateException e, WebRequest request) {
        log.atInfo()
                .addKeyValue(LogFields.EVENT, LogFields.VERSION_CONFLICT)
                .addKeyValue(LogFields.RESERVATION_ID, e.reservationId().value())
                .addKeyValue(LogFields.EXPECTED_VERSION, e.expectedVersion())
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.CONFLICT.value())
                .addKeyValue(LogFields.OUTCOME, "conflict")
                .log("Version conflict while writing the reservation");
        return problem(
                HttpStatus.CONFLICT,
                ApiErrorCode.CONCURRENT_UPDATE,
                "%s Read the reservation again and retry with the updated ETag.".formatted(e.getMessage()),
                request);
    }

    @ExceptionHandler(ReservationAlreadyCancelledException.class)
    public ProblemDetail handleAlreadyCancelled(ReservationAlreadyCancelledException e, WebRequest request) {
        return problem(HttpStatus.CONFLICT, ApiErrorCode.RESERVATION_ALREADY_CANCELLED, e.getMessage(), request);
    }

    @ExceptionHandler(ReservationNotModifiableException.class)
    public ProblemDetail handleNotModifiable(ReservationNotModifiableException e, WebRequest request) {
        return problem(HttpStatus.CONFLICT, ApiErrorCode.RESERVATION_NOT_MODIFIABLE, e.getMessage(), request);
    }

    /**
     * The race on the idempotency key could not be resolved.
     *
     * <p>The controller already retried once: if the exception gets this far,
     * the retry did not find the winning reservation either and there is no
     * point in insisting on the server side.
     */
    @ExceptionHandler(DuplicateReservationException.class)
    public ProblemDetail handleDuplicateReservation(DuplicateReservationException e, WebRequest request) {
        // The key is kept in clear text and as its own field. §3.3 proposed
        // hashing it because "it is a value chosen by the client"; the premise
        // is false: `ReservationController` binds it as a `UUID` (a value that
        // is not one dies in a 400 before getting here) and `IdempotencyKey`
        // validates it again. Hashing it removed the only thing it is useful
        // for in an incident (searching the log for the key the integrator
        // reports in the ticket) without removing any risk (finding 32).
        //
        // What does change is that it no longer travels inside
        // `e.getMessage()`, which was the third place it came out and the one
        // the design did not list.
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.RESERVATION_DUPLICATE)
                .addKeyValue(
                        LogFields.IDEMPOTENCY_KEY, e.idempotencyKey().value().toString())
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.CONFLICT.value())
                .addKeyValue(LogFields.OUTCOME, "unresolved")
                .log("The race on the idempotency key could not be resolved");
        return problem(HttpStatus.CONFLICT, ApiErrorCode.IDEMPOTENCY_KEY_REUSED, e.getMessage(), request);
    }

    // ------------------------------------------------------------------
    // 403: the request is valid and the requester is who they claim to be, but
    // it is not theirs. This is the rare case: a resource of someone else
    // responds 404, so that the status code is not an oracle. Here the 403 is
    // correct because the rejection reveals nothing (the client knows its own
    // email), and a silently empty list would hide a client bug.
    // ------------------------------------------------------------------

    @ExceptionHandler(ReservationAccessDeniedException.class)
    public ProblemDetail handleAccessDenied(ReservationAccessDeniedException e, WebRequest request) {
        // No `e.getMessage()`. It was audit finding 1, reproduced: the domain
        // message named the requester by their email and this line wrote it in
        // full, at INFO, that is, at a level enabled in production. The
        // three-line comment that was here protected the response BODY from
        // the same data and let it through to the log, which is another system
        // with another retention and another perimeter.
        //
        // Who it was is given by the `actorRef` in the MDC, and the full data
        // is in the `audit_log` row that accompanies this rejection, which is
        // where §3.3 decides it should live.
        //
        // And at WARN, not INFO: it is a security signal.
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.AUTH_DENIED)
                .addKeyValue(LogFields.REASON, "other_user_resource")
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.FORBIDDEN.value())
                .log("Request rejected by scope");
        return problem(
                HttpStatus.FORBIDDEN,
                ApiErrorCode.FORBIDDEN,
                "The requester cannot query reservations of another user.",
                request);
    }

    // ------------------------------------------------------------------
    // 400: the request is wrong
    // ------------------------------------------------------------------

    @ExceptionHandler(UnknownAirportException.class)
    public ProblemDetail handleUnknownAirport(UnknownAirportException e, WebRequest request) {
        return problem(HttpStatus.BAD_REQUEST, ApiErrorCode.UNKNOWN_AIRPORT, e.getMessage(), request);
    }

    /**
     * The user in the body does not exist.
     *
     * <p>It is 400 and not 404: the 404 talks about the resource identified by
     * the URI, and here the URI ({@code /v1/reservations}) exists. What is
     * wrong is a field in the body, just like a nonexistent airport.
     */
    @ExceptionHandler(UnknownUserException.class)
    public ProblemDetail handleUnknownUser(UnknownUserException e, WebRequest request) {
        return problem(HttpStatus.BAD_REQUEST, ApiErrorCode.USER_NOT_FOUND, e.getMessage(), request);
    }

    /**
     * Domain business rules.
     *
     * <p>The two domain exceptions that talk about the state of an existing
     * reservation ({@code ReservationAlreadyCancelled} and
     * {@code ReservationNotModifiable}) have their own handler and go out as
     * 409. The rest describe invalid data in the request and are 400.
     */
    @ExceptionHandler(DomainException.class)
    public ProblemDetail handleDomain(DomainException e, WebRequest request) {
        return problem(HttpStatus.BAD_REQUEST, codeOf(e), e.getMessage(), request);
    }

    @ExceptionHandler(EntityVersion.InvalidIfMatchException.class)
    public ProblemDetail handleInvalidIfMatch(EntityVersion.InvalidIfMatchException e, WebRequest request) {
        return problem(HttpStatus.BAD_REQUEST, ApiErrorCode.VALIDATION_ERROR, e.getMessage(), request);
    }

    /**
     * Validation of the input DTOs: JSON bodies and query parameters.
     *
     * <p>The framework handler is overridden instead of adding a new one
     * because {@link ResponseEntityExceptionHandler} already maps this
     * exception; declaring it twice would be ambiguous and the application
     * would not start.
     *
     * <p>{@code errors} is added to the standard body with one element per
     * rejected field: without it, the client knows something was wrong but
     * not which field to flag.
     */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail body = problem(
                HttpStatus.BAD_REQUEST,
                ApiErrorCode.VALIDATION_ERROR,
                "The request has %d invalid field(s).".formatted(e.getErrorCount()),
                request);
        body.setProperty("errors", toFieldErrors(e));

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).headers(headers).body(body);
    }

    /**
     * Completes the body of the errors the framework resolves: unsupported
     * method, invalid {@code Content-Type}, malformed JSON, missing required
     * header, nonexistent route.
     *
     * <p>Without this they would go out as {@code ProblemDetail} but without
     * {@code code} or {@code instance}, and the client would have to treat
     * them differently from business errors.
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception e, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(e, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem) {
            enrich(problem, defaultCodeFor(statusCode), request);
        }
        return response;
    }

    /**
     * Safety net: anything unforeseen.
     *
     * <p>It is logged in full (with stack trace) on the server side, and a 500
     * without detail goes out. Exposing the message of an unexpected exception
     * is the most common way to leak class names, file paths or SQL
     * fragments.
     */
    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception e, WebRequest request) {
        // Neither an interpolated `e.getMessage()` nor the raw throwable as
        // the log cause. It was finding 3: an integrity violation that is not
        // recognized gets this far and the PostgreSQL message carries the SQL
        // and the `Detail: Key (email)=(...)`, with the columns `email`,
        // `first_name`, `last_name` and `birth_date` in clear text in the
        // model.
        //
        // What is written is the class (which carries no value) and the
        // redacted reason. The stack trace is kept because without it no
        // diagnosis of our own defect is possible, and that is why the
        // messages that could carry the data were fixed at the SOURCE:
        // truncating the stack does not remove the message, which is its
        // first line.
        log.atError()
                .addKeyValue(LogFields.EVENT, LogFields.UNHANDLED_ERROR)
                .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.classOf(e))
                .addKeyValue("exception.root", Throwables.rootClassOf(e))
                .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.INTERNAL_SERVER_ERROR.value())
                .setCause(e)
                .log("Unhandled error processing the request");
        return problem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                ApiErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred while processing the request.",
                request);
    }

    // ------------------------------------------------------------------
    // 5xx: the problem is ours or a dependency's
    // ------------------------------------------------------------------

    /**
     * The airport master is not available (5xx, 429 or network error).
     *
     * <p>It is the counterpart of {@code UNKNOWN_AIRPORT}: there we know the
     * airport does not exist, here we could not find out. It goes out as 503
     * and not as 400 because the request is valid and trying again makes
     * sense; the {@code Retry-After} tells the client when, so that it does
     * not hammer us while the provider recovers.
     *
     * <p>It is logged at WARN and without stack trace: it is an expected
     * failure of an external dependency, not a code defect.
     */
    @ExceptionHandler(AirportCatalogUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleCatalogUnavailable(
            AirportCatalogUnavailableException e, WebRequest request) {
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.DEGRADED_EXHAUSTED)
                .addKeyValue(LogFields.DEPENDENCY, CachingAirportCatalog.DEPENDENCY)
                .addKeyValue(LogFields.OUTCOME, "unavailable")
                .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.SERVICE_UNAVAILABLE.value())
                .log("Airport master unavailable: the request fails outright");
        ProblemDetail problem = problem(
                HttpStatus.SERVICE_UNAVAILABLE,
                ApiErrorCode.AIRPORT_CATALOG_UNAVAILABLE,
                "The itinerary airports could not be validated against the master. Retry in a few seconds.",
                request);

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(CATALOG_RETRY_AFTER_SECONDS))
                .body(problem);
    }

    /**
     * The integration with the master is broken: credential, permissions or
     * contract.
     *
     * <p>It is our defect, so it goes at ERROR with the detail on the server
     * side and a generic 500 goes out: the client cannot do anything different
     * and the internal message is of no use to it (it would leak how the
     * system is integrated).
     */
    @ExceptionHandler(AirportCatalogIntegrationException.class)
    public ProblemDetail handleCatalogIntegration(AirportCatalogIntegrationException e, WebRequest request) {
        log.atError()
                .addKeyValue(LogFields.EVENT, LogFields.DEGRADED_EXHAUSTED)
                .addKeyValue(LogFields.DEPENDENCY, CachingAirportCatalog.DEPENDENCY)
                .addKeyValue(LogFields.OUTCOME, "integration")
                .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.INTERNAL_SERVER_ERROR.value())
                .log("Integration with the airport master is broken");
        return problem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                ApiErrorCode.AIRPORT_CATALOG_ERROR,
                "An unexpected error occurred while processing the request.",
                request);
    }

    /**
     * The database did not provide a connection in time, or the query
     * exceeded its cap.
     *
     * <p>Before, it fell into the generic {@code 500}, and that is wrong three
     * times over: there is nothing wrong with the request, the problem is
     * transient and trying again in a second makes complete sense. A
     * {@code 500} tells the client "do not insist" exactly when insisting is
     * the right thing, and it also mixes database saturation with code defects
     * in the same metric series.
     *
     * <p>It goes at WARN and without stack trace: it is saturation, not a bug.
     * The stack of a {@code SQLTransientConnectionException} says nothing the
     * message does not already say.
     */
    @ExceptionHandler({
        TransientDataAccessException.class,
        CannotCreateTransactionException.class,
        QueryTimeoutException.class
    })
    public ResponseEntity<ProblemDetail> handleDatabaseUnavailable(Exception e, WebRequest request) {
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.DEGRADED_EXHAUSTED)
                .addKeyValue(LogFields.DEPENDENCY, "database")
                .addKeyValue(LogFields.OUTCOME, "unavailable")
                .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.SERVICE_UNAVAILABLE.value())
                .log("The database did not respond in time");
        ProblemDetail problem = problem(
                HttpStatus.SERVICE_UNAVAILABLE,
                ApiErrorCode.DATABASE_UNAVAILABLE,
                "The service is saturated and could not process the request. Retry in a few seconds.",
                request);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(DATABASE_RETRY_AFTER_SECONDS))
                .body(problem);
    }

    // ------------------------------------------------------------------
    // Building the body
    // ------------------------------------------------------------------

    private static ProblemDetail problem(HttpStatus status, ApiErrorCode code, String detail, WebRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        enrich(problem, code, request);
        return problem;
    }

    private static void enrich(ProblemDetail problem, ApiErrorCode code, WebRequest request) {
        problem.setType(code.type());
        problem.setTitle(code.title());
        problem.setProperty("code", code.name());

        // The access log and the business metric run in a filter, outside
        // the scope of this advice. This attribute is the only channel through
        // which the error code reaches them, and it is what makes a 409 for an
        // old If-Match and one for a reused key stop being the same series.
        if (request instanceof ServletWebRequest servletRequest) {
            servletRequest.getRequest().setAttribute(RequestLogFilter.ERROR_CODE_ATTRIBUTE, code.name());
        }

        String path = pathOf(request);
        if (path != null) {
            problem.setInstance(URI.create(path));
        }
    }

    private static List<FieldErrorResponse> toFieldErrors(MethodArgumentNotValidException e) {
        return e.getBindingResult().getAllErrors().stream()
                .map(ReservationExceptionHandler::toFieldError)
                .toList();
    }

    private static FieldErrorResponse toFieldError(ObjectError error) {
        String field = error instanceof FieldError fieldError ? fieldError.getField() : error.getObjectName();
        return new FieldErrorResponse(field, constraintCodeOf(error), error.getDefaultMessage());
    }

    /**
     * Name of the violated constraint, normalized.
     *
     * <p>Bean Validation gives it as {@code NotBlank} or {@code Pattern}; the
     * contract publishes it in uppercase with underscores, like the rest of
     * the codes.
     */
    private static String constraintCodeOf(ObjectError error) {
        String code = error.getCode();
        if (code == null) {
            return ApiErrorCode.VALIDATION_ERROR.name();
        }
        return code.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
    }

    private static ApiErrorCode codeOf(DomainException e) {
        if (e instanceof ItineraryAlreadyDepartedException) {
            return ApiErrorCode.ITINERARY_ALREADY_DEPARTED;
        }
        if (e instanceof InvalidPassengerException) {
            return ApiErrorCode.INVALID_PASSENGER;
        }
        if (e instanceof InvalidReservationException || e instanceof InvalidUserException) {
            return ApiErrorCode.INVALID_RESERVATION;
        }
        // Itinerary, segment, amount and airport code all describe a
        // malformed itinerary from the client's point of view.
        return ApiErrorCode.INVALID_ITINERARY;
    }

    /**
     * Code for the errors the framework resolves, where there is no
     * business exception to deduce it from.
     */
    private static ApiErrorCode defaultCodeFor(HttpStatusCode status) {
        if (status.is5xxServerError()) {
            return ApiErrorCode.INTERNAL_ERROR;
        }
        return switch (status.value()) {
            // A route that does not exist, not a reservation that does not exist.
            case 404 -> ApiErrorCode.RESOURCE_NOT_FOUND;
            case 400 -> ApiErrorCode.VALIDATION_ERROR;
            default -> ApiErrorCode.UNSUPPORTED_REQUEST;
        };
    }

    /**
     * Path of the request, for the {@code instance} of the error body.
     *
     * <p>Returns {@code null} outside a servlet request: it is better not to
     * report the field than to make up a URI with the format of
     * {@code getDescription}, which is not one.
     */
    private static String pathOf(WebRequest request) {
        return request instanceof ServletWebRequest servletRequest
                ? servletRequest.getRequest().getRequestURI()
                : null;
    }
}
