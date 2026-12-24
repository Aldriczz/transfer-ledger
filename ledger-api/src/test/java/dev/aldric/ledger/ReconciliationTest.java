package dev.aldric.ledger;

import java.util.UUID;

import dev.aldric.ledger.payout.PayoutService;
import dev.aldric.ledger.transfer.Ledger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** Each test damages the books and repairs them, because all test classes share one database. */
class ReconciliationTest extends LedgerTest {

	@Autowired
	PayoutService payouts;

	Customer siti;
	UUID account;
	UUID other;

	@BeforeEach
	@AfterEach
	void theBooksAreInOrder() {
		assertThat(report().path("balanced").asBoolean()).as(report().toString()).isTrue();
	}

	@BeforeEach
	void twoAccounts() {
		siti = newCustomer();
		account = newAccount(siti, 100_000);
		other = newAccount(newCustomer(), 5_000);
	}

	@Test
	void reportsABalanceThatDoesNotMatchItsPostings() {
		db.sql("UPDATE accounts SET balance = balance + 7 WHERE id = ?").param(account).update();
		JsonNode report = report();
		db.sql("UPDATE accounts SET balance = balance - 7 WHERE id = ?").param(account).update();

		assertThat(report.path("balanced").asBoolean()).isFalse();
		assertThat(report.path("wrongBalances").get(0).path("accountId").asString()).isEqualTo(account.toString());
		assertThat(report.path("wrongBalances").get(0).path("balance").asLong()).isEqualTo(100_007);
		assertThat(report.path("wrongBalances").get(0).path("postingsTotal").asLong()).isEqualTo(100_000);
	}

	@Test
	void reportsATransferWhosePostingsDoNotSumToZero() {
		UUID transfer = UUID.fromString(transfer(siti, "k1", account, newAccount(siti, 0), 500).text("id"));

		db.sql("INSERT INTO postings (transfer_id, account_id, amount) VALUES (?, ?, 9)").params(transfer, other).update();
		JsonNode report = report();
		withoutTheAppendOnlyRule(() -> db.sql("DELETE FROM postings WHERE transfer_id = ? AND account_id = ?")
				.params(transfer, other).update());

		assertThat(report.path("balanced").asBoolean()).isFalse();
		assertThat(report.path("postingsTotal").asLong()).isEqualTo(9);
		assertThat(report.path("wrongTransfers").get(0).asString()).isEqualTo(transfer.toString());
	}

	/** Sums to zero and matches the balances, so only a comparison with the transfer itself finds it. */
	@Test
	void reportsPostingsThatDoNotBelongToTheAmountOfTheTransfer() {
		UUID transfer = insertTransfer("TRANSFER", null, account, other, 50_000, 1);
		JsonNode report = report();
		remove(transfer, account, other, 1);

		assertThat(report.path("balanced").asBoolean()).isFalse();
		assertThat(report.path("wrongTransfers").get(0).asString()).isEqualTo(transfer.toString());
		assertThat(report.path("wrongTransfers")).hasSize(1);
	}

	@Test
	void reportsAPayoutWhoseMoneyWentToTheWrongPlace() {
		UUID id = UUID.fromString(post("/payouts", siti, "k1", """
				{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":30000}""".formatted(account)).text("id"));
		payouts.claim(100);
		payouts.finish(id, true, null);
		BANK.decisions.put(id.toString(), "PAID");

		db.sql("UPDATE payouts SET state = 'FAILED' WHERE id = ?").param(id).update();
		JsonNode report = report();
		db.sql("UPDATE payouts SET state = 'PAID' WHERE id = ?").param(id).update();

		assertThat(report.path("balanced").asBoolean()).isFalse();
		assertThat(report.path("wrongPayouts").get(0).asString()).isEqualTo(id.toString());
		assertThat(report.path("paidOut").asLong() - report.path("paidPayouts").asLong()).isEqualTo(30_000);
	}

	@Test
	void reportsRefundsThatDoNotFitTheirPayment() {
		UUID payment = UUID.fromString(transfer(siti, "k1", account, other, 1_000).text("id"));

		UUID tooMuch = insertTransfer("REFUND", payment, other, account, 900, 900);
		UUID andMore = insertTransfer("REFUND", payment, other, account, 101, 101);
		JsonNode overRefunded = report();
		remove(andMore, other, account, 101);
		remove(tooMuch, other, account, 900);

		UUID stranger = newAccount(newCustomer(), 5_000);
		UUID elsewhere = insertTransfer("REFUND", payment, stranger, account, 100, 100);
		JsonNode wrongAccount = report();
		remove(elsewhere, stranger, account, 100);

		assertThat(overRefunded.path("balanced").asBoolean()).isFalse();
		assertThat(overRefunded.path("wronglyRefunded").get(0).asString()).isEqualTo(payment.toString());
		assertThat(wrongAccount.path("balanced").asBoolean()).isFalse();
		assertThat(wrongAccount.path("wronglyRefunded").get(0).asString()).isEqualTo(payment.toString());
	}

	@Test
	void onlyAnOperatorMayAsk() {
		Response response = get("/reconciliation", newCustomer());
		assertThat(response.status()).isEqualTo(403);
		assertThat(response.text("code")).isEqualTo("forbidden");
	}

	private JsonNode report() {
		return get("/reconciliation", newCustomer(true)).body();
	}

	/** What a mistake in the code could write: the balances follow the postings, but the amounts may differ. */
	private UUID insertTransfer(String kind, UUID refundOf, UUID from, UUID to, long amount, long posted) {
		UUID id = UUID.randomUUID();
		db.sql("""
				INSERT INTO transfers (id, requested_by, idempotency_key, from_account_id, to_account_id, amount, description, status, kind, refund_of)
				VALUES (?, ?, ?, ?, ?, ?, 'a mistake', 'COMPLETED', ?, ?::uuid)""")
				.params(id, siti.id(), id.toString(), from, to, amount, kind, refundOf == null ? null : refundOf.toString()).update();
		db.sql("INSERT INTO postings (transfer_id, account_id, amount) VALUES (?, ?, ?), (?, ?, ?)")
				.params(id, from, -posted, id, to, posted).update();
		addToBalances(from, to, posted);
		return id;
	}

	private void remove(UUID transfer, UUID from, UUID to, long posted) {
		addToBalances(from, to, -posted);
		withoutTheAppendOnlyRule(() -> {
			db.sql("DELETE FROM postings WHERE transfer_id = ?").param(transfer).update();
			db.sql("DELETE FROM transfers WHERE id = ?").param(transfer).update();
		});
	}

	private void addToBalances(UUID from, UUID to, long amount) {
		db.sql("UPDATE accounts SET balance = balance - ? WHERE id = ?").params(amount, from).update();
		db.sql("UPDATE accounts SET balance = balance + ? WHERE id = ?").params(amount, to).update();
	}

	private void withoutTheAppendOnlyRule(Runnable repair) {
		transaction.executeWithoutResult(tx -> {
			db.sql("ALTER TABLE postings DISABLE TRIGGER USER").update();
			db.sql("ALTER TABLE transfers DISABLE TRIGGER USER").update();
			repair.run();
			db.sql("ALTER TABLE postings ENABLE TRIGGER USER").update();
			db.sql("ALTER TABLE transfers ENABLE TRIGGER USER").update();
		});
	}
}
