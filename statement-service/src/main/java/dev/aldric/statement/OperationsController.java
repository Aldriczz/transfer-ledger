package dev.aldric.statement;

import java.util.List;
import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.common.PlainText;
import dev.aldric.statement.DeadLetters.DeadLetter;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Only for operators, see SecurityConfig. */
@RestController
@RequestMapping("/operations")
class OperationsController {

	record DropRequest(@NotBlank @Size(max = 200)
			@Pattern(regexp = PlainText.FORMAT, message = PlainText.MESSAGE) String reason) {
	}

	record Resent(int resent) {
	}

	private final DeadLetters deadLetters;
	private final Rebuild rebuild;

	OperationsController(DeadLetters deadLetters, Rebuild rebuild) {
		this.deadLetters = deadLetters;
		this.rebuild = rebuild;
	}

	@GetMapping("/dead-letters")
	@Operation(summary = "Events that could not be read, oldest first, at most 100")
	List<DeadLetter> deadLetters() {
		return deadLetters.open();
	}

	@PostMapping("/dead-letters/{id}/resend")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Send one event again, after the cause was repaired")
	void resend(@AuthenticationPrincipal Jwt operator, @PathVariable long id) {
		if (!deadLetters.resend(id, UUID.fromString(operator.getSubject()))) {
			throw notOpen(id);
		}
	}

	@PostMapping("/dead-letters/resend")
	@Operation(summary = "Send all of them again, at most 100")
	Resent resendAll(@AuthenticationPrincipal Jwt operator) {
		int resent = 0;
		for (DeadLetter letter : deadLetters.open()) {
			// Somebody else may have dealt with one of them since the list was read.
			if (deadLetters.resend(letter.id(), UUID.fromString(operator.getSubject()))) {
				resent++;
			}
		}
		return new Resent(resent);
	}

	@PostMapping("/dead-letters/{id}/drop")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Close an event that can never work", description = "It is not deleted. The reason and your name are kept with it.")
	void drop(@AuthenticationPrincipal Jwt operator, @PathVariable long id, @Valid @RequestBody DropRequest request) {
		if (!deadLetters.drop(id, UUID.fromString(operator.getSubject()), request.reason())) {
			throw notOpen(id);
		}
	}

	private static ApiException notOpen(long id) {
		return new ApiException(HttpStatus.NOT_FOUND, "no_open_dead_letter",
				"There is no dead letter " + id + ", or somebody has already dealt with it.");
	}

	@PostMapping("/statements/rebuild")
	@Operation(summary = "Make all statements equal to the history of the ledger",
			description = "Adds missing lines, corrects wrong ones and removes unknown ones. Safe to repeat, also while customers use the service.")
	Rebuild.Result rebuild(@AuthenticationPrincipal Jwt operator) {
		return rebuild.run(operator.getTokenValue());
	}
}
