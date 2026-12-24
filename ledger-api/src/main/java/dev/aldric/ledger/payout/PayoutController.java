package dev.aldric.ledger.payout;

import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.ledger.transfer.TransferController;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/payouts")
class PayoutController {

	private final PayoutService payouts;
	private final MeterRegistry metrics;

	PayoutController(PayoutService payouts, MeterRegistry metrics) {
		this.payouts = payouts;
		this.metrics = metrics;
	}

	@PostMapping
	@Operation(summary = "Send money to a bank account",
			description = "Answers 202 as soon as the money is set aside. Read the payout again to see what the bank "
					+ "decided. A retry with the same Idempotency-Key returns the same payout.")
	ResponseEntity<Payout> request(@AuthenticationPrincipal Jwt token,
			@RequestHeader("Idempotency-Key") @Pattern(regexp = TransferController.KEY_FORMAT,
					message = TransferController.KEY_MESSAGE) String idempotencyKey,
			@Valid @RequestBody PayoutRequest request) {
		PayoutService.Requested result = payouts.request(UUID.fromString(token.getSubject()), idempotencyKey, request);
		metrics.counter("ledger.payouts.requested", "outcome",
				result.replayed() ? "replayed" : result.payout().isPresent() ? "accepted" : "declined").increment();

		Payout payout = result.payout().orElseThrow(() -> new ApiException(HttpStatus.UNPROCESSABLE_CONTENT,
				"insufficient_funds", "The balance is too low for this payout."));
		return ResponseEntity.accepted()
				.header("Idempotency-Replayed", String.valueOf(result.replayed()))
				.header("Location", "/payouts/" + payout.id())
				.body(payout);
	}

	@GetMapping("/{id}")
	@Operation(summary = "See how far one of your payouts is")
	Payout one(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
		return payouts.find(UUID.fromString(token.getSubject()), id);
	}
}
