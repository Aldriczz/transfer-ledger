package dev.aldric.ledger.payout;

import java.time.Instant;
import java.util.UUID;

public record Payout(UUID id, String bankCode, String accountNumber, long amount, State state, int attempts,
		String lastProblem, Instant createdAt, Instant updatedAt) {

	public enum State {
		/** The money is set aside. The bank has not been called yet. */
		RESERVED,
		/** The bank may know about this payout. Without a clear answer it stays here. */
		SUBMITTED,
		PAID,
		/** The bank refused, and the customer has the money back. */
		FAILED
	}
}
