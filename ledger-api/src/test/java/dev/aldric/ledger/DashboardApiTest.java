package dev.aldric.ledger;

import java.util.UUID;

import dev.aldric.ledger.BankStub.Behaviour;
import dev.aldric.ledger.payout.PayoutWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

class DashboardApiTest extends LedgerTest {

	@Autowired
	PayoutWorker worker;

	@AfterEach
	void finishOpenPayouts() {
		BANK.reset();
		db.sql("UPDATE payouts SET next_attempt_at = now() WHERE state IN ('RESERVED', 'SUBMITTED')").update();
		worker.run();
		worker.finishRunning();
	}

	@Test
	void aPayoutThatStaysOpenBecomesVisibleAndCanBeCheckedAgain() {
		Customer operator = newCustomer(true);
		Customer siti = newCustomer();
		UUID account = newAccount(siti, 100_000);
		BANK.behaviour = Behaviour.OFFLINE;
		String id = post("/payouts", siti, "k1", """
				{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":30000}""".formatted(account)).text("id");
		worker.run();
		worker.finishRunning();
		assertThat(overview(operator).path("openPayouts").path("stuck").asLong()).as("too early to worry").isZero();

		db.sql("UPDATE payouts SET created_at = created_at - interval '2 minutes' WHERE id = ?::uuid").param(id).update();

		JsonNode overview = overview(operator);
		JsonNode stuck = overview.path("stuckPayouts").get(0);
		assertThat(stuck.path("id").asString()).isEqualTo(id);
		assertThat(stuck.path("lastProblem").asString()).isEqualTo("the bank answered 503");
		assertThat(stuck.path("accountEnd").asString()).as("not the whole number").isEqualTo("7890");
		assertThat(overview.path("money").path("inTransit").asLong()).isEqualTo(30_000);
		assertThat(get("/actuator/prometheus", null).raw().body()).contains("ledger_payouts_stuck 1.0");

		BANK.behaviour = Behaviour.PAY;
		assertThat(worker.run()).as("the next attempt is not due yet").isZero();
		assertThat(post("/operations/payouts/" + id + "/check", operator, null, "").status()).isEqualTo(202);
		assertThat(worker.run()).isEqualTo(1);
		worker.finishRunning();
		assertThat(overview(operator).path("openPayouts").path("stuck").asLong()).isZero();
		assertThat(post("/operations/payouts/" + id + "/check", operator, null, "").status()).as("already final").isEqualTo(404);
	}

	@Test
	void aPayoutThatTheBankCallsWrongIsVisibleAtOnceAsAProblemOfItsOwn() {
		Customer operator = newCustomer(true);
		Customer siti = newCustomer();
		UUID account = newAccount(siti, 100_000);
		BANK.behaviour = Behaviour.REFUSE_THE_REQUEST;
		String id = post("/payouts", siti, "k1", """
				{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":30000}""".formatted(account)).text("id");
		worker.run();
		worker.finishRunning();

		JsonNode overview = overview(operator);
		assertThat(overview.path("openPayouts").path("needPerson").asLong()).isEqualTo(1);
		assertThat(overview.path("stuckPayouts").get(0).path("id").asString()).isEqualTo(id);
		assertThat(overview.path("stuckPayouts").get(0).path("needsPerson").asBoolean()).isTrue();
	}

	@Test
	void theMoneyOnThePageAddsUp() {
		Customer siti = newCustomer();
		newAccount(siti, 100_000);
		JsonNode money = overview(newCustomer(true)).path("money");

		assertThat(money.path("cameIn").asLong()).isPositive();
		// Other tests leave money here that a customer got twice.
		assertThat(money.path("cameIn").asLong() + money.path("missing").asLong()).isEqualTo(money.path("withCustomers").asLong()
				+ money.path("inTransit").asLong() + money.path("paidOut").asLong());
	}

	@Test
	void onlyOperatorsGetTheDataAndThePageItselfHoldsNone() {
		Customer siti = newCustomer();
		for (String path : new String[] { "/operations/overview", "/operations/bank" }) {
			assertThat(get(path, siti).status()).as(path).isEqualTo(403);
			assertThat(get(path, null).status()).as(path).isEqualTo(401);
		}
		assertThat(post("/operations/payouts/" + UUID.randomUUID() + "/check", siti, null, "").status()).isEqualTo(403);
	}

	@Test
	void theBankCannotBeBrokenOutsideTheDemo() {
		Customer operator = newCustomer(true);
		assertThat(get("/operations/bank/fault", operator).status()).isEqualTo(404);
		assertThat(overview(operator).path("demo").asBoolean()).isFalse();
	}

	@Test
	void aBankThatDoesNotAnswerIsReportedAsSuch() {
		// The stub has no /summary, so this is an error from the point of view of the ledger.
		JsonNode bank = get("/operations/bank", newCustomer(true)).body();
		assertThat(bank.path("answering").asBoolean()).isFalse();
		assertThat(bank.path("paidTotal").isNull()).isTrue();
	}

	private JsonNode overview(Customer operator) {
		Response response = get("/operations/overview", operator);
		assertThat(response.status()).as(response.raw().body()).isEqualTo(200);
		return response.body();
	}
}
