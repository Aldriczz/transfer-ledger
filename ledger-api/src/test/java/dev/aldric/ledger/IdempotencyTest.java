package dev.aldric.ledger;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyTest extends LedgerTest {

	Customer siti;
	UUID from;
	UUID to;

	@BeforeEach
	void accounts() {
		siti = newCustomer();
		from = newAccount(siti, 100_000);
		to = newAccount(newCustomer(), 0);
	}

	@Test
	void sameKeyAndSameBodyReturnsTheFirstResult() {
		Response first = transfer(siti, "k1", from, to, 25_000);
		Response second = transfer(siti, "k1", from, to, 25_000);

		assertThat(first.status()).isEqualTo(201);
		assertThat(second.status()).isEqualTo(201);
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(first.raw().headers().firstValue("Idempotency-Replayed")).hasValue("false");
		assertThat(second.raw().headers().firstValue("Idempotency-Replayed")).hasValue("true");
		assertThat(balance(from)).isEqualTo(75_000);
	}

	@Test
	void sameKeyWithADifferentBodyIsRejected() {
		UUID other = newAccount(siti, 100_000);
		transfer(siti, "k1", from, to, 25_000);

		List<Response> changed = List.of(
				transfer(siti, "k1", from, to, 25_001),
				transfer(siti, "k1", from, other, 25_000),
				transfer(siti, "k1", other, to, 25_000),
				post("/transfers", siti, "k1",
						transferBody(from, to, 25_000).replace("}", ",\"description\":\"rent\"}")));

		assertThat(changed).allSatisfy(response -> {
			assertThat(response.status()).isEqualTo(409);
			assertThat(response.text("code")).isEqualTo("idempotency_key_reused");
		});
		assertThat(balance(from)).isEqualTo(75_000);
		assertThat(balance(to)).isEqualTo(25_000);
	}

	@Test
	void twentyIdenticalRequestsAtOnceCreateOneTransfer() throws Exception {
		List<Response> responses = atTheSameTime(
				Collections.nCopies(20, () -> transfer(siti, "k1", from, to, 1_000)));

		assertThat(responses).allSatisfy(response -> assertThat(response.status()).isEqualTo(201));
		assertThat(responses.stream().map(r -> r.text("id")).distinct()).hasSize(1);
		assertThat(count("SELECT count(*) FROM transfers WHERE requested_by = ?", siti.id())).isEqualTo(1);
		assertThat(balance(from)).isEqualTo(99_000);
	}

	@Test
	void sameKeyWithDifferentAccountsAtOnceCreatesOneTransfer() throws Exception {
		UUID otherFrom = newAccount(siti, 100_000);
		UUID otherTo = newAccount(newCustomer(), 0);

		List<Response> responses = atTheSameTime(List.of(
				() -> transfer(siti, "k1", from, to, 1_000),
				() -> transfer(siti, "k1", otherFrom, otherTo, 1_000)));

		assertThat(responses).extracting(Response::status).containsExactlyInAnyOrder(201, 409);
		assertThat(balance(from) + balance(otherFrom)).isEqualTo(199_000);
	}

	@Test
	void aDeclinedTransferStaysDeclinedForItsKey() {
		assertThat(transfer(siti, "k1", from, to, 100_001).status()).isEqualTo(422);
		newMoneyFor(from);

		assertThat(transfer(siti, "k1", from, to, 100_001).status()).isEqualTo(422);
		assertThat(transfer(siti, "k2", from, to, 100_001).status()).isEqualTo(201);
	}

	@Test
	void twoCustomersMayUseTheSameKey() {
		Customer budi = newCustomer();
		UUID budisAccount = newAccount(budi, 5_000);

		assertThat(transfer(siti, "k1", from, to, 1_000).status()).isEqualTo(201);
		assertThat(transfer(budi, "k1", budisAccount, to, 1_000).status()).isEqualTo(201);
		assertThat(balance(to)).isEqualTo(2_000);
	}

	private void newMoneyFor(UUID account) {
		UUID rich = newAccount(siti, 50_000);
		assertThat(transfer(siti, "top-up", rich, account, 50_000).status()).isEqualTo(201);
	}
}
