package dev.aldric.ledger.transfer;

import java.util.UUID;

import dev.aldric.common.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TransferController {

	public static final String KEY_FORMAT = "[!-~]{1,100}";
	public static final String KEY_MESSAGE = "must be 1 to 100 printable characters without spaces";

	private static final Logger log = LoggerFactory.getLogger(TransferController.class);

	private final TransferService transfers;
	private final MeterRegistry metrics;

	TransferController(TransferService transfers, MeterRegistry metrics) {
		this.transfers = transfers;
		this.metrics = metrics;
	}

	@PostMapping("/transfers")
	@Operation(summary = "Move money between two accounts",
			description = "Safe to retry with the same Idempotency-Key and body: the first result comes back, "
					+ "with the header Idempotency-Replayed: true.")
	ResponseEntity<Transfer> transfer(@AuthenticationPrincipal Jwt token,
			@RequestHeader("Idempotency-Key") @Pattern(regexp = KEY_FORMAT, message = KEY_MESSAGE) String idempotencyKey,
			@Valid @RequestBody TransferRequest request) {
		return respond(transfers.transfer(UUID.fromString(token.getSubject()), idempotencyKey, request));
	}

	@PostMapping("/transfers/{id}/refunds")
	@Operation(summary = "Give back all or part of a payment",
			description = "For the owner of the account that received the payment. Safe to retry like a transfer.")
	ResponseEntity<Transfer> refund(@AuthenticationPrincipal Jwt token, @PathVariable UUID id,
			@RequestHeader("Idempotency-Key") @Pattern(regexp = KEY_FORMAT, message = KEY_MESSAGE) String idempotencyKey,
			@Valid @RequestBody RefundRequest request) {
		return respond(transfers.refund(UUID.fromString(token.getSubject()), idempotencyKey, id, request));
	}

	private ResponseEntity<Transfer> respond(Ledger.Result result) {
		Transfer transfer = result.transfer();
		String kind = transfer.kind().name().toLowerCase();
		String outcome = result.replayed() ? "replayed" : transfer.status().name().toLowerCase();
		metrics.counter("ledger.transfers", "kind", kind, "outcome", outcome).increment();
		log.atInfo().addKeyValue("transferId", transfer.id()).addKeyValue("kind", kind).addKeyValue("outcome", outcome)
				.log("transfer handled");

		if (transfer.status() == Transfer.Status.DECLINED) {
			throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "insufficient_funds",
					"The balance is too low for this transfer.");
		}
		return ResponseEntity.status(HttpStatus.CREATED)
				.header("Idempotency-Replayed", String.valueOf(result.replayed()))
				.body(transfer);
	}
}
