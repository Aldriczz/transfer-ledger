package dev.aldric.ledger.payout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.aldric.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Two people end a payout that the bank gives no answer about: one proposes, another one approves. The
 * database refuses an approval by the same person, see V6__decisions_by_two_people.sql. The checks here
 * exist to give a clear message.
 */
@Service
public class Decisions {

	public enum Outcome {
		/** The money has left the bank. */
		PAID,
		/** It has not, and the customer gets it back. */
		FAILED
	}

	private record Case(UUID payoutId, UUID customer, Payout.State state, boolean needsLook, boolean beingAsked) {
	}

	private record Proposal(UUID payoutId, Outcome outcome, UUID proposedBy) {
	}

	private final JdbcClient db;
	private final PayoutService payouts;
	private final long stuckAfterMillis;

	Decisions(JdbcClient db, PayoutService payouts, @Value("${ledger.payouts.stuck-after}") Duration stuckAfter) {
		this.db = db;
		this.payouts = payouts;
		this.stuckAfterMillis = stuckAfter.toMillis();
	}

	/** From now on the bank is only asked about the payout. It is not sent again, see PayoutService.claim. */
	@Transactional
	public long propose(UUID operator, UUID payoutId, Outcome outcome, String reason) {
		Case payout = lock(payoutId);
		refuseOwnPayout(operator, payout);
		refuseWhenFinal(payout);
		if (!payout.needsLook() || payout.state() != Payout.State.SUBMITTED) {
			throw new ApiException(HttpStatus.CONFLICT, "too_early", "The bank may still answer by itself. Wait until the payout is stuck.");
		}
		if (openProposal(payoutId).isPresent()) {
			throw new ApiException(HttpStatus.CONFLICT, "already_proposed", "There is a proposal for this payout. Approve it or refuse it first.");
		}
		// A worker that claimed the payout before may still send it.
		refuseWhileTheBankIsAsked(payout);
		return db.sql("""
				INSERT INTO payout_proposals (payout_id, outcome, reason, proposed_by)
				VALUES (:payout, :outcome, :reason, :operator)
				RETURNING id""")
				.param("payout", payoutId)
				.param("outcome", outcome.name())
				.param("reason", reason)
				.param("operator", operator)
				.query(Long.class)
				.single();
	}

	/** An approval and the movement of money are saved together or not at all. */
	@Transactional
	public void review(UUID operator, long proposalId, boolean approve) {
		Proposal proposal = db.sql("SELECT payout_id, outcome, proposed_by FROM payout_proposals WHERE id = :id")
				.param("id", proposalId)
				.query(Proposal.class)
				.optional()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "no_such_proposal", "There is no proposal " + proposalId + "."));
		// Everybody who changes a payout locks it first, so the checks below stay true until the commit.
		Case payout = lock(proposal.payoutId());
		refuseOwnPayout(operator, payout);
		if (db.sql("SELECT count(*) FROM payout_reviews WHERE proposal_id = :id").param("id", proposalId)
				.query(Long.class).single() > 0) {
			throw new ApiException(HttpStatus.CONFLICT, "already_reviewed", "Somebody has already approved or refused this proposal.");
		}
		if (approve) {
			if (operator.equals(proposal.proposedBy())) {
				throw new ApiException(HttpStatus.FORBIDDEN, "second_person_needed", "Somebody else must approve your proposal.");
			}
			refuseWhenFinal(payout);
			refuseWhileTheBankIsAsked(payout);
		}
		db.sql("""
				INSERT INTO payout_reviews (proposal_id, proposed_by, reviewed_by, approved)
				VALUES (:id, :proposedBy, :operator, :approved)""")
				.param("id", proposalId)
				.param("proposedBy", proposal.proposedBy())
				.param("operator", operator)
				.param("approved", approve)
				.update();
		if (approve) {
			payouts.finishByDecision(proposal.payoutId(), proposal.outcome() == Outcome.PAID, proposalId);
		}
	}

	private Case lock(UUID payoutId) {
		return db.sql("""
				SELECT p.id AS payout_id, t.requested_by AS customer, p.state, coalesce(p.claimed_until > now(), false) AS being_asked,
				       p.needs_person OR p.created_at < now() - :after * interval '1 millisecond' AS needs_look
				FROM payouts p JOIN transfers t ON t.id = p.id WHERE p.id = :id FOR UPDATE OF p""")
				.param("id", payoutId)
				.param("after", stuckAfterMillis)
				.query(Case.class)
				.optional()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "payout_not_found", "There is no payout " + payoutId + "."));
	}

	/** An operator can be a customer too, and would decide about money for himself. */
	private static void refuseOwnPayout(UUID operator, Case payout) {
		if (operator.equals(payout.customer())) {
			throw new ApiException(HttpStatus.FORBIDDEN, "own_payout", "This is your own payout. Two other people must decide about it.");
		}
	}

	private static void refuseWhileTheBankIsAsked(Case payout) {
		if (payout.beingAsked()) {
			throw new ApiException(HttpStatus.CONFLICT, "bank_is_being_asked",
					"We are talking to the bank about this payout right now. Try again in a few seconds.");
		}
	}

	private static void refuseWhenFinal(Case payout) {
		if (payout.state() == Payout.State.PAID || payout.state() == Payout.State.FAILED) {
			throw new ApiException(HttpStatus.CONFLICT, "already_final",
					"The bank has answered in the meantime. The payout is " + payout.state() + ".");
		}
	}

	private Optional<Long> openProposal(UUID payoutId) {
		return db.sql("""
				SELECT p.id
				FROM payout_proposals p LEFT JOIN payout_reviews r ON r.proposal_id = p.id
				WHERE p.payout_id = :payout AND r.proposal_id IS NULL""")
				.param("payout", payoutId)
				.query(Long.class)
				.optional();
	}
}
