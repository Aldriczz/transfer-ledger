package dev.aldric.common;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The message on the Kafka topic. An object with a missing or impossible value cannot be created,
 * so a bad message fails while it is parsed and not halfway through processing.
 */
public record TransferCompleted(UUID transferId, long amount, String description, Instant occurredAt,
		Side from, Side to) {

	public static final String TOPIC = "ledger.transfer-completed";

	/**
	 * One account's half of the transfer. postingId grows with every change to an account,
	 * so it gives the order of the statement lines even when messages arrive out of order.
	 */
	public record Side(UUID accountId, UUID ownerId, long postingId, long balanceAfter) {
		public Side {
			Objects.requireNonNull(accountId, "accountId");
			Objects.requireNonNull(ownerId, "ownerId");
			if (postingId <= 0) {
				throw new IllegalArgumentException("postingId must be positive");
			}
		}
	}

	public TransferCompleted {
		Objects.requireNonNull(transferId, "transferId");
		Objects.requireNonNull(description, "description");
		Objects.requireNonNull(occurredAt, "occurredAt");
		Objects.requireNonNull(from, "from");
		Objects.requireNonNull(to, "to");
		if (amount <= 0) {
			throw new IllegalArgumentException("amount must be positive");
		}
	}
}
