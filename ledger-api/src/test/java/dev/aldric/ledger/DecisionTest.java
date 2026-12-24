package dev.aldric.ledger;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.aldric.ledger.BankStub.Behaviour;
import dev.aldric.ledger.payout.PayoutService;
import dev.aldric.ledger.payout.PayoutWorker;
import dev.aldric.ledger.transfer.Ledger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** The bank says nothing useful about a payout of 30,000, so two operators, Ani and Bayu, decide. */
@Timeout(60)
class DecisionTest extends LedgerTest {

	@Autowired
	PayoutWorker worker;
	@Autowired
	PayoutService payouts;
	/** The user of the service, not the administrator. */
	@Autowired
	JdbcClient service;

	Customer siti;
	Customer ani;
	Customer bayu;
	UUID account;
	UUID payout;

	@BeforeEach
	void aPayoutThatTheBankRefusesToUnderstand() {
		BANK.reset();
		siti = newCustomer();
		ani = newCustomer(true);
		bayu = newCustomer(true);
		account = newAccount(siti, 100_000);
		BANK.behaviour = Behaviour.REFUSE_THE_REQUEST;
		payout = UUID.fromString(post("/payouts", siti, "k1", """
				{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":30000}""".formatted(account)).text("id"));
		attemptNow();
		BANK.behaviour = Behaviour.PAY;
		BANK.requests.clear();
	}

	@AfterEach
	void theBooksBalanceAndTheBankAgreesInTheEnd() {
		assertBalanced();
		BANK.reset();
		db.sql("SELECT id::text FROM payouts WHERE decision_id IS NOT NULL AND bank_answer IS NULL AND state = 'PAID'")
				.query(String.class).list().forEach(id -> BANK.decisions.putIfAbsent(id, "PAID"));
		db.sql("SELECT id::text FROM payouts WHERE decision_id IS NOT NULL AND bank_answer IS NULL AND state = 'FAILED'")
				.query(String.class).list().forEach(id -> BANK.decisions.putIfAbsent(id, "REJECTED"));
		db.sql("SELECT id FROM payout_proposals q WHERE NOT EXISTS (SELECT FROM payout_reviews r WHERE r.proposal_id = q.id)")
				.query(Long.class).list().forEach(id -> review(bayu, id, false));
		attemptNow();
		attemptNow();
		assertBalanced();
	}

	@Test
	void nothingMovesUntilASecondPersonApproves() {
		long proposal = propose(ani, "FAILED");
		assertThat(state()).isEqualTo("SUBMITTED");
		assertThat(balance(account)).isEqualTo(70_000);

		Response alone = review(ani, proposal, true);
		assertThat(alone.status()).isEqualTo(403);
		assertThat(alone.text("code")).isEqualTo("second_person_needed");
		assertThat(balance(account)).isEqualTo(70_000);

		assertThat(review(bayu, proposal, true).status()).isEqualTo(204);
		assertThat(state()).isEqualTo("FAILED");
		assertThat(balance(account)).isEqualTo(100_000);
		assertThat(balance(Ledger.IN_TRANSIT)).isZero();

		JsonNode decision = overview().path("decisions").get(0);
		assertThat(decision.path("id").asString()).isEqualTo(payout.toString());
		assertThat(decision.path("proposedBy").asString()).isEqualTo(ani.id().toString());
		assertThat(decision.path("approvedBy").asString()).isEqualTo(bayu.id().toString());
		assertThat(decision.path("reason").asString()).isEqualTo("case 4711");
		assertThat(decision.path("bankAnswer").isNull()).isTrue();
	}

