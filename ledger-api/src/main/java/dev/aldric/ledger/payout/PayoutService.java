package dev.aldric.ledger.payout;

import java.sql.Types;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.ledger.tracing.StoredTrace;
import dev.aldric.ledger.transfer.Ledger;
import dev.aldric.ledger.transfer.Ledger.Movement;
import dev.aldric.ledger.transfer.Transfer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every change of a payout. Each method is one short transaction, and none of them talks to the bank.
 * PayoutWorker calls the bank between these transactions.
 */
@Service
public class PayoutService {

	/** {@code payout} is empty when the balance was too low. */
	public record Requested(Optional<Payout> payout, boolean replayed) {
	}

	/**
	 * One payout that this worker may process now. {@code attempt} proves later that the claim is still his.
	 * {@code maybeSent}: an earlier attempt may have reached the bank.
	 * {@code keyTooOld}: that was so long ago that the bank may have forgotten the key. {@code inHumanHands}: people
	 * are deciding about it, or have decided. In both cases the bank is only asked and never told to pay.
	 */
	public record Claim(UUID id, int attempt, String bankCode, String accountNumber, long amount, String traceparent,
			boolean maybeSent, boolean keyTooOld, boolean inHumanHands) {
	}

	private record Current(UUID id, long amount, Payout.State state, boolean waitsForLateAnswer) {
	}

	private static final Logger log = LoggerFactory.getLogger(PayoutService.class);

	private final JdbcClient db;
	private final Ledger ledger;
	private final StoredTrace trace;
	private final Duration lease;
	private final Duration firstRetry;
	private final Duration keyLifetime;
	private final Duration lateCheck;
	private final Duration lateCheckFor;

	PayoutService(JdbcClient db, Ledger ledger, StoredTrace trace, @Value("${ledger.payouts.lease}") Duration lease,
			@Value("${ledger.payouts.first-retry}") Duration firstRetry,
			@Value("${ledger.payouts.key-lifetime}") Duration keyLifetime,
			@Value("${ledger.payouts.late-check}") Duration lateCheck,
			@Value("${ledger.payouts.late-check-for}") Duration lateCheckFor) {
		this.db = db;
		this.ledger = ledger;
		this.trace = trace;
		this.lease = lease;
		this.firstRetry = firstRetry;
		this.keyLifetime = keyLifetime;
		this.lateCheck = lateCheck;
		this.lateCheckFor = lateCheckFor;
	}

	/** Sets the money aside and saves the payout, both or neither. */
	@Transactional
	public Requested request(UUID caller, String idempotencyKey, PayoutRequest request) {
		// The description also holds the destination, so the same key with another destination is refused.
		Ledger.Result reserved = ledger.move(new Movement(Transfer.Kind.PAYOUT, caller, idempotencyKey,
				request.fromAccountId(), Ledger.IN_TRANSIT, request.amount(),
				"Payout to " + request.bankCode() + " " + request.accountNumber(), null), () -> {
				});
		UUID id = reserved.transfer().id();
		if (reserved.transfer().status() == Transfer.Status.DECLINED) {
			return new Requested(Optional.empty(), reserved.replayed());
		}
		if (!reserved.replayed()) {
			db.sql("""
					INSERT INTO payouts (id, bank_code, account_number, amount, traceparent)
					VALUES (:id, :bank, :account, :amount, :traceparent)""")
					.param("id", id)
					.param("bank", request.bankCode())
					.param("account", request.accountNumber())
					.param("amount", request.amount())
					.param("traceparent", trace.current(), Types.VARCHAR)
					.update();
		}
		return new Requested(Optional.of(find(caller, id)), reserved.replayed());
	}

