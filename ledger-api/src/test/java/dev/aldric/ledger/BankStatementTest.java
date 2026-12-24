package dev.aldric.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.aldric.ledger.BankStub.Behaviour;
import dev.aldric.ledger.payout.PayoutWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** Lines cannot be deleted again, so each test only looks at the differences of its own payouts. */
@Timeout(60)
@TestMethodOrder(OrderAnnotation.class)
class BankStatementTest extends LedgerTest {

	@Autowired
	PayoutWorker worker;

	Customer siti;
	Customer operator;
	UUID account;

	@BeforeEach
	void aCustomerWithMoney() {
		BANK.reset();
		siti = newCustomer();
		operator = newCustomer(true);
		account = newAccount(siti, 100_000);
	}

	@AfterEach
	void finishWhatIsOpen() {
		BANK.reset();
		BANK.pretendedLast = null;
		db.sql("UPDATE payouts SET next_attempt_at = now(), claimed_until = NULL WHERE state IN ('RESERVED', 'SUBMITTED')").update();
		worker.run();
		worker.finishRunning();
		assertThat(get("/reconciliation", operator).body().path("balanced").asBoolean()).isTrue();
	}

	/** The only test that needs a statement without any difference, so it comes first. */
	@Test
	@Order(1)
	void whenEveryLineFitsBothSidesAgree() {
		assertThat(get("/operations/bank-statement", operator).body().path("agrees").asBoolean())
				.as("before it was read, nobody knows").isFalse();
		for (int i = 0; i < 5; i++) {
			BANK.addToStatement(paidPayout(1_000), 1_000);
		}
		JsonNode report = read();
		assertThat(report.path("agrees").asBoolean()).as(report.toString()).isTrue();
		assertThat(report.path("lines").asLong()).as("more than one page").isEqualTo(5);
		assertThat(report.path("total").asLong()).isEqualTo(5_000);
		assertThat(read().path("lines").asLong()).as("reading it again adds nothing").isEqualTo(5);
	}

	@Test
	void differencesAreNamedOneByOne() {
		UUID fine = paidPayout(1_000);
		UUID twice = paidPayout(2_000);
		UUID wrongAmount = paidPayout(3_000);
		BANK.behaviour = Behaviour.REJECT;
		UUID failedHere = paidPayout(4_000);
		BANK.addToStatement(fine, 1_000);
		BANK.addToStatement(twice, 2_000);
		BANK.addToStatement(twice, 2_000);
		BANK.addToStatement(wrongAmount, 3_001);
		BANK.addToStatement(failedHere, 4_000);
		BANK.addToStatement("rent for " + fine, 5_000);

		JsonNode report = read();
		assertThat(report.path("agrees").asBoolean()).isFalse();
		assertThat(difference(report, fine)).isNull();
		assertThat(difference(report, twice)).isEqualTo("PAID_TWICE 4000 2000");
		assertThat(difference(report, wrongAmount)).isEqualTo("WRONG_AMOUNT 3001 3000");
		assertThat(difference(report, failedHere)).isEqualTo("NOT_PAID_HERE 4000 null");
		assertThat(difference(report, "rent for " + fine)).isEqualTo("UNKNOWN_PAYMENT 5000 null");
		assertThat(get("/actuator/prometheus", null).raw().body()).containsPattern("ledger_bank_statement_differences [1-9]");
	}

	@Test
	void aPaymentMayBeMissingOnTheStatementForAWhileButNotForEver() {
		UUID payout = paidPayout(1_000);
		assertThat(difference(read(), payout)).isNull();
		db.sql("UPDATE payouts SET updated_at = now() - interval '2 hours' WHERE id = ?").param(payout).update();
		assertThat(difference(read(), payout)).isEqualTo("MISSING_AT_BANK null 1000");
		BANK.addToStatement(payout, 1_000);
		assertThat(difference(read(), payout)).isNull();
	}

