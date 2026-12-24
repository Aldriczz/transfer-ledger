package dev.aldric.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import dev.aldric.ledger.transfer.Ledger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Siti pays 60,000 to the shop. Then the shop gives money back. */
class RefundTest extends LedgerTest {

	Customer siti;
	Customer shop;
	UUID sitisAccount;
	UUID shopsAccount;
	UUID payment;

	@BeforeEach
	void aPayment() {
		siti = newCustomer();
		shop = newCustomer();
		sitisAccount = newAccount(siti, 100_000);
		shopsAccount = newAccount(shop, 500_000);
		payment = UUID.fromString(transfer(siti, "pay", sitisAccount, shopsAccount, 60_000).text("id"));
	}

	@Test
	void aRefundMovesTheMoneyBackAndLeavesThePaymentAlone() {
		Response refund = refund(shop, "r1", payment, 60_000);

		assertThat(refund.status()).isEqualTo(201);
		assertThat(refund.text("kind")).isEqualTo("REFUND");
		assertThat(refund.text("refundOf")).isEqualTo(payment.toString());
		assertThat(balance(sitisAccount)).isEqualTo(100_000);
		assertThat(balance(shopsAccount)).isEqualTo(500_000);
		assertThat(count("SELECT count(*) FROM postings WHERE transfer_id = ?", payment)).isEqualTo(2);
		assertThat(count("SELECT count(*) FROM postings WHERE transfer_id = ?", UUID.fromString(refund.text("id"))))
				.isEqualTo(2);
		assertThat(count("SELECT count(*) FROM outbox WHERE transfer_id = ?", UUID.fromString(refund.text("id"))))
				.as("the statement hears about it").isEqualTo(1);
	}

	@Test
	void partialRefundsAreAllowedUntilThePaymentIsUsedUp() {
		assertThat(refund(shop, "r1", payment, 40_000).status()).isEqualTo(201);

		Response tooMuch = refund(shop, "r2", payment, 20_001);
		assertThat(tooMuch.status()).isEqualTo(422);
		assertThat(tooMuch.text("code")).isEqualTo("refund_exceeds_payment");
		assertThat(tooMuch.text("detail")).contains("20000");

		assertThat(refund(shop, "r3", payment, 20_000).status()).isEqualTo(201);
		assertThat(refund(shop, "r4", payment, 1).status()).isEqualTo(422);
		assertThat(balance(sitisAccount)).isEqualTo(100_000);
	}

	@Test
	void racingRefundsNeverExceedThePayment() throws Exception {
		List<Callable<Response>> calls = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			String key = "r" + i;
			calls.add(() -> refund(shop, key, payment, 25_000));
		}
		List<Response> responses = atTheSameTime(calls);

		assertThat(responses.stream().filter(r -> r.status() == 201)).as("two of 25,000 fit into 60,000").hasSize(2);
		assertThat(responses.stream().filter(r -> r.text("code").equals("refund_exceeds_payment"))).hasSize(18);
		assertThat(balance(sitisAccount)).isEqualTo(90_000);
		assertThat(balance(shopsAccount)).isEqualTo(510_000);
	}

	@Test
	void theSameRefundTwiceHappensOnceAlsoWhenNothingIsLeftToRefund() {
		Response first = refund(shop, "r1", payment, 60_000);
		Response second = refund(shop, "r1", payment, 60_000);

		assertThat(second.status()).isEqualTo(201);
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(balance(sitisAccount)).isEqualTo(100_000);

		UUID other = UUID.fromString(transfer(siti, "pay2", sitisAccount, shopsAccount, 60_000).text("id"));
		assertThat(refund(shop, "r1", other, 60_000).text("code")).isEqualTo("idempotency_key_reused");
	}

	@Test
	void onlyTheReceiverOfThePaymentCanRefundIt() {
		assertThat(refund(siti, "r1", payment, 1_000).status()).isEqualTo(403);
		assertThat(refund(newCustomer(), "r1", payment, 1_000).status()).isEqualTo(403);
		assertThat(refund(shop, "r1", UUID.randomUUID(), 1_000).status()).isEqualTo(404);
		assertThat(refund(shop, "r1", payment, 0).status()).isEqualTo(400);
		assertThat(balance(sitisAccount)).isEqualTo(40_000);
	}

	@Test
	void aRefundOrADeclinedPaymentCannotBeRefunded() {
		UUID refund = UUID.fromString(refund(shop, "r1", payment, 1_000).text("id"));
		assertThat(refund(siti, "r2", refund, 1_000).text("code")).isEqualTo("not_refundable");

		assertThat(transfer(siti, "too-much", sitisAccount, shopsAccount, 999_999).status()).isEqualTo(422);
		UUID declined = db.sql("SELECT id FROM transfers WHERE requested_by = ? AND idempotency_key = 'too-much'")
				.param(siti.id()).query(UUID.class).single();
		assertThat(refund(shop, "r3", declined, 1_000).text("code")).isEqualTo("not_refundable");
	}

	@Test
	void aShopWithoutMoneyCannotRefund() {
		transfer(shop, "spend", shopsAccount, newAccount(newCustomer(), 0), 550_000);

		Response response = refund(shop, "r1", payment, 60_000);
		assertThat(response.text("code")).isEqualTo("insufficient_funds");
		assertThat(balance(shopsAccount)).isEqualTo(10_000);
	}

	@Test
	void customersCannotSendMoneyToTheAccountsOfTheLedgerItself() {
		assertThat(transfer(siti, "x1", sitisAccount, Ledger.IN_TRANSIT, 1_000).text("code")).isEqualTo("account_not_found");
		assertThat(transfer(siti, "x2", sitisAccount, Ledger.PAID_OUT, 1_000).text("code")).isEqualTo("account_not_found");
	}

	private Response refund(Customer caller, String key, UUID payment, long amount) {
		return post("/transfers/" + payment + "/refunds", caller, key, "{\"amount\":" + amount + "}");
	}
}
