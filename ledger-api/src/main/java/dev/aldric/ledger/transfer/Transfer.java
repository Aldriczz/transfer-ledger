package dev.aldric.ledger.transfer;

import java.time.Instant;
import java.util.UUID;

/** One movement of money. {@code refundOf} is the payment that a refund gives back, and null for everything else. */
public record Transfer(UUID id, UUID fromAccountId, UUID toAccountId, long amount, String description,
		Status status, Kind kind, UUID refundOf, Instant createdAt) {

	public enum Status {
		COMPLETED,
		/** The balance was too low. No money moved, and a retry with the same key gets the same answer. */
		DECLINED
	}

	public enum Kind {
		TRANSFER,
		REFUND,
		/** Reserves money for a payout, settles it, or gives it back. */
		PAYOUT
	}
}
