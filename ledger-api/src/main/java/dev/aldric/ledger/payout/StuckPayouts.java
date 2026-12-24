package dev.aldric.ledger.payout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Payouts that a person should know about, because they take too long or because the bank refuses the request. */
@Component
public class StuckPayouts {

	public record Stuck(UUID id, String bankCode, String accountNumber, long amount, int attempts, String lastProblem,
			boolean needsPerson, Instant createdAt, Instant nextAttemptAt) {
	}

	private static final String CONDITION = """
			FROM payouts
			WHERE state IN ('RESERVED', 'SUBMITTED')
			  AND (needs_person OR created_at < now() - :after * interval '1 millisecond')""";

	private final JdbcClient db;
	private final long afterMillis;

	StuckPayouts(JdbcClient db, @Value("${ledger.payouts.stuck-after}") Duration after) {
		this.db = db;
		this.afterMillis = after.toMillis();
	}

	public long count() {
		return db.sql("SELECT count(*) " + CONDITION).param("after", afterMillis).query(Long.class).single();
	}

	public long countNeedPerson() {
		return db.sql("SELECT count(*) FROM payouts WHERE state IN ('RESERVED', 'SUBMITTED') AND needs_person")
				.query(Long.class).single();
	}

	public List<Stuck> oldest(int limit) {
		return db.sql("SELECT id, bank_code, account_number, amount, attempts, last_problem, needs_person, "
				+ "created_at, next_attempt_at " + CONDITION + " ORDER BY needs_person DESC, created_at LIMIT :limit")
				.param("after", afterMillis)
				.param("limit", limit)
				.query(Stuck.class)
				.list();
	}

	/** Makes the next attempt happen now. It does not touch a payout that a worker is busy with. */
	public boolean checkNow(UUID id) {
		return db.sql("UPDATE payouts SET next_attempt_at = now() WHERE id = :id AND state IN ('RESERVED', 'SUBMITTED')")
				.param("id", id).update() == 1;
	}
}
