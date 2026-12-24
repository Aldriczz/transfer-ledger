package dev.aldric.ledger.reconciliation;

import java.util.List;
import java.util.UUID;

import dev.aldric.ledger.transfer.Ledger;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Compares the books with each other: postings, balances, transfers, payouts and refunds. Only for operators, see SecurityConfig. */
@RestController
class ReconciliationController {

	record WrongBalance(UUID accountId, long balance, long postingsTotal) {
	}

	/**
	 * {@code payoutsInTransit} and {@code paidOut} are balances of the ledger. {@code openPayouts} and
	 * {@code paidPayouts} are what they must be according to the payouts. {@code missing} is the money that customers
	 * have twice, because the bank paid after people had given it back. The lists stop after 100 entries.
	 */
	record Report(boolean balanced, long postingsTotal, long payoutsInTransit, long openPayouts, long paidOut,
			long paidPayouts, long missing, List<UUID> wrongTransfers, List<UUID> wrongPayouts, List<UUID> wrongDecisions,
			List<UUID> wronglyRefunded,
			List<WrongBalance> wrongBalances) {
	}

	private final JdbcClient db;

	ReconciliationController(JdbcClient db) {
		this.db = db;
	}

	// REPEATABLE_READ gives all queries the same snapshot, so a transfer in progress cannot look like an error.
	// shortcut: reads every posting, add daily closing balances when the table is too large for that.
	@GetMapping("/reconciliation")
	@Operation(summary = "Check that postings sum to zero and match the balances and the open payouts")
	@Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
	public Report check() {
		long total = db.sql("SELECT coalesce(sum(amount), 0) FROM postings").query(Long.class).single();

		// Exactly the two postings that the transfer itself describes.
		List<UUID> wrongTransfers = db.sql("""
				SELECT t.id
				FROM transfers t LEFT JOIN postings p ON p.transfer_id = t.id
				GROUP BY t.id
				HAVING count(p.id) <> CASE t.status WHEN 'COMPLETED' THEN 2 ELSE 0 END
				    OR count(p.id) <> count(*) FILTER (WHERE (p.account_id, p.amount)
				                                       IN ((t.from_account_id, -t.amount), (t.to_account_id, t.amount)))
				LIMIT 100""").query(UUID.class).list();

		// The money of a paid payout left, and the money of a failed one went back to where it came from. When the
		// bank contradicted the decision of two people, the first booking says the opposite and a second one corrects it.
		List<UUID> wrongPayouts = db.sql("""
				SELECT p.id
				FROM payouts p JOIN transfers r ON r.id = p.id LEFT JOIN transfers f ON f.id = p.finish_transfer_id
				     LEFT JOIN transfers c ON c.id = p.correction_id
				WHERE (r.to_account_id, r.amount) <> (:inTransit, p.amount)
				   OR p.state IN ('PAID', 'FAILED') AND (f.status, f.from_account_id, f.to_account_id, f.amount)
				      <> ('COMPLETED', :inTransit,
				          CASE WHEN (p.state = 'PAID') <> (c.id IS NOT NULL) THEN :paidOut ELSE r.from_account_id END, p.amount)
				   OR c.id IS NOT NULL AND (c.status, c.from_account_id, c.to_account_id, c.amount)
				      <> ('COMPLETED', CASE p.state WHEN 'PAID' THEN :missing ELSE :paidOut END,
				          CASE p.state WHEN 'PAID' THEN :paidOut ELSE r.from_account_id END, p.amount)
				LIMIT 100""")
				.param("inTransit", Ledger.IN_TRANSIT).param("paidOut", Ledger.PAID_OUT).param("missing", Ledger.MISSING)
				.query(UUID.class).list();
		// A person ended the payout only when another one approved it, for this payout and with this outcome.
		List<UUID> wrongDecisions = db.sql("""
				SELECT p.id
				FROM payouts p LEFT JOIN payout_reviews r ON r.proposal_id = p.decision_id
				     LEFT JOIN payout_proposals q ON q.id = p.decision_id
				WHERE p.decision_id IS NOT NULL
				  AND (NOT r.approved OR r.reviewed_by = r.proposed_by OR q.payout_id <> p.id
				       OR (q.outcome = p.state) <> (p.correction_id IS NULL)
				       OR p.bank_answer IS NOT NULL AND (p.bank_answer = 'PAID') <> (p.state = 'PAID'))
				LIMIT 100""").query(UUID.class).list();

		// Refunds go the opposite way of their payment, and together they are not larger.
		List<UUID> wronglyRefunded = db.sql("""
				SELECT p.id
				FROM transfers r JOIN transfers p ON p.id = r.refund_of
				WHERE r.status = 'COMPLETED'
				GROUP BY p.id
				HAVING sum(r.amount) > p.amount OR p.status <> 'COMPLETED' OR p.kind <> 'TRANSFER'
				    OR bool_or((r.from_account_id, r.to_account_id) <> (p.to_account_id, p.from_account_id))
				LIMIT 100""").query(UUID.class).list();

		List<WrongBalance> wrong = db.sql("""
				SELECT a.id AS account_id, a.balance, coalesce(sum(p.amount), 0) AS postings_total
				FROM accounts a LEFT JOIN postings p ON p.account_id = a.id
				GROUP BY a.id
				HAVING a.balance <> coalesce(sum(p.amount), 0)
				LIMIT 100""").query(WrongBalance.class).list();

		long inTransit = balance(Ledger.IN_TRANSIT);
		long openPayouts = payouts("RESERVED", "SUBMITTED");
		long paidOut = balance(Ledger.PAID_OUT);
		long paidPayouts = payouts("PAID");

		long missing = -balance(Ledger.MISSING);
		return new Report(total == 0 && wrongTransfers.isEmpty() && wrongPayouts.isEmpty() && wrongDecisions.isEmpty()
				&& wronglyRefunded.isEmpty() && wrong.isEmpty() && inTransit == openPayouts && paidOut == paidPayouts
				&& missing == missingPayouts(),
				total, inTransit, openPayouts, paidOut, paidPayouts, missing, wrongTransfers, wrongPayouts, wrongDecisions,
				wronglyRefunded, wrong);
	}

	private long balance(UUID account) {
		return db.sql("SELECT balance FROM accounts WHERE id = :id").param("id", account).query(Long.class).single();
	}

	private long missingPayouts() {
		return db.sql("SELECT coalesce(sum(amount), 0) FROM payouts WHERE state = 'PAID' AND correction_id IS NOT NULL")
				.query(Long.class).single();
	}

	private long payouts(String... states) {
		return db.sql("SELECT coalesce(sum(amount), 0) FROM payouts WHERE state = ANY (:states)")
				.param("states", states).query(Long.class).single();
	}
}