	@Transactional(readOnly = true)
	public Payout find(UUID caller, UUID id) {
		return db.sql("""
				SELECT p.id, bank_code, account_number, p.amount, state, attempts, last_problem, p.created_at, updated_at
				FROM payouts p JOIN transfers t ON t.id = p.id
				WHERE p.id = :id AND t.requested_by = :caller""")
				.param("id", id)
				.param("caller", caller)
				.query(Payout.class)
				.optional()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "payout_not_found",
						"You have no payout " + id + "."));
	}

	/**
	 * Takes payouts that are due. SKIP LOCKED and claimed_until give each payout to one worker, on any
	 * instance. The state SUBMITTED is committed before the bank is called, so a crash cannot hide the call.
	 * Payouts that people decided are due as well, until the bank has said something final about them.
	 */
	@Transactional
	public List<Claim> claim(int limit) {
		List<UUID> claimed = db.sql("""
				WITH due AS (
				    SELECT id
				    FROM payouts
				    WHERE (state IN ('RESERVED', 'SUBMITTED') OR (decision_id IS NOT NULL AND bank_answer IS NULL))
				      AND next_attempt_at <= now()
				      AND (claimed_until IS NULL OR claimed_until < now())
				    ORDER BY next_attempt_at
				    LIMIT :limit
				    FOR UPDATE SKIP LOCKED)
				UPDATE payouts p
				SET state = CASE p.state WHEN 'RESERVED' THEN 'SUBMITTED' ELSE p.state END,
				    attempts = attempts + 1, updated_at = now(),
				    first_attempt_at = coalesce(first_attempt_at, now()),
				    claimed_until = now() + :lease * interval '1 millisecond'
				FROM due
				WHERE p.id = due.id
				RETURNING p.id""")
				.param("limit", limit)
				.param("lease", lease.toMillis())
				.query(UUID.class)
				.list();
		if (claimed.isEmpty()) {
			return List.of();
		}
		// A second statement, because the first one sees the proposals as they were before it had locked the payouts.
		// From the lock on, Decisions refuses new ones.
		return db.sql("""
				SELECT p.id, p.attempts AS attempt, p.bank_code, p.account_number, p.amount, p.traceparent,
				       p.attempts > 1 AS maybe_sent,
				       p.first_attempt_at < now() - :keyLifetime * interval '1 millisecond' AS key_too_old,
				       p.decision_id IS NOT NULL OR EXISTS (
				           SELECT FROM payout_proposals q LEFT JOIN payout_reviews r ON r.proposal_id = q.id
				           WHERE q.payout_id = p.id AND r.proposal_id IS NULL) AS in_human_hands
				FROM payouts p
				WHERE p.id IN (:claimed)""")
				.param("claimed", claimed)
				.param("keyLifetime", keyLifetime.toMillis())
				.query(Claim.class)
				.list();
	}

	/**
	 * Books the final answer of the bank: the money leaves for good, or the customer gets it back. When people
	 * have decided before, this is a late answer, which is saved and may need a correction.
	 *
	 * @return false when the answer was known already and nothing changed
	 */
	@Transactional
	public boolean finish(UUID id, boolean paid, String problem) {
		Current payout = lock(id);
		if (payout.waitsForLateAnswer()) {
			bookLateAnswer(payout, paid);
			return true;
		}
		if (payout.state() != Payout.State.SUBMITTED) {
			return false;
		}
		book(payout, paid, problem, null);
		return true;
	}

	/** Called by Decisions after the second person approved, in the same transaction. */
	@Transactional(propagation = Propagation.MANDATORY)
	void finishByDecision(UUID id, boolean paid, long decision) {
		book(lock(id), paid, paid ? null : "the bank did not pay, as we found out by asking", decision);
	}

	private Current lock(UUID id) {
		return db.sql("""
				SELECT id, amount, state, decision_id IS NOT NULL AND bank_answer IS NULL AS waits_for_late_answer
				FROM payouts WHERE id = :id FOR UPDATE""")
				.param("id", id).query(Current.class).single();
	}

	private void book(Current payout, boolean paid, String problem, Long decision) {
		UUID id = payout.id();
		Transfer reservation = ledger.find(id).orElseThrow();
		// Paid and returned share one key, so the database itself refuses to do both.
		Ledger.Result finish = ledger.move(new Movement(Transfer.Kind.PAYOUT, Ledger.SYSTEM, "finish-" + id,
				Ledger.IN_TRANSIT, paid ? Ledger.PAID_OUT : reservation.fromAccountId(), payout.amount(),
				!paid ? "Payout returned" : decision == null ? "Payout confirmed by the bank" : "Payout confirmed by two people",
				null), () -> {
				});
		if (finish.transfer().status() != Transfer.Status.COMPLETED) {
			throw new IllegalStateException("less money in transit than payout " + id + " reserved");
		}
		db.sql("""
				UPDATE payouts
				SET state = :state, finish_transfer_id = :finish, last_problem = :problem,
				    needs_person = false, claimed_until = NULL, updated_at = now(), decision_id = :decision,
				    next_attempt_at = now() + :lateCheck * interval '1 millisecond'
				WHERE id = :id""")
				.param("state", paid ? "PAID" : "FAILED")
				.param("finish", finish.transfer().id())
				.param("problem", problem, Types.VARCHAR)
				.param("decision", decision, Types.BIGINT)
				.param("lateCheck", lateCheck.toMillis())
				.param("id", id)
				.update();
	}

	/**
	 * What the bank says is a fact, so the books follow it, also against the decision of two people. The first
	 * booking stays, and a second one corrects it.
	 */
	private void bookLateAnswer(Current payout, boolean paid) {
		UUID correction = null;
		if (paid != (payout.state() == Payout.State.PAID)) {
			UUID customerAccount = ledger.find(payout.id()).orElseThrow().fromAccountId();
			// The customer may have spent what he got back. Asking him for it is work for people, not for this code.
			Movement repair = paid
					? new Movement(Transfer.Kind.PAYOUT, Ledger.SYSTEM, "correct-" + payout.id(), Ledger.MISSING, Ledger.PAID_OUT,
							payout.amount(), "The bank paid after the money was given back", null)
					: new Movement(Transfer.Kind.PAYOUT, Ledger.SYSTEM, "correct-" + payout.id(), Ledger.PAID_OUT, customerAccount,
							payout.amount(), "The bank did not pay after all", null);
			Ledger.Result result = ledger.move(repair, () -> {
			});
			if (result.transfer().status() != Transfer.Status.COMPLETED) {
				throw new IllegalStateException("payout " + payout.id() + " could not be corrected");
			}
			correction = result.transfer().id();
			log.atWarn().addKeyValue("transferId", payout.id()).addKeyValue("paid", paid)
					.log("the bank contradicts the decision of two people");
		}
		db.sql("""
				UPDATE payouts
				SET state = :state, bank_answer = :answer, bank_answered_at = now(), correction_id = :correction,
				    claimed_until = NULL, updated_at = now()
				WHERE id = :id""")
				.param("state", paid ? "PAID" : "FAILED")
				.param("answer", paid ? "PAID" : "REJECTED")
				.param("correction", correction, Types.OTHER)
				.param("id", payout.id())
				.update();
	}

	/**
	 * No final answer. Waits twice as long after each attempt, at most a minute, and never gives up. A payout that
	 * people decided is asked about less often, and only for some days. Nothing changes when the claim has run out
	 * and another attempt has taken the payout since.
	 *
	 * @param needsPerson repeating will probably not help, so operators see it at once
	 */
	@Transactional
	public void tryLater(UUID id, int attempt, String problem, boolean needsPerson) {
		db.sql("""
				UPDATE payouts
				SET claimed_until = NULL, last_problem = :problem, needs_person = :needsPerson, updated_at = now(),
				    next_attempt_at = now() + least(:first * power(2, least(attempts, 10) - 1), 60000) * interval '1 millisecond'
				WHERE id = :id AND attempts = :attempt AND state = 'SUBMITTED'""")
				.param("attempt", attempt)
				.param("problem", problem)
				.param("needsPerson", needsPerson)
				.param("first", firstRetry.toMillis())
				.param("id", id)
				.update();
		db.sql("""
				UPDATE payouts p
				SET claimed_until = NULL,
				    next_attempt_at = CASE WHEN r.created_at > now() - :lateCheckFor * interval '1 millisecond'
				                           THEN now() + :lateCheck * interval '1 millisecond' ELSE 'infinity' END
				FROM payout_reviews r
				WHERE p.id = :id AND p.attempts = :attempt AND r.proposal_id = p.decision_id AND p.bank_answer IS NULL""")
				.param("attempt", attempt)
				.param("lateCheckFor", lateCheckFor.toMillis())
				.param("lateCheck", lateCheck.toMillis())
				.param("id", id)
				.update();
	}
}
