package dev.aldric.ledger.operations;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.common.PlainText;
import dev.aldric.ledger.payout.Decisions;
import dev.aldric.ledger.payout.Payout;
import dev.aldric.ledger.payout.StuckPayouts;
import dev.aldric.ledger.transfer.Ledger;
import dev.aldric.ledger.transfer.Transfer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

/** Everything the dashboard shows. Only for operators, see SecurityConfig. */
@RestController
@RequestMapping("/operations")
class OperationsController {

	private static final int ROWS = 10;

	/**
	 * {@code cameIn} is all money that ever entered. Together with {@code missing}, the money that customers have
	 * twice, it must be equal to the other three.
	 */
	record Money(long cameIn, long missing, long withCustomers, long inTransit, long paidOut) {
	}

	/** {@code stuck} includes {@code needPerson}, the ones that another attempt will probably not finish. */
	record OpenPayouts(long reserved, long submitted, long total, long stuck, long needPerson) {
	}

	record OutboxState(long pending, long oldestSeconds) {
	}

	record Movement(UUID id, Transfer.Kind kind, String fromName, String toName, long amount, Instant createdAt) {
	}

	/** Only the end of the account number. An operator does not need the rest. */
	record PayoutRow(UUID id, String bankCode, String accountEnd, long amount, Payout.State state, int attempts,
			String lastProblem, Instant createdAt, Instant updatedAt) {
	}

	/** {@code yours}: the caller made it, so somebody else must approve it. */
	record OpenProposal(long id, Decisions.Outcome outcome, String reason, String proposedBy, boolean yours, Instant proposedAt) {
	}

	record StuckRow(UUID id, String bankCode, String accountEnd, long amount, int attempts, String lastProblem,
			boolean needsPerson, Instant createdAt, Instant nextAttemptAt, OpenProposal proposal) {
	}

	/** {@code bankAnswer} is null until the bank says something final. {@code corrected}: it said the opposite. */
	record DecisionRow(UUID id, String bankCode, String accountEnd, long amount, Decisions.Outcome outcome, String reason,
			String proposedBy, String approvedBy, Instant decidedAt, String bankAnswer, boolean corrected) {
	}

	record Overview(Instant at, boolean demo, Money money, OpenPayouts openPayouts, OutboxState outbox,
			List<StuckRow> stuckPayouts, List<DecisionRow> decisions, List<PayoutRow> recentPayouts,
			List<Movement> recentMovements) {
	}

	private final JdbcClient db;
	private final StuckPayouts stuck;
	private final Decisions decisions;
	private final BankStatement bankStatement;
	private final BankConsole bank;
	private final boolean demo;

	OperationsController(JdbcClient db, StuckPayouts stuck, Decisions decisions, BankStatement bankStatement, BankConsole bank, Environment environment) {
		this.db = db;
		this.stuck = stuck;
		this.decisions = decisions;
		this.bankStatement = bankStatement;
		this.bank = bank;
		this.demo = environment.acceptsProfiles(Profiles.of("demo"));
	}

	// REPEATABLE_READ: all numbers on the page belong to the same moment, so they add up.
	// shortcut: sums every account for each refresh, keep running totals when there are many thousands of accounts.
	@GetMapping("/overview")
	@Operation(summary = "The state of the whole platform at one moment")
	@Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
	public Overview overview(@AuthenticationPrincipal Jwt operator) {
		Money money = db.sql("""
				SELECT coalesce(-sum(balance) FILTER (WHERE may_go_negative AND owner_id <> :system), 0)       AS came_in,
				       coalesce(-sum(balance) FILTER (WHERE id = :missing), 0)                                 AS missing,
				       coalesce(sum(balance) FILTER (WHERE NOT may_go_negative AND owner_id <> :system), 0)    AS with_customers,
				       coalesce(sum(balance) FILTER (WHERE id = :inTransit), 0)                                AS in_transit,
				       coalesce(sum(balance) FILTER (WHERE id = :paidOut), 0)                                  AS paid_out
				FROM accounts""")
				.param("system", Ledger.SYSTEM).param("inTransit", Ledger.IN_TRANSIT).param("paidOut", Ledger.PAID_OUT)
				.param("missing", Ledger.MISSING)
				.query(Money.class).single();

		OpenPayouts open = db.sql("""
				SELECT count(*) FILTER (WHERE state = 'RESERVED') AS reserved, count(*) FILTER (WHERE state = 'SUBMITTED') AS submitted,
				       coalesce(sum(amount), 0) AS total, :stuck AS stuck,
				       count(*) FILTER (WHERE needs_person) AS need_person
				FROM payouts WHERE state IN ('RESERVED', 'SUBMITTED')""")
				.param("stuck", stuck.count())
				.query(OpenPayouts.class).single();

		OutboxState outbox = db.sql("""
				SELECT count(*) AS pending, coalesce(extract(epoch FROM now() - min(created_at)), 0)::bigint AS oldest_seconds
				FROM outbox WHERE published_at IS NULL""").query(OutboxState.class).single();

		List<StuckRow> stuckRows = stuck.oldest(ROWS).stream().map(p -> new StuckRow(p.id(), p.bankCode(),
				p.accountNumber().substring(p.accountNumber().length() - 4), p.amount(), p.attempts(), p.lastProblem(),
				p.needsPerson(), p.createdAt(), p.nextAttemptAt(), openProposal(p.id(), operator))).toList();
		List<DecisionRow> decisions = db.sql("""
				SELECT p.id, p.bank_code, right(p.account_number, 4) AS account_end, p.amount, q.outcome, q.reason,
				       a.username AS proposed_by, b.username AS approved_by, r.created_at AS decided_at, p.bank_answer,
				       p.correction_id IS NOT NULL AS corrected
				FROM payout_reviews r JOIN payouts p ON p.decision_id = r.proposal_id JOIN payout_proposals q ON q.id = r.proposal_id
				JOIN customers a ON a.id = r.proposed_by JOIN customers b ON b.id = r.reviewed_by
				WHERE r.approved
				ORDER BY r.proposal_id DESC LIMIT :rows""")
				.param("rows", ROWS).query(DecisionRow.class).list();

		List<PayoutRow> payouts = db.sql("""
				SELECT id, bank_code, right(account_number, 4) AS account_end, amount, state, attempts, last_problem,
				       created_at, updated_at
				FROM payouts ORDER BY created_at DESC LIMIT :rows""")
				.param("rows", ROWS).query(PayoutRow.class).list();

		// Posting ids grow with time, so their primary key gives the newest movements without another index.
		List<Movement> movements = db.sql("""
				SELECT t.id, t.kind, f.name AS from_name, o.name AS to_name, t.amount, t.created_at
				FROM (SELECT id, transfer_id FROM postings WHERE amount > 0 ORDER BY id DESC LIMIT :rows) p
				JOIN transfers t ON t.id = p.transfer_id
				JOIN accounts f ON f.id = t.from_account_id
				JOIN accounts o ON o.id = t.to_account_id
				ORDER BY p.id DESC""")
				.param("rows", ROWS).query(Movement.class).list();

		return new Overview(Instant.now(), demo, money, open, outbox, stuckRows, decisions, payouts, movements);
	}