	/** Without any Java code of ours, as the user of the service. */
	@Test
	void theDatabaseItselfRefusesOnePersonForBothSteps() {
		long proposal = propose(ani, "FAILED");
		String insert = "INSERT INTO payout_reviews (proposal_id, proposed_by, reviewed_by, approved) VALUES (?, ?, ?, true)";
		assertThatThrownBy(() -> service.sql(insert).params(proposal, ani.id(), ani.id()).update())
				.rootCause().hasMessageContaining("approval_needs_a_second_person");
		assertThatThrownBy(() -> service.sql(insert).params(proposal, bayu.id(), ani.id()).update())
				.as("a lie about who proposed it").rootCause().hasMessageContaining("foreign key");
		for (String change : List.of("UPDATE payout_proposals SET proposed_by = reviewed_by", "DELETE FROM payout_proposals",
				"UPDATE payout_reviews SET approved = true", "DELETE FROM payout_reviews")) {
			assertThatThrownBy(() -> service.sql(change.replace("reviewed_by", "proposed_by")).update())
					.as(change).rootCause().hasMessageContaining("permission denied");
		}
		assertThatThrownBy(() -> db.sql("UPDATE payout_proposals SET outcome = 'PAID'").update())
				.as("not even the owner").hasMessageContaining("cannot be changed");
	}

	@Test
	void whilePeopleDecideThePayoutIsAskedAboutButNotSent() {
		long proposal = propose(ani, "FAILED");
		attemptNow();
		assertThat(BANK.requests).containsExactly("GET " + payout);
		assertThat(overview().path("stuckPayouts").get(0).path("proposal").path("id").asLong()).isEqualTo(proposal);
		assertThat(overview().path("stuckPayouts").get(0).path("lastProblem").asString()).endsWith("people are deciding about it");

		assertThat(review(ani, proposal, false).status()).as("she takes it back").isEqualTo(204);
		attemptNow();
		assertThat(BANK.requests).as("now it is sent again").contains("POST " + payout);
		assertThat(state()).isEqualTo("PAID");
	}

	@ParameterizedTest
	@CsvSource({
			"PAID,   PAID,     PAID,   70000,  false",
			"FAILED, REJECTED, FAILED, 100000, false",
			"PAID,   REJECTED, FAILED, 100000, true",
			// The customer has the money twice, and nobody takes it from his account without asking.
			"FAILED, PAID,     PAID,   100000, true" })
	void aLateAnswerIsNeverLost(String decided, String bankSays, String state, long customerHas, boolean corrected) {
		long missingBefore = -balance(Ledger.MISSING);
		long paidOutBefore = balance(Ledger.PAID_OUT);
		review(bayu, propose(ani, decided), true);
		attemptNow();
		assertThat(BANK.requests).as("a decided payout is only asked about").containsExactly("GET " + payout);
		assertThat(state()).as("the bank still does not know it").isEqualTo(decided);

		BANK.decisions.put(payout.toString(), bankSays);
		attemptNow();
		assertThat(state()).isEqualTo(state);
		assertThat(balance(account)).isEqualTo(customerHas);
		assertThat(balance(Ledger.PAID_OUT) - paidOutBefore).as("what the bank says it paid").isEqualTo(bankSays.equals("PAID") ? 30_000 : 0);
		assertThat(-balance(Ledger.MISSING) - missingBefore).isEqualTo(corrected && bankSays.equals("PAID") ? 30_000 : 0);
		assertBalanced();

		JsonNode decision = overview().path("decisions").get(0);
		assertThat(decision.path("bankAnswer").asString()).isEqualTo(bankSays);
		assertThat(decision.path("corrected").asBoolean()).isEqualTo(corrected);
		JsonNode money = overview().path("money");
		assertThat(money.path("cameIn").asLong() + money.path("missing").asLong()).isEqualTo(money.path("withCustomers").asLong()
				+ money.path("inTransit").asLong() + money.path("paidOut").asLong());

		BANK.requests.clear();
		attemptNow();
		assertThat(BANK.requests).as("the bank has answered, so nobody asks again").isEmpty();
	}

	/** This worker froze before the decision and wakes up after it. Its answer must not be thrown away. */
	@Test
	void anAnswerThatWasOnItsWayDuringTheDecisionIsBookedAsALateOne() {
		review(bayu, propose(ani, "FAILED"), true);
		assertThat(payouts.finish(payout, true, null)).isTrue();
		assertThat(state()).isEqualTo("PAID");
		assertThat(payouts.finish(payout, true, null)).as("the same answer again").isFalse();
		BANK.decisions.put(payout.toString(), "PAID");
	}

