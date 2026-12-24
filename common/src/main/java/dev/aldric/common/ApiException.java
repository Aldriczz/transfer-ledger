package dev.aldric.common;

import org.springframework.http.HttpStatus;

/** Thrown when a request is refused for a reason the caller can act on. {@code code} is stable, the message is not. */
public class ApiException extends RuntimeException {

	private final HttpStatus status;
	private final String code;

	public ApiException(HttpStatus status, String code, String message) {
		super(message);
		this.status = status;
		this.code = code;
	}

	public HttpStatus status() {
		return status;
	}

	public String code() {
		return code;
	}
}
