package dev.aldric.common;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.Errors;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Turns every error into the same JSON: an RFC 9457 problem document with an extra "code" field. */
@RestControllerAdvice
public class ApiErrors extends ResponseEntityExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);
	/** PostgreSQL gave up waiting for a lock, see lock_timeout in application.yml. */
	private static final String LOCK_NOT_AVAILABLE = "55P03";

	@ExceptionHandler(ApiException.class)
	ResponseEntity<ProblemDetail> refused(ApiException e) {
		return problem(e.status(), e.code(), e.getMessage());
	}

	@ExceptionHandler(TooManyRequestsException.class)
	ResponseEntity<ProblemDetail> tooMany(TooManyRequestsException e) {
		ResponseEntity<ProblemDetail> answer = problem(e.status(), e.code(), e.getMessage());
		return ResponseEntity.status(answer.getStatusCode()).header("Retry-After", String.valueOf(e.waitSeconds()))
				.body(answer.getBody());
	}

	/** The token may be good. A 401 would make the client log in again, which does not help. */
	@ExceptionHandler(AuthenticationServiceException.class)
	ResponseEntity<ProblemDetail> cannotCheck(AuthenticationServiceException e) {
		log.warn("a token could not be checked: {}", e.getMessage());
		return problem(HttpStatus.SERVICE_UNAVAILABLE, "cannot_check_token",
				"The keys to check your token are not available. Send the same request again in a moment.");
	}

	@ExceptionHandler(AuthenticationException.class)
	ResponseEntity<ProblemDetail> unauthenticated(AuthenticationException e) {
		return problem(HttpStatus.UNAUTHORIZED, "unauthenticated", "A valid bearer token is required.");
	}

	@ExceptionHandler(AccessDeniedException.class)
	ResponseEntity<ProblemDetail> forbidden(AccessDeniedException e) {
		return problem(HttpStatus.FORBIDDEN, "forbidden", "This token does not allow this action.");
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<ProblemDetail> unexpected(Exception e) {
		if (isBusy(NestedExceptionUtils.getMostSpecificCause(e))) {
			log.warn("busy: {}", e.getMessage());
			return problem(HttpStatus.SERVICE_UNAVAILABLE, "busy",
					"Too busy right now. Nothing was changed, so send the same request again in a moment.");
		}
		log.error("unexpected error", e);
		return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Something went wrong on our side.");
	}

	/** The account is locked by another request for too long, or no database connection became free in time. */
	private static boolean isBusy(Throwable cause) {
		return cause instanceof SQLTransientConnectionException
				|| cause instanceof SQLException sql && LOCK_NOT_AVAILABLE.equals(sql.getSQLState());
	}

	/** Lists the invalid fields of a request body by name. */
	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		e.getBody().setProperty("fields", invalidFields(e));
		return super.handleMethodArgumentNotValid(e, headers, status, request);
	}

	/** The same, for methods that also have rules on a header or a query parameter. */
	@Override
	protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException e,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		Map<String, String> fields = new TreeMap<>();
		for (ParameterValidationResult result : e.getParameterValidationResults()) {
			if (result instanceof ParameterErrors body) {
				fields.putAll(invalidFields(body));
			}
			else {
				fields.put(result.getMethodParameter().getParameterName(),
						result.getResolvableErrors().getFirst().getDefaultMessage());
			}
		}
		e.getBody().setProperty("fields", fields);
		return super.handleHandlerMethodValidationException(e, headers, status, request);
	}

	private static Map<String, String> invalidFields(Errors errors) {
		Map<String, String> fields = new TreeMap<>();
		errors.getFieldErrors().forEach(f -> fields.put(f.getField(), f.getDefaultMessage()));
		return fields;
	}

	/** Spring calls this for every error it raises itself: bad JSON, missing header, unknown path and so on. */
	@Override
	protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers, HttpStatusCode status,
			WebRequest request) {
		if (body instanceof ProblemDetail problem) {
			problem.setProperty("code", status.is5xxServerError() ? "internal_error"
					: status.value() == 400 ? "invalid_request"
					: HttpStatus.valueOf(status.value()).name().toLowerCase());
		}
		return super.createResponseEntity(body, headers, status, request);
	}

	private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
		problem.setProperty("code", code);
		return ResponseEntity.status(status).body(problem);
	}
}
