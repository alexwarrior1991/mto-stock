package com.alejandro.mtostock.infrastructure.web.exception;

import com.alejandro.mtostock.application.dto.error.ApiErrorResponse;
import com.alejandro.mtostock.application.dto.error.ValidationError;
import com.alejandro.mtostock.application.exception.AssemblyException;
import com.alejandro.mtostock.application.exception.BusinessException;
import com.alejandro.mtostock.application.exception.DuplicateCodeException;
import com.alejandro.mtostock.application.exception.IdempotencyKeyConflictException;
import com.alejandro.mtostock.application.exception.InsufficientStockException;
import com.alejandro.mtostock.application.exception.NotFoundException;
import com.alejandro.mtostock.application.exception.ReservationException;
import com.alejandro.mtostock.application.exception.StockMovementException;
import com.alejandro.mtostock.application.exception.ValidationException;
import com.alejandro.mtostock.application.exception.WarehouseException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.hibernate.query.PathException;
import org.hibernate.query.sqm.PathElementException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.data.core.PropertyReferenceException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.ObjectError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.UnsupportedMediaTypeStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Converts every application exception into the standard API error response contract.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    private static final String UNIQUE_VIOLATION_SQL_STATE = "23505";

    /**
     * Returns 404 because the requested business aggregate does not exist.
     */
    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNotFound(NotFoundException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.NOT_FOUND, request);
    }

    /**
     * Returns 409 because the requested unique business code conflicts with existing state.
     */
    @ExceptionHandler(DuplicateCodeException.class)
    public ResponseEntity<ApiErrorResponse> handleDuplicateCode(DuplicateCodeException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.CONFLICT, request);
    }

    /**
     * Returns 409 because the command conflicts with the movement-derived available stock.
     */
    @ExceptionHandler(InsufficientStockException.class)
    public ResponseEntity<ApiErrorResponse> handleInsufficientStock(InsufficientStockException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.CONFLICT, request);
    }

    /**
     * Returns 409 because the {@code Idempotency-Key} was already used with a different request body:
     * the key names the first request, so this one conflicts with what it created.
     */
    @ExceptionHandler(IdempotencyKeyConflictException.class)
    public ResponseEntity<ApiErrorResponse> handleIdempotencyKeyConflict(IdempotencyKeyConflictException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.CONFLICT, request);
    }

    /**
     * Returns 422 because a reservation lifecycle command is syntactically valid but violates domain rules.
     */
    @ExceptionHandler(ReservationException.class)
    public ResponseEntity<ApiErrorResponse> handleReservation(ReservationException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.UNPROCESSABLE_CONTENT, request);
    }

    /**
     * Returns 422 because a BOM or assembly command is syntactically valid but violates domain rules.
     */
    @ExceptionHandler(AssemblyException.class)
    public ResponseEntity<ApiErrorResponse> handleAssembly(AssemblyException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.UNPROCESSABLE_CONTENT, request);
    }

    /**
     * Returns 422 because a warehouse operation is valid JSON but invalid for current inventory rules.
     */
    @ExceptionHandler(WarehouseException.class)
    public ResponseEntity<ApiErrorResponse> handleWarehouse(WarehouseException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.UNPROCESSABLE_CONTENT, request);
    }

    /**
     * Returns 422 because a stock movement command violates append-only inventory movement rules.
     */
    @ExceptionHandler(StockMovementException.class)
    public ResponseEntity<ApiErrorResponse> handleStockMovement(StockMovementException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.UNPROCESSABLE_CONTENT, request);
    }

    /**
     * Returns 400 because the business command contains invalid values beyond request DTO validation.
     */
    @ExceptionHandler(ValidationException.class)
    public ResponseEntity<ApiErrorResponse> handleValidation(ValidationException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.BAD_REQUEST, request);
    }

    /**
     * Returns 422 for future business exceptions that do not yet have a more specific mapping.
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiErrorResponse> handleBusiness(BusinessException exception, HttpServletRequest request) {
        return businessResponse(exception, HttpStatus.UNPROCESSABLE_CONTENT, request);
    }

    /**
     * Returns 400 and includes every field and object error produced by Bean Validation.
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodArgumentNotValid(MethodArgumentNotValidException exception, HttpServletRequest request) {
        List<ValidationError> validationErrors = exception.getBindingResult().getFieldErrors().stream()
                .map(error -> new ValidationError(error.getField(), message(error)))
                .toList();
        List<ValidationError> globalErrors = exception.getBindingResult().getGlobalErrors().stream()
                .map(error -> new ValidationError(error.getObjectName(), message(error)))
                .toList();
        List<ValidationError> errors = new java.util.ArrayList<>(validationErrors.size() + globalErrors.size());
        errors.addAll(validationErrors);
        errors.addAll(globalErrors);
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Request validation failed.",
                "REQ-VALIDATION",
                errors,
                request
        );
    }

    /**
     * Returns 400 and includes every method-level validation violation.
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleConstraintViolation(ConstraintViolationException exception, HttpServletRequest request) {
        List<ValidationError> errors = exception.getConstraintViolations().stream()
                .sorted(Comparator.comparing(violation -> violation.getPropertyPath().toString()))
                .map(GlobalExceptionHandler::toValidationError)
                .toList();
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Request validation failed.",
                "REQ-VALIDATION",
                errors,
                request
        );
    }

    /**
     * Returns 400 because the HTTP request body cannot be parsed as valid JSON for the expected DTO.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleHttpMessageNotReadable(HttpServletRequest request) {
        LOGGER.warn("Malformed request body for {} {}", request.getMethod(), request.getRequestURI());
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Request body is missing or malformed.",
                "REQ-400",
                List.of(),
                request
        );
    }

    /**
     * Returns 415 because the submitted media type cannot be consumed by the API.
     */
    @ExceptionHandler({HttpMediaTypeNotSupportedException.class, UnsupportedMediaTypeStatusException.class})
    public ResponseEntity<ApiErrorResponse> handleUnsupportedMediaType(Exception exception, HttpServletRequest request) {
        LOGGER.warn("Unsupported media type for {} {}: {}", request.getMethod(), request.getRequestURI(), exception.getMessage());
        return clientErrorResponse(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "Unsupported media type.",
                "REQ-415",
                List.of(),
                request
        );
    }

    /**
     * Returns 400 because a path variable or request parameter cannot be converted to the required type.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodArgumentTypeMismatch(MethodArgumentTypeMismatchException exception, HttpServletRequest request) {
        Class<?> requiredType = exception.getRequiredType();
        String typeName = requiredType == null ? "required type" : requiredType.getSimpleName();
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Invalid request parameter.",
                "REQ-400",
                List.of(new ValidationError(exception.getName(), "must be a valid " + typeName)),
                request
        );
    }

    /**
     * Returns 400 and names every controller parameter (query, path, header) that failed its own
     * constraint annotations.
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiErrorResponse> handleHandlerMethodValidation(HandlerMethodValidationException exception, HttpServletRequest request) {
        List<ValidationError> errors = exception.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> new ValidationError(
                                result.getMethodParameter().getParameterName(),
                                error.getDefaultMessage() == null ? "Validation error" : error.getDefaultMessage())))
                .toList();
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Request validation failed.",
                "REQ-VALIDATION",
                errors,
                request
        );
    }

    /**
     * Returns 400 because a required query parameter is missing. It used to fall into the catch-all
     * and answer 500.
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingRequestParameter(MissingServletRequestParameterException exception, HttpServletRequest request) {
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Missing request parameter.",
                "REQ-400",
                List.of(new ValidationError(exception.getParameterName(), "is required")),
                request
        );
    }

    /**
     * Returns 400 because a required request header is missing.
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingRequestHeader(MissingRequestHeaderException exception, HttpServletRequest request) {
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Missing request header.",
                "REQ-400",
                List.of(new ValidationError(exception.getHeaderName(), "is required")),
                request
        );
    }

    /**
     * Returns 400 because {@code sort} names a property the entity does not have. Spring Data throws
     * it while building the query and nobody translates it, so it used to answer 500.
     */
    @ExceptionHandler(PropertyReferenceException.class)
    public ResponseEntity<ApiErrorResponse> handleUnknownSortProperty(PropertyReferenceException exception, HttpServletRequest request) {
        LOGGER.warn("Unknown property in {} {}: {}", request.getMethod(), request.getRequestURI(), exception.getMessage());
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Invalid sort property.",
                "REQ-400",
                List.of(new ValidationError("sort", "unknown property '" + exception.getPropertyName() + "'")),
                request
        );
    }

    /**
     * Returns 409 when a write hits a <b>unique</b> key: two creates of the same catalogue code at
     * once both pass the service's own check and the second one reaches the constraint. The code is
     * the duplicate-code one of the resource ({@code MAT-409}...), decided by the name of the violated
     * constraint and never by the message, or {@code APP-409} for any other unique key. Any other
     * integrity violation (a NOT NULL, a CHECK, a foreign key) is a fault of this service and stays
     * a 500: the request was validated before, so the database refusing it means a rule is missing.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleDataIntegrityViolation(DataIntegrityViolationException exception, HttpServletRequest request) {
        org.hibernate.exception.ConstraintViolationException violation = uniqueViolation(exception);
        if (violation == null) {
            return handleException(exception, request);
        }
        String aggregate = BusinessErrorCodeResolver.aggregateOfCodeConstraint(violation.getConstraintName());
        String errorCode = BusinessErrorCodeResolver.duplicateCode(aggregate);
        LOGGER.warn("Unique constraint {} violated for {} {}: {}", violation.getConstraintName(), request.getMethod(), request.getRequestURI(), errorCode);
        return clientErrorResponse(
                HttpStatus.CONFLICT,
                aggregate == null ? "The change conflicts with the stored data." : aggregate + " code is already in use",
                errorCode,
                List.of(),
                request
        );
    }

    /**
     * Returns 503 {@code APP-503} with {@code Retry-After} when the pool gave no connection within
     * {@code spring.datasource.hikari.connection-timeout} (below the gateway's read timeout) or the
     * database does not answer. It is transient, and the caller sees it instead of the gateway's 504
     * with the request still waiting behind it. Only these two exceptions: any other data access
     * failure is a fault of this service and stays a 500.
     */
    @ExceptionHandler({CannotCreateTransactionException.class, DataAccessResourceFailureException.class})
    public ResponseEntity<ApiErrorResponse> handleDatabaseUnavailable(Exception exception, HttpServletRequest request) {
        LOGGER.warn("Database unavailable for {} {}: {}", request.getMethod(), request.getRequestURI(), exception.toString());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "1")
                .body(errorResponse(HttpStatus.SERVICE_UNAVAILABLE, "The database did not answer in time; try again in a moment.",
                        "APP-503", List.of(), request));
    }

    /**
     * Returns 400 when the query could not resolve a path: a {@code sort} on something the Java class
     * has but the table does not (a derived getter such as {@code active} of a reservation) passes
     * Spring Data's check and is refused by Hibernate while building the criteria. Any other misuse
     * of the data access API is a fault of this service and stays a 500.
     */
    @ExceptionHandler(InvalidDataAccessApiUsageException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidDataAccessApiUsage(InvalidDataAccessApiUsageException exception, HttpServletRequest request) {
        if (!isUnresolvedQueryPath(exception)) {
            return handleException(exception, request);
        }
        LOGGER.warn("Property that cannot be sorted by in {} {}: {}", request.getMethod(), request.getRequestURI(), exception.getMessage());
        return clientErrorResponse(
                HttpStatus.BAD_REQUEST,
                "Invalid sort property.",
                "REQ-400",
                List.of(new ValidationError("sort", "names a property the list cannot be sorted by")),
                request
        );
    }

    /**
     * Returns 405 with the {@code Allow} header: the resource exists, but not for that method. It
     * used to fall into the catch-all and answer 500.
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodNotSupported(HttpRequestMethodNotSupportedException exception, HttpServletRequest request) {
        LOGGER.warn("Unsupported method {} {}", request.getMethod(), request.getRequestURI());
        ApiErrorResponse body = errorResponse(HttpStatus.METHOD_NOT_ALLOWED, "HTTP method not supported for this resource.", "REQ-405",
                List.of(), request);
        Set<HttpMethod> allowed = exception.getSupportedHttpMethods();
        return allowed == null || allowed.isEmpty()
                ? ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(body)
                : ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).allow(allowed.toArray(HttpMethod[]::new)).body(body);
    }

    /**
     * Returns 406 because the {@code Accept} header admits nothing the API produces. The error goes
     * out as JSON all the same, with its content type fixed: negotiating it against that same header
     * would fail again and leave the answer without a body.
     */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiErrorResponse> handleNotAcceptable(HttpServletRequest request) {
        LOGGER.warn("Not acceptable {} {}: Accept {}", request.getMethod(), request.getRequestURI(), request.getHeader("Accept"));
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(errorResponse(HttpStatus.NOT_ACCEPTABLE, "The API only produces application/json.", "REQ-406", List.of(), request));
    }

    /**
     * Returns 401 for every authentication failure, including the ones the security filter chain
     * delegates here through {@code RestAuthenticationEntryPoint} before any controller is reached.
     * Handling the whole {@link AuthenticationException} hierarchy matters: a request with no token
     * at all would otherwise fall into the catch-all handler and be reported as a 500.
     */
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthentication(AuthenticationException exception, HttpServletRequest request) {
        LOGGER.warn("Unauthenticated request to {} {}: {}", request.getMethod(), request.getRequestURI(), exception.getMessage());
        return clientErrorResponse(
                HttpStatus.UNAUTHORIZED,
                "Authentication is required to access this resource.",
                "AUTH-401",
                List.of(),
                request
        );
    }

    /**
     * Returns 403 because the caller is authenticated but lacks the role the endpoint requires.
     * Both the path rules of the filter chain and {@code @PreAuthorize} land here, so the client
     * sees the same payload whichever of the two rejected the request.
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiErrorResponse> handleAccessDenied(AccessDeniedException exception, HttpServletRequest request) {
        LOGGER.warn("Access denied for {} {}: {}", request.getMethod(), request.getRequestURI(), exception.getMessage());
        return clientErrorResponse(
                HttpStatus.FORBIDDEN,
                "The authenticated user is not allowed to perform this operation.",
                "AUTH-403",
                List.of(),
                request
        );
    }

    /**
     * Returns 404 because Spring MVC could not resolve a static or endpoint resource for the URL.
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ApiErrorResponse> handleNoResourceFound(HttpServletRequest request) {
        LOGGER.warn("No resource found for {} {}", request.getMethod(), request.getRequestURI());
        return clientErrorResponse(
                HttpStatus.NOT_FOUND,
                "Resource was not found.",
                "HTTP-404",
                List.of(),
                request
        );
    }

    /**
     * Returns 500 for unexpected failures while hiding implementation details from clients.
     *
     * <p>The one exception is a Spring MVC exception that says itself that the request is at fault
     * (an {@link ErrorResponse} with a 4xx status) and has no handler of its own above: it keeps its
     * status, with the generic code {@code REQ-<status>} and without its message, instead of being
     * reported as a fault of this service.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleException(Exception exception, HttpServletRequest request) {
        if (exception instanceof ErrorResponse errorResponse) {
            HttpStatus status = HttpStatus.resolve(errorResponse.getStatusCode().value());
            if (status != null && status.is4xxClientError()) {
                LOGGER.warn("Request error {} for {} {}: {}", status.value(), request.getMethod(), request.getRequestURI(), exception.getMessage());
                return ResponseEntity.status(status)
                        .headers(errorResponse.getHeaders())
                        .body(errorResponse(status, "The request cannot be processed.", "REQ-" + status.value(), List.of(), request));
            }
        }
        LOGGER.error("Unexpected exception while processing {} {}", request.getMethod(), request.getRequestURI(), exception);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected error occurred. Please contact support.",
                "APP-500",
                List.of(),
                request
        ));
    }

    /**
     * The Hibernate violation behind the exception when it is of a unique key: its kind when
     * Hibernate knows it, and PostgreSQL's SQLSTATE 23505 ({@code unique_violation}) otherwise.
     */
    private static org.hibernate.exception.ConstraintViolationException uniqueViolation(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException violation) {
                boolean unique = violation.getKind() == org.hibernate.exception.ConstraintViolationException.ConstraintKind.UNIQUE
                        || UNIQUE_VIOLATION_SQL_STATE.equals(violation.getSQLState());
                return unique ? violation : null;
            }
        }
        return null;
    }

    private static boolean isUnresolvedQueryPath(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof PathElementException || cause instanceof PathException) {
                return true;
            }
        }
        return false;
    }

    private ResponseEntity<ApiErrorResponse> businessResponse(BusinessException exception, HttpStatus status, HttpServletRequest request) {
        String errorCode = BusinessErrorCodeResolver.resolve(exception);
        LOGGER.warn("Business exception {} for {} {}: {}", errorCode, request.getMethod(), request.getRequestURI(), exception.getMessage());
        return ResponseEntity.status(status).body(errorResponse(status, exception.getMessage(), errorCode, List.of(), request));
    }

    private ResponseEntity<ApiErrorResponse> clientErrorResponse(HttpStatus status,
                                                                String message,
                                                                String errorCode,
                                                                List<ValidationError> validationErrors,
                                                                HttpServletRequest request) {
        return ResponseEntity.status(status).body(errorResponse(status, message, errorCode, validationErrors, request));
    }

    private ApiErrorResponse errorResponse(HttpStatus status,
                                           String message,
                                           String errorCode,
                                           List<ValidationError> validationErrors,
                                           HttpServletRequest request) {
        return new ApiErrorResponse(
                Instant.now(),
                status.value(),
                status.name(),
                message,
                request.getRequestURI(),
                request.getMethod(),
                errorCode,
                request.getHeader(CORRELATION_ID_HEADER),
                validationErrors
        );
    }

    private static ValidationError toValidationError(ConstraintViolation<?> violation) {
        return new ValidationError(violation.getPropertyPath().toString(), violation.getMessage());
    }

    private static String message(ObjectError error) {
        return error.getDefaultMessage() == null ? "Validation error" : error.getDefaultMessage();
    }
}