	/** The bank has forgotten the key, so asking for it can never help. The statement can. */
	@Test
	void aLineFinishesAPayoutThatNobodyCouldFinish() {
		BANK.behaviour = Behaviour.OFFLINE;
		UUID payout = paidPayout(1_000);
		UUID other = paidPayout(1_000);
		BANK.reset();
		BANK.addToStatement(payout, 1_000);
		BANK.addToStatement(other, 999);
		read();
		assertThat(state(payout)).isEqualTo("PAID");
		assertThat(state(other)).as("another amount is no answer").isEqualTo("SUBMITTED");
		assertThat(BANK.requests).as("without any question").isEmpty();
		BANK.decisions.put(payout.toString(), "PAID");
	}

	@Test
	void aLineIsALateAnswerForAPayoutThatPeopleDecided() {
		BANK.behaviour = Behaviour.REFUSE_THE_REQUEST;
		UUID payout = paidPayout(1_000);
		long proposal = post("/operations/payouts/" + payout + "/proposals", operator, null,
				"{\"outcome\":\"FAILED\",\"reason\":\"case 1\"}").body().path("id").asLong();
		assertThat(post("/operations/proposals/" + proposal + "/review", newCustomer(true), null, "{\"approve\":true}").status())
				.isEqualTo(204);
		BANK.addToStatement(payout, 1_000);
		JsonNode report = read();
		assertThat(difference(report, payout)).isNull();
		assertThat(state(payout)).isEqualTo("PAID");
		BANK.decisions.put(payout.toString(), "PAID");
	}

	@Test
	void aBankThatDoesNotAnswerOrStartsAgainIsNotAgreement() {
		read();
		BANK.behaviour = Behaviour.OFFLINE;
		assertThat(post("/operations/bank-statement/read", operator, null, "").text("code")).isEqualTo("bank_unreachable");

		BANK.reset();
		BANK.addToStatement(paidPayout(1_000), 1_000);
		read();
		assertThat(get("/actuator/prometheus", null).raw().body()).contains("ledger_bank_statement_restarted 0.0");
		BANK.pretendedLast = 0;
		JsonNode report = read();
		assertThat(report.path("startedAgain").asBoolean()).isTrue();
		assertThat(report.path("agrees").asBoolean()).isFalse();

		BANK.pretendedLast = 1_000_000;
		assertThat(read().path("startedAgain").asBoolean()).as("the numbers have passed ours, and lines may be missing").isTrue();
		assertThat(get("/actuator/prometheus", null).raw().body()).contains("ledger_bank_statement_restarted 1.0");

		assertThat(post("/operations/bank-statement/clear-restart", operator, null, "").body().path("startedAgain").asBoolean()).isFalse();
		assertThat(read().path("startedAgain").asBoolean()).isFalse();
		BANK.pretendedLast = 0;
		assertThat(read().path("startedAgain").asBoolean()).as("it is not over").isTrue();
		post("/operations/bank-statement/clear-restart", operator, null, "");
	}

	@Test
	void onlyForOperators() {
		assertThat(get("/operations/bank-statement", siti).status()).isEqualTo(403);
		assertThat(post("/operations/bank-statement/read", siti, null, "").status()).isEqualTo(403);
		assertThat(post("/operations/bank-statement/clear-restart", siti, null, "").status()).isEqualTo(403);
	}

	private JsonNode read() {
		Response response = post("/operations/bank-statement/read", operator, null, "");
		assertThat(response.status()).as(response.raw().body()).isEqualTo(200);
		return response.body();
	}

	/** Paid, unless the bank misbehaves. */
	private UUID paidPayout(long amount) {
		UUID id = UUID.fromString(post("/payouts", siti, UUID.randomUUID().toString(), """
				{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":%d}""".formatted(account, amount)).text("id"));
		worker.run();
		worker.finishRunning();
		return id;
	}

	private String state(UUID payout) {
		return db.sql("SELECT state FROM payouts WHERE id = ?").param(payout).query(String.class).single();
	}

	private static String difference(JsonNode report, Object key) {
		List<String> found = new ArrayList<>();
		report.path("differences").forEach(d -> {
			if (d.path("key").asString().equals(key.toString())) {
				found.add(d.path("kind").asString() + " " + d.path("bankAmount") + " " + d.path("booksAmount"));
			}
		});
		assertThat(found).hasSizeLessThanOrEqualTo(1);
		return found.isEmpty() ? null : found.getFirst();
	}
}