	private OpenProposal openProposal(UUID payout, Jwt operator) {
		return db.sql("""
				SELECT q.id, q.outcome, q.reason, c.username AS proposed_by, c.id = :operator AS yours, q.created_at AS proposed_at
				FROM payout_proposals q JOIN customers c ON c.id = q.proposed_by
				WHERE q.payout_id = :payout AND NOT EXISTS (SELECT FROM payout_reviews r WHERE r.proposal_id = q.id)""")
				.param("payout", payout).param("operator", UUID.fromString(operator.getSubject()))
				.query(OpenProposal.class).optional().orElse(null);
	}

	/** Separate from the overview, because a slow bank must not slow down the rest of the page. */
	@GetMapping("/bank")
	@Operation(summary = "Whether the bank answers, and what it says it has paid")
	BankConsole.Health bank() {
		return bank.health();
	}

	@GetMapping("/bank-statement")
	@Operation(summary = "What the last comparison with the statement of the bank found")
	BankStatement.Report bankStatement() {
		return bankStatement.latest();
	}

	@PostMapping("/bank-statement/read")
	@Operation(summary = "Read the new lines of the bank's statement now and compare every payment")
	BankStatement.Report readBankStatement() {
		try {
			return bankStatement.readNow();
		}
		catch (RestClientException e) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, "bank_unreachable", "The bank does not send its statement at the moment.");
		}
	}

	@PostMapping("/bank-statement/clear-restart")
	@Operation(summary = "Say that the restart of the bank's statement was looked at",
			description = "It comes back with the next reading while the bank still ends with a smaller number than before.")
	BankStatement.Report clearRestart(@AuthenticationPrincipal Jwt operator) {
		return bankStatement.clearRestart(UUID.fromString(operator.getSubject()));
	}

	record ProposalRequest(@NotNull Decisions.Outcome outcome,
			@Schema(example = "Bank help desk, case 4711: payment not found") @NotBlank @Size(max = 200)
			@Pattern(regexp = PlainText.FORMAT, message = PlainText.MESSAGE) String reason) {
	}

	record ProposalCreated(long id) {
	}

	record Review(@NotNull Boolean approve) {
	}

	@PostMapping("/payouts/{id}/proposals")
	@ResponseStatus(HttpStatus.CREATED)
	@Operation(summary = "Propose how a stuck payout ended, after talking to the bank",
			description = "Nothing moves until another operator approves. Until then the payout is not sent to the bank again.")
	ProposalCreated propose(@AuthenticationPrincipal Jwt operator, @PathVariable UUID id,
			@Valid @RequestBody ProposalRequest request) {
		return new ProposalCreated(decisions.propose(UUID.fromString(operator.getSubject()), id, request.outcome(), request.reason()));
	}

	@PostMapping("/proposals/{id}/review")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Approve or refuse a proposal", description = "Nobody can approve his own proposal, but he can take it back with approve = false.")
	void review(@AuthenticationPrincipal Jwt operator, @PathVariable long id, @Valid @RequestBody Review review) {
		decisions.review(UUID.fromString(operator.getSubject()), id, review.approve());
	}

	@PostMapping("/payouts/{id}/check")
	@ResponseStatus(HttpStatus.ACCEPTED)
	@Operation(summary = "Ask the bank about an open payout now instead of at the next planned time")
	void checkNow(@PathVariable UUID id) {
		if (!stuck.checkNow(id)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "no_open_payout", "This payout does not exist or is already final.");
		}
	}
}
