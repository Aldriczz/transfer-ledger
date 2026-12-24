package dev.aldric.ledger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Siti has 100,000 and sends 30,000 to her bank account. After every test the money in transit must match
 * the open payouts, and the bank must have paid exactly what the ledger says it paid.
 */
// A payout that is claimed again and again would otherwise keep the test run going forever.
@Timeout(60)
class PayoutTest extends LedgerTest {

	@Autowired
	PayoutWorker worker;

	@Autowired
	PayoutService payouts;

	Customer siti;
	UUID account;

	@BeforeEach
	void aCustomerWithMoney() {
		BANK.reset();
		siti = newCustomer();
		account = newAccount(siti, 100_000);
	}

	@AfterEach
	void theBooksBalanceAndTheBankAgrees() {
		assertBalanced();
		BANK.reset();
		// Finish what a test left open, so that the next test starts clean.
		attemptNow();
		attemptNow();
		assertBalanced();
		long bankPaid = db.sql("SELECT coalesce(sum(amount), 0) FROM payouts WHERE id::text = ANY (?)")
				.param(BANK.decisions.entrySet().stream().filter(d -> d.getValue().equals("PAID")).map(d -> d.getKey())
						.toArray(String[]::new))
				.query(Long.class).single();
		assertThat(balance(Ledger.PAID_OUT)).as("paid out in the ledger, paid by the bank").isEqualTo(bankPaid);
	}

	@Test
	void theMoneyIsSetAsideFirstAndLeavesWhenTheBankHasPaid() {
		Response response = payout("k1", 30_000);
		UUID id = id(response);

		assertThat(response.status()).isEqualTo(202);
		assertThat(response.text("state")).isEqualTo("RESERVED");
		assertThat(response.raw().headers().firstValue("Location")).hasValue("/payouts/" + id);
		assertThat(balance(account)).as("the customer cannot spend it twice").isEqualTo(70_000);
		assertThat(balance(Ledger.IN_TRANSIT)).isEqualTo(30_000);
		assertBalanced();

		attempt();

		assertThat(state(id)).isEqualTo("PAID");
		assertThat(balance(account)).isEqualTo(70_000);
		assertThat(balance(Ledger.IN_TRANSIT)).isZero();
		assertThat(BANK.requests).containsExactly("POST " + id);
	}

	@Test
	void whenTheBankRefusesTheCustomerGetsTheMoneyBack() {
		BANK.behaviour = Behaviour.REJECT;
		UUID id = id(payout("k1", 30_000));

		attempt();

		assertThat(state(id)).isEqualTo("FAILED");
		assertThat(get("/payouts/" + id, siti).text("lastProblem")).isEqualTo("account closed");
		assertThat(balance(account)).isEqualTo(100_000);
	}

	@Test
	void aTimeoutAfterTheBankHasPaidIsNeitherPaidAgainNorGivenBack() {
		BANK.behaviour = Behaviour.PAY_BUT_NEVER_ANSWER;
		UUID id = id(payout("k1", 30_000));

		attempt();

		assertThat(state(id)).as("nobody knows yet, so nothing is booked").isEqualTo("SUBMITTED");
		assertThat(balance(account)).isEqualTo(70_000);
		assertThat(balance(Ledger.IN_TRANSIT)).isEqualTo(30_000);
		assertThat(get("/payouts/" + id, siti).text("lastProblem")).isEqualTo("the bank did not answer in time");

		attemptNow();

		assertThat(state(id)).isEqualTo("PAID");
		assertThat(BANK.requests).as("the second attempt asks and does not pay").containsExactly("POST " + id, "GET " + id);
	}

	@Test
	void aRequestThatNeverReachedTheBankIsSentAgainWithTheSameKey() {
		BANK.behaviour = Behaviour.LOSE_THE_REQUEST;
		UUID id = id(payout("k1", 30_000));
		attempt();
		assertThat(state(id)).isEqualTo("SUBMITTED");

		BANK.behaviour = Behaviour.PAY;
		attemptNow();

		assertThat(state(id)).isEqualTo("PAID");
		assertThat(BANK.requests).containsExactly("POST " + id, "GET " + id, "POST " + id);
	}