	@Test
	void anAnswerAndAnApprovalAtTheSameMomentBothCount() throws Exception {
		long proposal = propose(ani, "FAILED");
		BANK.decisions.put(payout.toString(), "PAID");
		List<Object> results = atTheSameTime(List.<Callable<Object>>of(
				() -> payouts.finish(payout, true, null), () -> review(bayu, proposal, true).status()));
		assertThat(results.get(0)).isEqualTo(true);
		assertThat(results.get(1)).isIn(204, 409);
		assertThat(state()).as("the bank knows best, whoever was first").isEqualTo("PAID");
	}

	@Test
	void nobodyApprovesWhileTheBankIsBeingAsked() {
		long proposal = propose(ani, "FAILED");
		db.sql("UPDATE payouts SET next_attempt_at = now() WHERE id = ?").param(payout).update();
		payouts.claim(10);
		assertThat(review(bayu, proposal, true).text("code")).isEqualTo("bank_is_being_asked");
		db.sql("UPDATE payouts SET claimed_until = now() - interval '1 second' WHERE id = ?").param(payout).update();
		assertThat(review(bayu, proposal, true).status()).isEqualTo(204);
	}

	/** The worker looked before the proposal existed, so it would still send the payout. */
	@Test
	void nobodyProposesWhileAWorkerMaySendThePayout() {
		db.sql("UPDATE payouts SET next_attempt_at = now() WHERE id = ?").param(payout).update();
		assertThat(payouts.claim(10)).filteredOn(claim -> claim.id().equals(payout)).singleElement()
				.satisfies(claim -> assertThat(claim.inHumanHands()).isFalse());
		Response refused = propose(ani, payout, "FAILED");
		assertThat(refused.status()).as(refused.raw().body()).isEqualTo(409);
		assertThat(refused.text("code")).isEqualTo("bank_is_being_asked");
		db.sql("UPDATE payouts SET claimed_until = now() - interval '1 second' WHERE id = ?").param(payout).update();
		assertThat(propose(ani, payout, "FAILED").status()).isEqualTo(201);
	}

