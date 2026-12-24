package dev.aldric.common;

import java.time.Duration;

import org.springframework.http.HttpStatus;

/** ApiErrors tells the client in the header Retry-After how long to wait. */
public class TooManyRequestsException extends ApiException {

	private final Duration wait;

	public TooManyRequestsException(String code, String message, Duration wait) {
		super(HttpStatus.TOO_MANY_REQUESTS, code, message);
		this.wait = wait;
	}

	/** Rounded up, because a client that comes back too early is refused again. */
	public long waitSeconds() {
		return Math.max(1, wait.plusMillis(999).toSeconds());
	}
}