	@ParameterizedTest
	@EnumSource(names = { "OFFLINE", "PAY_BUT_ANSWER_NONSENSE", "PAY_BUT_SAY_PENDING", "PAY_BUT_NAME_ANOTHER_AMOUNT",
			"PAY_BUT_NAME_ANOTHER_KEY" })
	void anErrorOrNonsenseIsNotAnAnswer(Behaviour behaviour) {
		BANK.behaviour = behaviour;
		UUID id = id(payout("k1", 30_000));

		attempt();

		assertThat(state(id)).isEqualTo("SUBMITTED");
		assertThat(balance(Ledger.IN_TRANSIT)).isEqualTo(30_000);
		assertThat(get("/actuator/prometheus", null).raw().body()).as("an alert looks for this name")
				.contains("ledger_payouts_attempts_total{outcome=\"no_clear_answer\"}");
	}

	/** Otherwise the first and the second payment could both arrive, because the bank no longer knows the first one. */
	@Test
	void aPayoutIsNotSentAgainWhenTheBankMayHaveForgottenItsKey() {
		BANK.behaviour = Behaviour.PAY_BUT_NEVER_ANSWER;
		UUID id = id(payout("k1", 30_000));
		attempt();
		BANK.behaviour = Behaviour.PAY;
		BANK.decisions.remove(id.toString());
		db.sql("UPDATE payouts SET first_attempt_at = now() - interval '24 hours' WHERE id = ?").param(id).update();

		attemptNow();
		attemptNow();

		assertThat(BANK.count("POST", id)).as("sent once, long ago").isEqualTo(1);
		assertThat(BANK.count("GET", id)).as("still asked, the bank may find it").isEqualTo(2);
		assertThat(state(id)).isEqualTo("SUBMITTED");
		assertThat(balance(Ledger.IN_TRANSIT)).isEqualTo(30_000);
		assertThat(needsPerson(id)).isTrue();

		BANK.decisions.put(id.toString(), "PAID");
		attemptNow();
		assertThat(state(id)).isEqualTo("PAID");
		assertThat(needsPerson(id)).isFalse();
	}

	/** Its age does not matter: before the first attempt the bank cannot know the key. */
	@Test
	void anOldPayoutThatWasNeverSentIsStillPaid() {
		UUID id = id(payout("k1", 30_000));
		db.sql("UPDATE payouts SET created_at = now() - interval '30 days' WHERE id = ?").param(id).update();
		attempt();
		assertThat(state(id)).isEqualTo("PAID");
	}

	@ParameterizedTest
	@CsvSource({ "REFUSE_THE_REQUEST, the bank refused the request with 422", "PAYMENTS_NOT_FOUND, the bank refused the request with 404" })
	void aRequestThatTheBankCallsWrongNeedsAPersonAndKeepsTheMoneySetAside(Behaviour behaviour, String problem) {
		BANK.behaviour = behaviour;
		UUID id = id(payout("k1", 30_000));

		attempt();

		assertThat(state(id)).isEqualTo("SUBMITTED");
		assertThat(get("/payouts/" + id, siti).text("lastProblem")).isEqualTo(problem);
		assertThat(needsPerson(id)).isTrue();
		assertThat(balance(Ledger.IN_TRANSIT)).isEqualTo(30_000);
		assertThat(secondsUntilNextAttempt(id)).as("it waits before it tries again").isBetween(1L, 2L);

		BANK.behaviour = Behaviour.OFFLINE;
		attemptNow();
		assertThat(needsPerson(id)).as("silence is another problem").isFalse();
	}

