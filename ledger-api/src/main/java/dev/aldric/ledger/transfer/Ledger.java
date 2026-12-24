package dev.aldric.ledger.transfer;

import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.common.TransferCompleted;
import dev.aldric.ledger.outbox.Outbox;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The only code that moves money. Transfers, refunds and payouts all go through {@link #move}. */
@Component
public class Ledger {

	/** Owns the three accounts below, see V2__payouts_and_refunds.sql. */
	public static final UUID SYSTEM = UUID.fromString("ffffffff-ffff-4fff-bfff-000000000000");
	public static final UUID IN_TRANSIT = UUID.fromString("ffffffff-ffff-4fff-bfff-000000000001");
	public static final UUID PAID_OUT = UUID.fromString("ffffffff-ffff-4fff-bfff-000000000002");
	/** Below zero by the money that customers have twice, see V6__decisions_by_two_people.sql. */
	public static final UUID MISSING = UUID.fromString("ffffffff-ffff-4fff-bfff-000000000003");

	/** {@code requestedBy} must own the account that the money comes from. */
	public record Movement(Transfer.Kind kind, UUID requestedBy, String idempotencyKey, UUID from, UUID to,
			long amount, String description, UUID refundOf) {
	}

	/** {@code replayed} is true when this key was used before and nothing new happened. */
	public record Result(Transfer transfer, boolean replayed) {
	}

	private record Account(UUID id, UUID ownerId, long balance, boolean mayGoNegative) {
	}

	private record Posting(long id, long balanceAfter) {
	}

	private final JdbcClient db;
	private final Outbox outbox;

	Ledger(JdbcClient db, Outbox outbox) {
		this.db = db;
		this.outbox = outbox;
	}

	/**
	 * MANDATORY: the caller must have started a transaction. An exception rolls all of it back.
	 *
	 * @param check runs while both accounts are locked, and only for a new movement. It throws to refuse it.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Result move(Movement movement, Runnable check) {
		if (movement.from().equals(movement.to())) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "same_account", "The two accounts must be different.");
		}

		List<Account> locked = lockAccounts(movement.from(), movement.to());
		Account from = find(locked, movement.from());
		Account to = find(locked, movement.to());
		if (!from.ownerId().equals(movement.requestedBy())) {
			throw new ApiException(HttpStatus.FORBIDDEN, "not_your_account", "This account belongs to someone else.");
		}

		// This must come after the lock. An identical request waits there, so by now its result is visible.
		Optional<Transfer> earlier = findByKey(movement.requestedBy(), movement.idempotencyKey());
		if (earlier.isPresent()) {
			if (!isSameRequest(earlier.get(), movement)) {
				throw keyReused();
			}
			return new Result(earlier.get(), true);
		}
		check.run();

		if (from.balance() < movement.amount() && !from.mayGoNegative()) {
			return new Result(insertTransfer(movement, Transfer.Status.DECLINED), false);
		}

		Transfer transfer = insertTransfer(movement, Transfer.Status.COMPLETED);
		Posting debit = post(transfer.id(), from.id(), -movement.amount());
		Posting credit = post(transfer.id(), to.id(), movement.amount());
		outbox.add(new TransferCompleted(transfer.id(), transfer.amount(), transfer.description(), transfer.createdAt(),
				new TransferCompleted.Side(from.id(), from.ownerId(), debit.id(), debit.balanceAfter()),
				new TransferCompleted.Side(to.id(), to.ownerId(), credit.id(), credit.balanceAfter())));
		return new Result(transfer, false);
	}

	public Optional<Transfer> find(UUID transferId) {
		return db.sql("""
				SELECT id, from_account_id, to_account_id, amount, description, status, kind, refund_of, created_at
				FROM transfers
				WHERE id = :id""")
				.param("id", transferId)
				.query(Transfer.class)
				.optional();
	}

	/**
	 * FOR UPDATE makes every other movement that touches these accounts wait until this one commits.
	 * ORDER BY id makes all of them take their locks in the same order. Without it, A to B and
	 * B to A could each hold one account and wait forever for the other: a deadlock.
	 */
	private List<Account> lockAccounts(UUID one, UUID other) {
		return db.sql("""
				SELECT id, owner_id, balance, may_go_negative
				FROM accounts
				WHERE id IN (:one, :other)
				ORDER BY id
				FOR UPDATE""")
				.param("one", one)
				.param("other", other)
				.query(Account.class)
				.list();
	}

	private static Account find(List<Account> accounts, UUID id) {
		return accounts.stream().filter(account -> account.id().equals(id)).findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "account_not_found",
						"There is no account " + id + "."));
	}

	private Optional<Transfer> findByKey(UUID caller, String idempotencyKey) {
		return db.sql("""
				SELECT id, from_account_id, to_account_id, amount, description, status, kind, refund_of, created_at
				FROM transfers
				WHERE requested_by = :caller AND idempotency_key = :key""")
				.param("caller", caller)
				.param("key", idempotencyKey)
				.query(Transfer.class)
				.optional();
	}

	private static boolean isSameRequest(Transfer earlier, Movement movement) {
		return earlier.equals(new Transfer(earlier.id(), movement.from(), movement.to(), movement.amount(),
				movement.description(), earlier.status(), movement.kind(), movement.refundOf(), earlier.createdAt()));
	}

	private Transfer insertTransfer(Movement movement, Transfer.Status status) {
		UUID id = UUID.randomUUID();
		try {
			Instant createdAt = db.sql("""
					INSERT INTO transfers (id, requested_by, idempotency_key, from_account_id, to_account_id,
					                       amount, description, status, kind, refund_of)
					VALUES (:id, :caller, :key, :from, :to, :amount, :description, :status, :kind, :refundOf)
					RETURNING created_at""")
					.param("id", id)
					.param("caller", movement.requestedBy())
					.param("key", movement.idempotencyKey())
					.param("from", movement.from())
					.param("to", movement.to())
					.param("amount", movement.amount())
					.param("description", movement.description())
					.param("status", status.name())
					.param("kind", movement.kind().name())
					.param("refundOf", movement.refundOf(), Types.OTHER)
					.query(Instant.class)
					.single();
			return new Transfer(id, movement.from(), movement.to(), movement.amount(), movement.description(), status,
					movement.kind(), movement.refundOf(), createdAt);
		}
		catch (DuplicateKeyException e) {
			// Another request used this key at the same moment with other accounts, so no shared lock held us back.
			throw keyReused();
		}
	}

	private Posting post(UUID transferId, UUID accountId, long amount) {
		long balanceAfter = db.sql("UPDATE accounts SET balance = balance + :amount WHERE id = :id RETURNING balance")
				.param("amount", amount)
				.param("id", accountId)
				.query(Long.class)
				.single();
		long id = db.sql("""
				INSERT INTO postings (transfer_id, account_id, amount)
				VALUES (:transfer, :account, :amount)
				RETURNING id""")
				.param("transfer", transferId)
				.param("account", accountId)
				.param("amount", amount)
				.query(Long.class)
				.single();
		return new Posting(id, balanceAfter);
	}

	private static ApiException keyReused() {
		return new ApiException(HttpStatus.CONFLICT, "idempotency_key_reused",
				"This Idempotency-Key was already used for a different request.");
	}
}
