package dev.aldric.ledger.operations;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import dev.aldric.ledger.operations.BankConsole.StatementLine;
import dev.aldric.ledger.operations.BankConsole.StatementPage;
import dev.aldric.ledger.payout.PayoutService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/**
 * Copies the statement of the bank and compares it with the payouts, line by line. A line for an open payout
 * is as good as an answer, so it finishes the payout. A difference is shown and never repaired here.
 */
@Component
class BankStatement {

	private static final Logger log = LoggerFactory.getLogger(BankStatement.class);

	enum Kind {
		/** The bank paid something that is not one of our payouts. */
		UNKNOWN_PAYMENT,
		PAID_TWICE,
		WRONG_AMOUNT,
		/** Our books say that this payout failed. */
		NOT_PAID_HERE,
		/** Our books say paid, and the bank has had enough time to write it down. */
		MISSING_AT_BANK
	}

	/** {@code key} is the id of the payout, or whatever the bank wrote. An amount is null when that side has none. */
	record Difference(Kind kind, String key, Long bankAmount, Long booksAmount) {
	}

	/**
	 * {@code readAt} is null until the statement was read once. {@code startedAgain}: the bank ended with a smaller
	 * number than before, so lines may be missing and the comparison proves nothing until an operator has cleared it.
	 * The list stops after 100 entries.
	 */
	record Report(boolean agrees, Instant readAt, boolean startedAgain, long lines, long total,
			List<Difference> differences) {
	}

	private record Reading(Instant readAt, boolean startedAgain, long lines, long total) {
	}

	private record Answered(UUID id) {
	}

	private final JdbcClient db;
	private final BankConsole bank;
	private final PayoutService payouts;
	private final Duration patience;
	private final Instant startedAt = Instant.now();
	private volatile Report latest;

	BankStatement(JdbcClient db, BankConsole bank, PayoutService payouts, MeterRegistry metrics,
			@Value("${ledger.bank-statement.patience}") Duration patience) {
		this.db = db;
		this.bank = bank;
		this.payouts = payouts;
		this.patience = patience;
		Gauge.builder("ledger.bank.statement.differences", this, s -> s.latest().differences().size())
				.description("Payments that the bank and the books see differently")
				.register(metrics);
		Gauge.builder("ledger.bank.statement.restarted", this, s -> s.latest().startedAgain() ? 1 : 0)
				.description("1 when the numbers of the bank went back and nobody has cleared that yet")
				.register(metrics);
		Gauge.builder("ledger.bank.statement.age", this, BankStatement::ageSeconds)
				.description("Time since the statement of the bank was last read to its end")
				.baseUnit("seconds")
				.register(metrics);
	}

	@Scheduled(initialDelayString = "${ledger.bank-statement.every}", fixedDelayString = "${ledger.bank-statement.every}")
	void readAndCompare() {
		try {
			readNow();
		}
		catch (RestClientException e) {
			// The age of the report grows, and an alert follows.
			log.warn("the statement of the bank could not be read: {}", e.getMessage());
		}
	}

	/** @throws RestClientException when the bank does not answer. What was read before that is kept. */
	Report readNow() {
		long before = ourLastNumber();
		long last = before;
		StatementPage page;
		do {
			page = bank.statement(last);
			for (StatementLine line : page.lines()) {
				// Two instances may read the same line at the same time.
				db.sql("""
						INSERT INTO bank_statement_lines (number, key, amount, booked_at) VALUES (:number, :key, :amount, :bookedAt)
						ON CONFLICT (number) DO NOTHING""")
						.param("number", line.number())
						.param("key", line.key())
						.param("amount", line.amount())
						.param("bookedAt", line.bookedAt().atOffset(ZoneOffset.UTC))
						.update();
				last = line.number();
			}
		}
		while (!page.lines().isEmpty());
		// Not our newest number now: another instance may have read a line that came after this page.
		boolean startedAgain = page.last() < before;
		db.sql("""
				UPDATE bank_statement_reading
				SET read_at = now(), last_number = :last,
				    restarted_at = CASE WHEN :startedAgain THEN coalesce(restarted_at, now()) ELSE restarted_at END""")
				.param("last", page.last())
				.param("startedAgain", startedAgain)
				.update();
		finishPaidPayouts();
		return compareAgain();
	}