	@Test
	void oneSlowAnswerDoesNotHoldUpOtherPayouts() {
		BANK.slowAccount = "9999999999";
		BANK.answerDelayMillis = 900;
		UUID slow = id(post("/payouts", siti, "slow", body(1_000).replace("1234567890", BANK.slowAccount)));
		for (int i = 0; i < 25; i++) {
			payout("k" + i, 1_000);
		}

		CompletableFuture.runAsync(worker::run);

		await().atMost(Duration.ofSeconds(5)).until(() -> count("SELECT count(*) FROM payouts p JOIN transfers t ON t.id = p.id "
				+ "WHERE t.requested_by = ? AND state = 'PAID'", siti.id()) >= 25);
		assertThat(state(slow)).as("the slow one is still waiting").isEqualTo("SUBMITTED");
		worker.finishRunning();
		assertThat(state(slow)).isEqualTo("PAID");
	}

	@Test
	void aCrashAfterTheClaimIsPickedUpWhenTheClaimRunsOut() {
		UUID id = id(payout("k1", 30_000));
		// This worker "crashes": it takes the payout and does nothing.
		assertThat(payouts.claim(10)).extracting(PayoutService.Claim::id).containsExactly(id);

		assertThat(attempt()).as("the claim still protects it").isZero();
		letTheClaimRunOut(id);
		attempt();

		assertThat(state(id)).isEqualTo("PAID");
		assertThat(BANK.requests).as("it cannot know how far the other worker got, so it asks first")
				.containsExactly("GET " + id, "POST " + id);
	}

	@Test
	void aCrashBetweenThePaymentAndTheBookingIsPickedUp() {
		UUID id = id(payout("k1", 30_000));
		db.sql("ALTER TABLE outbox RENAME TO outbox_broken").update();
		try {
			attempt();
		}
		finally {
			db.sql("ALTER TABLE outbox_broken RENAME TO outbox").update();
		}
		assertThat(BANK.decisions).containsEntry(id.toString(), "PAID");
		assertThat(state(id)).as("the booking was rolled back as a whole").isEqualTo("SUBMITTED");
		assertThat(balance(Ledger.IN_TRANSIT)).isEqualTo(30_000);

		letTheClaimRunOut(id);
		attempt();

		assertThat(state(id)).isEqualTo("PAID");
		assertThat(BANK.count("POST", id)).isEqualTo(1);
	}

	@Test
	void severalWorkersAtOnceSendEachPayoutOnce() throws Exception {
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < 40; i++) {
			ids.add(id(payout("k" + i, 1_000)));
		}
		BANK.answerDelayMillis = 100;

		// A worker keeps nothing in memory, so eight threads compete exactly like eight instances.
		List<Integer> handled = atTheSameTime(Collections.nCopies(8, worker::run));
		worker.finishRunning();