	/** The policy stops the claim after it has begun and before it locks the payout, without any waiting time. */
	@Test
	void aProposalSavedWhileTheClaimBeginsIsStillSeen() throws Exception {
		db.sql("UPDATE payouts SET next_attempt_at = now() WHERE id = ?").param(payout).update();
		db.sql("ALTER TABLE payouts ENABLE ROW LEVEL SECURITY").update();
		db.sql("CREATE POLICY wait_here ON payouts USING (pg_advisory_xact_lock_shared(4711) IS NOT NULL)").update();
		try (var worker = Executors.newSingleThreadExecutor(); Connection gate = ADMINISTRATOR.getConnection()) {
			gate.createStatement().execute("SELECT pg_advisory_lock(4711)");
			Future<List<PayoutService.Claim>> claims = worker.submit(() -> payouts.claim(10));
			await().until(() -> db.sql("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
					.query(Long.class).single() == 1);
			db.sql("INSERT INTO payout_proposals (payout_id, outcome, reason, proposed_by) VALUES (?, 'FAILED', 'case 4711', ?)")
					.params(payout, ani.id()).update();
			gate.createStatement().execute("SELECT pg_advisory_unlock(4711)");
			assertThat(claims.get()).filteredOn(claim -> claim.id().equals(payout)).singleElement()
					.satisfies(claim -> assertThat(claim.inHumanHands()).isTrue());
		}
		finally {
			db.sql("DROP POLICY wait_here ON payouts").update();
			db.sql("ALTER TABLE payouts DISABLE ROW LEVEL SECURITY").update();
		}
	}

	@Test
	void anOperatorDoesNotDecideAboutHisOwnPayout() {
		BANK.behaviour = Behaviour.REFUSE_THE_REQUEST;
		UUID own = UUID.fromString(post("/payouts", ani, "own", """
				{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":1000}"""
				.formatted(newAccount(ani, 1_000))).text("id"));
		attemptNow();
		BANK.behaviour = Behaviour.PAY;
		assertThat(propose(ani, own, "FAILED").text("code")).isEqualTo("own_payout");
		long proposal = propose(bayu, own, "FAILED").body().path("id").asLong();
		assertThat(review(ani, proposal, true).text("code")).isEqualTo("own_payout");
		assertThat(review(newCustomer(true), proposal, true).status()).isEqualTo(204);
	}

	@Test
	void oneProposalGetsOneReview() throws Exception {
		long proposal = propose(ani, "FAILED");
		assertThat(proposeAgain(bayu).text("code")).isEqualTo("already_proposed");
		List<Integer> answers = atTheSameTime(java.util.Collections.nCopies(6, () -> review(bayu, proposal, true).status()));
		assertThat(answers).containsOnlyOnce(204).filteredOn(status -> status != 204).containsOnly(409);
		assertThat(balance(account)).as("given back once").isEqualTo(100_000);
	}

	@Test
	void aPayoutThatMayStillFinishByItselfIsLeftAlone() {
		UUID young = UUID.fromString(post("/payouts", siti, "k2", """
				{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":1000}""".formatted(account)).text("id"));
		assertThat(propose(ani, young, "PAID").text("code")).isEqualTo("too_early");

		BANK.behaviour = Behaviour.OFFLINE;
		attemptNow();
		assertThat(propose(ani, young, "PAID").text("code")).as("one attempt without an answer is normal").isEqualTo("too_early");

		BANK.behaviour = Behaviour.PAY;
		attemptNow();
		attemptNow();
		assertThat(propose(ani, young, "PAID").text("code")).isEqualTo("already_final");
		assertThat(propose(ani, UUID.randomUUID(), "PAID").status()).isEqualTo(404);
		assertThat(review(ani, 999_999_999, true).status()).isEqualTo(404);
	}

	@Test
	void theBankIsNotAskedForEver() {
		review(bayu, propose(ani, "FAILED"), true);
		db.sql("ALTER TABLE payout_reviews DISABLE TRIGGER USER").update();
		db.sql("UPDATE payout_reviews SET created_at = now() - interval '8 days' WHERE reviewed_by = ?").param(bayu.id()).update();
		db.sql("ALTER TABLE payout_reviews ENABLE TRIGGER USER").update();
		attemptNow();
		assertThat(db.sql("SELECT next_attempt_at = 'infinity' FROM payouts WHERE id = ?").param(payout)
				.query(Boolean.class).single()).isTrue();
	}

	@Test
	void onlyOperatorsDecideAndTheyMustSayWhy() {
		assertThat(propose(siti, payout, "FAILED").status()).isEqualTo(403);
		assertThat(review(siti, 1, true).status()).isEqualTo(403);
		String path = "/operations/payouts/" + payout + "/proposals";
		assertThat(post(path, ani, null, "{\"outcome\":\"FAILED\",\"reason\":\" \"}").status()).isEqualTo(400);
		assertThat(post(path, ani, null, "{\"outcome\":\"MAYBE\",\"reason\":\"x\"}").status()).isEqualTo(400);
		assertThat(post("/operations/proposals/1/review", ani, null, "{}").status()).isEqualTo(400);
	}

	private long propose(Customer operator, String outcome) {
		Response response = propose(operator, payout, outcome);
		assertThat(response.status()).as(response.raw().body()).isEqualTo(201);
		return response.body().path("id").asLong();
	}

	private Response proposeAgain(Customer operator) {
		return propose(operator, payout, "PAID");
	}

	private Response propose(Customer operator, UUID id, String outcome) {
		return post("/operations/payouts/" + id + "/proposals", operator, null,
				"{\"outcome\":\"%s\",\"reason\":\"case 4711\"}".formatted(outcome));
	}

	private Response review(Customer operator, long proposal, boolean approve) {
		return post("/operations/proposals/" + proposal + "/review", operator, null, "{\"approve\":%s}".formatted(approve));
	}

	private JsonNode overview() {
		return get("/operations/overview", bayu).body();
	}

	private String state() {
		return db.sql("SELECT state FROM payouts WHERE id = ?").param(payout).query(String.class).single();
	}

	private void attemptNow() {
		db.sql("""
				UPDATE payouts SET next_attempt_at = now(), claimed_until = NULL
				WHERE state IN ('RESERVED', 'SUBMITTED') OR decision_id IS NOT NULL AND bank_answer IS NULL""").update();
		worker.run();
		worker.finishRunning();
	}

	private void assertBalanced() {
		Response report = get("/reconciliation", bayu);
		assertThat(report.body().path("balanced").asBoolean()).as(report.raw().body()).isTrue();
	}
}