	/** An operator has talked to the bank and compared by hand what could be missing. */
	Report clearRestart(UUID operator) {
		db.sql("UPDATE bank_statement_reading SET restarted_at = NULL").update();
		log.atWarn().addKeyValue("operator", operator).log("the restart of the bank's statement was cleared");
		return compareAgain();
	}

	/** What the last comparison found. */
	Report latest() {
		Report report = latest;
		return report == null ? compareAgain() : report;
	}

	/** One at a time, so that an older result never replaces a newer one. */
	private synchronized Report compareAgain() {
		latest = compare();
		return latest;
	}

	/**
	 * Looks at all payouts without an answer, and not only at the new lines. So a crash after the import
	 * leaves nothing behind.
	 */
	private void finishPaidPayouts() {
		db.sql("""
				SELECT p.id
				FROM payouts p JOIN bank_statement_lines l ON l.key = p.id::text AND l.amount = p.amount
				WHERE p.state IN ('RESERVED', 'SUBMITTED') OR (p.decision_id IS NOT NULL AND p.bank_answer IS NULL)
				GROUP BY p.id""").query(Answered.class).list()
				.forEach(payout -> {
					if (payouts.finish(payout.id(), true, null)) {
						log.atInfo().addKeyValue("transferId", payout.id()).log("payout found on the statement of the bank");
					}
				});
	}

	// shortcut: compares the whole history each time, close and skip older months when the table is too large for that.
	private Report compare() {
		Reading reading = db.sql("""
				SELECT read_at, restarted_at IS NOT NULL AS started_again,
				       (SELECT count(*) FROM bank_statement_lines) AS lines,
				       (SELECT coalesce(sum(amount), 0) FROM bank_statement_lines) AS total
				FROM bank_statement_reading""").query(Reading.class).single();
		List<Difference> differences = db.sql("""
				SELECT CASE WHEN p.id IS NULL THEN 'UNKNOWN_PAYMENT'
				            WHEN b.key IS NULL THEN 'MISSING_AT_BANK'
				            WHEN b.lines > 1 THEN 'PAID_TWICE'
				            WHEN b.amount <> p.amount THEN 'WRONG_AMOUNT'
				            ELSE 'NOT_PAID_HERE' END AS kind,
				       coalesce(p.id::text, b.key) AS key, b.amount AS bank_amount,
				       CASE p.state WHEN 'PAID' THEN p.amount END AS books_amount
				FROM (SELECT key, count(*) AS lines, sum(amount)::bigint AS amount FROM bank_statement_lines GROUP BY key) b
				     FULL JOIN payouts p ON p.id::text = b.key
				WHERE p.id IS NULL
				   OR b.lines > 1 OR b.amount <> p.amount OR (b.key IS NOT NULL AND p.state = 'FAILED')
				   OR (b.key IS NULL AND p.state = 'PAID'
				       AND p.updated_at < (SELECT read_at FROM bank_statement_reading) - :patience * interval '1 millisecond')
				ORDER BY kind, key
				LIMIT 100""")
				.param("patience", patience.toMillis())
				.query(Difference.class).list();
		return new Report(reading.readAt() != null && !reading.startedAgain() && differences.isEmpty(), reading.readAt(),
				reading.startedAgain(), reading.lines(), reading.total(), differences);
	}

	private long ourLastNumber() {
		return db.sql("SELECT coalesce(max(number), 0) FROM bank_statement_lines").query(Long.class).single();
	}

	private double ageSeconds() {
		Instant readAt = latest().readAt();
		return Duration.between(readAt == null ? startedAt : readAt, Instant.now()).toSeconds();
	}
}