		assertThat(handled.stream().mapToInt(Integer::intValue).sum()).isEqualTo(40);
		assertThat(ids).allSatisfy(id -> {
			assertThat(BANK.requests.stream().filter(r -> r.endsWith(id.toString()))).hasSize(1);
			assertThat(state(id)).isEqualTo("PAID");
		});
	}

	@Test
	void aWorkerThatFreezesLongerThanItsClaimCannotFinishThePayoutAgain() throws Exception {
		UUID id = id(payout("k1", 30_000));
		BANK.answerDelayMillis = 700;
		worker.run();
		await().until(() -> BANK.count("POST", id) == 1);
		letTheClaimRunOut(id);

		attempt();

		assertThat(state(id)).isEqualTo("PAID");
		assertThat(count("SELECT count(*) FROM transfers WHERE idempotency_key = ?", "finish-" + id)).isEqualTo(1);

		payouts.tryLater(id, 1, "a late timeout", false);
		payouts.tryLater(id, 2, "a late timeout", false);
		assertThat(count("SELECT count(*) FROM payouts WHERE id = ? AND last_problem IS NULL", id))
				.as("a late timeout does not touch a finished payout").isEqualTo(1);
	}

	@Test
	void aWorkerThatLostItsClaimDoesNotEndTheClaimOfTheNextOne() throws Exception {
		UUID id = id(payout("k1", 30_000));
		int first = claimOf(id).attempt();
		letTheClaimRunOut(id);
		int second = claimOf(id).attempt();

		payouts.tryLater(id, first, "a late timeout", true);
		assertThat(count("SELECT count(*) FROM payouts WHERE id = ? AND claimed_until > now() AND NOT needs_person", id))
				.as("the second worker is still talking to the bank").isEqualTo(1);
		payouts.tryLater(id, second, "a timeout", false);
		assertThat(count("SELECT count(*) FROM payouts WHERE id = ? AND claimed_until IS NULL", id)).isEqualTo(1);
	}

	@Test
	void aPayoutIsPaidOrReturnedButNeverBoth() throws Exception {
		UUID id = id(payout("k1", 30_000));
		payouts.claim(10);

		List<Boolean> booked = atTheSameTime(List.<Callable<Boolean>>of(
				() -> payouts.finish(id, true, null), () -> payouts.finish(id, false, "x"),
				() -> payouts.finish(id, true, null), () -> payouts.finish(id, false, "x")));

		assertThat(booked).containsOnlyOnce(true);
		assertThat(balance(Ledger.IN_TRANSIT)).isZero();
		BANK.decisions.put(id.toString(), state(id).equals("PAID") ? "PAID" : "REJECTED");

		// The database refuses it as well, without any Java code.
		assertThatThrownBy(() -> db.sql("""
				INSERT INTO transfers (id, requested_by, idempotency_key, from_account_id, to_account_id, amount, description, status, kind)
				VALUES (gen_random_uuid(), ?, ?, ?, ?, 30000, 'again', 'COMPLETED', 'PAYOUT')""")
				.params(Ledger.SYSTEM, "finish-" + id, Ledger.IN_TRANSIT, account).update())
				.isInstanceOf(DataAccessException.class).hasMessageContaining("one_transfer_per_key");
	}

	@Test
	void whileTheBankHangsNoLockAndNoTransactionIsHeld() throws Exception {
		UUID id = id(payout("k1", 30_000));
		BANK.answerDelayMillis = 800;
		worker.run();
		await().until(() -> BANK.count("POST", id) == 1);

		assertThat(count("SELECT count(*) FROM pg_stat_activity WHERE state LIKE 'idle in transaction%'")).isZero();
		assertThat(count("SELECT count(*) FROM (SELECT id FROM payouts WHERE id = ? FOR UPDATE NOWAIT) free", id)).isEqualTo(1);
		assertThat(transfer(siti, "k2", account, newAccount(newCustomer(), 0), 1_000).status()).isEqualTo(201);
		assertThat(state(id)).as("the bank is still thinking").isEqualTo("SUBMITTED");

		worker.finishRunning();
		assertThat(state(id)).isEqualTo("PAID");
	}

	@Test
	void retriesSlowDownAndNeverStop() {
		BANK.behaviour = Behaviour.OFFLINE;
		UUID id = id(payout("k1", 30_000));

		attempt();
		assertThat(secondsUntilNextAttempt(id)).isBetween(1L, 2L);
		attemptNow();
		assertThat(secondsUntilNextAttempt(id)).isBetween(3L, 4L);

		db.sql("UPDATE payouts SET attempts = 5000 WHERE id = ?").param(id).update();
		attemptNow();
		assertThat(secondsUntilNextAttempt(id)).isBetween(50L, 60L);
		assertThat(state(id)).isEqualTo("SUBMITTED");
	}

	@Test
	void theSameRequestTwiceIsOnePayout() throws Exception {
		List<Response> responses = atTheSameTime(Collections.nCopies(10, () -> payout("k1", 30_000)));

		assertThat(responses).allSatisfy(r -> assertThat(r.status()).isEqualTo(202));
		assertThat(responses.stream().map(r -> r.text("id")).distinct()).hasSize(1);
		assertThat(balance(account)).isEqualTo(70_000);
		assertThat(payout("k1", 30_001).text("code")).isEqualTo("idempotency_key_reused");
		assertThat(post("/payouts", siti, "k1", body(30_000).replace("1234567890", "1234567891")).text("code"))
				.as("another destination").isEqualTo("idempotency_key_reused");
	}

	@Test
	void aPayoutThatTheBalanceDoesNotCoverIsDeclinedAlsoOnARetry() {
		assertThat(payout("k1", 100_001).text("code")).isEqualTo("insufficient_funds");
		assertThat(payout("k1", 100_001).text("code")).isEqualTo("insufficient_funds");
		assertThat(balance(account)).isEqualTo(100_000);
		assertThat(attempt()).isZero();
	}

	@Test
	void customersSeeAndUseOnlyTheirOwn() {
		UUID id = id(payout("k1", 30_000));
		Customer budi = newCustomer();

		assertThat(get("/payouts/" + id, budi).status()).isEqualTo(404);
		assertThat(post("/payouts", budi, "k1", body(1_000)).status()).isEqualTo(403);
	}

	@Test
	void aReturnedPayoutCannotBeRefunded() {
		BANK.behaviour = Behaviour.REJECT;
		UUID id = id(payout("k1", 30_000));
		attempt();

		UUID returned = db.sql("SELECT finish_transfer_id FROM payouts WHERE id = ?").param(id).query(UUID.class).single();
		assertThat(post("/transfers/" + returned + "/refunds", siti, "r1", "{\"amount\":1000}").text("code"))
				.isEqualTo("not_refundable");
	}

	@ParameterizedTest
	@ValueSource(strings = { "\"bankCode\":\"bca\"", "\"bankCode\":\"\"", "\"accountNumber\":\"12-34567890\"",
			"\"accountNumber\":\"1\"", "\"amount\":0", "\"amount\":10.5" })
	void badInputIsRefused(String wrong) {
		String field = wrong.substring(0, wrong.indexOf(':'));
		String body = body(1_000).replaceFirst(field + ":(\"[^\"]*\"|\\d+)", wrong);
		assertThat(post("/payouts", siti, "k1", body).status()).as(body).isEqualTo(400);
	}

	private Response payout(String key, long amount) {
		return post("/payouts", siti, key, body(amount));
	}

	private String body(long amount) {
		return "{\"fromAccountId\":\"%s\",\"bankCode\":\"BCA\",\"accountNumber\":\"1234567890\",\"amount\":%d}"
				.formatted(account, amount);
	}

	private static UUID id(Response response) {
		return UUID.fromString(response.text("id"));
	}

	private String state(UUID id) {
		return db.sql("SELECT state FROM payouts WHERE id = ?").param(id).query(String.class).single();
	}

	private int attempt() {
		int started = worker.run();
		worker.finishRunning();
		return started;
	}

	private void attemptNow() {
		db.sql("UPDATE payouts SET next_attempt_at = now(), claimed_until = NULL WHERE state IN ('RESERVED', 'SUBMITTED')").update();
		attempt();
	}

	private boolean needsPerson(UUID id) {
		return db.sql("SELECT needs_person FROM payouts WHERE id = ?").param(id).query(Boolean.class).single();
	}

	private PayoutService.Claim claimOf(UUID id) {
		return payouts.claim(10).stream().filter(claim -> claim.id().equals(id)).findFirst().orElseThrow();
	}

	private void letTheClaimRunOut(UUID id) {
		db.sql("UPDATE payouts SET claimed_until = now() - interval '1 second' WHERE id = ?").param(id).update();
	}

	private long secondsUntilNextAttempt(UUID id) {
		return count("SELECT ceil(extract(epoch FROM next_attempt_at - now()))::bigint FROM payouts WHERE id = ?", id);
	}

	private void assertBalanced() {
		Response report = get("/reconciliation", newCustomer(true));
		assertThat(report.body().path("balanced").asBoolean()).as(report.raw().body()).isTrue();
	}
}
