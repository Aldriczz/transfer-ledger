package dev.aldric.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ConcurrencyTest extends LedgerTest {

	@Test
	void parallelTransfersCannotOverdrawAnAccount() throws Exception {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 200_000);
		UUID to = newAccount(newCustomer(), 0);

		List<Callable<Response>> calls = new ArrayList<>();
		for (int i = 0; i < 50; i++) {
			String key = "k" + i;
			calls.add(() -> transfer(siti, key, from, to, 10_000));
		}
		List<Response> responses = atTheSameTime(calls);

		assertThat(responses.stream().filter(r -> r.status() == 201)).hasSize(20);
		assertThat(responses.stream().filter(r -> r.status() == 422)).hasSize(30);
		assertThat(balance(from)).isZero();
		assertThat(balance(to)).isEqualTo(200_000);
		assertThat(count("SELECT sum(amount) FROM postings WHERE account_id = ?", from)).isZero();
	}

	/** More requests wait for the locked account than there are database connections. */
	@Test
	void oneLockedAccountDoesNotStopOtherCustomers() throws Exception {
		Customer siti = newCustomer();
		UUID locked = newAccount(siti, 100_000);
		UUID to = newAccount(newCustomer(), 0);
		Customer budi = newCustomer();
		UUID other = newAccount(budi, 5_000);

		List<CompletableFuture<Response>> waiting = new ArrayList<>();
		transaction.executeWithoutResult(tx -> {
			db.sql("SELECT 1 FROM accounts WHERE id = ? FOR UPDATE").param(locked).query().singleValue();
			for (int i = 0; i < 12; i++) {
				String key = "k" + i;
				waiting.add(CompletableFuture.supplyAsync(() -> transfer(siti, key, locked, to, 1_000), Thread::startVirtualThread));
			}
			// In this thread, because no other connection is free. Without the first query, PostgreSQL repeats its first answer.
			await().pollInSameThread().until(() -> {
				db.sql("SELECT pg_stat_clear_snapshot()").query().listOfRows();
				return count("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") >= 9;
			});

			assertThat(get("/accounts/" + other, budi).status()).isEqualTo(200);
			assertThat(get("/actuator/health/readiness", null).status()).isEqualTo(200);
			// The lock is still held here, so every request has to give up by itself.
			for (CompletableFuture<Response> request : waiting) {
				Response response = request.orTimeout(20, TimeUnit.SECONDS).join();
				assertThat(response.status()).isEqualTo(503);
				assertThat(response.text("code")).isEqualTo("busy");
			}
		});

		assertThat(transfer(siti, "k0", locked, to, 1_000).status()).as("the same request again").isEqualTo(201);
		assertThat(balance(locked)).isEqualTo(99_000);
	}

	@Test
	void transfersInBothDirectionsDoNotDeadlock() throws Exception {
		Customer siti = newCustomer();
		UUID a = newAccount(siti, 1_000_000);
		UUID b = newAccount(siti, 1_000_000);

		List<Callable<Response>> calls = new ArrayList<>();
		for (int i = 0; i < 100; i++) {
			String key = "k" + i;
			boolean forward = i % 2 == 0;
			calls.add(() -> transfer(siti, key, forward ? a : b, forward ? b : a, 1_000));
		}
		List<Response> responses = atTheSameTime(calls);

		assertThat(responses).allSatisfy(response -> assertThat(response.status()).isEqualTo(201));
		assertThat(balance(a)).isEqualTo(1_000_000);
		assertThat(balance(b)).isEqualTo(1_000_000);
	}

	/** The test above needs an unlucky moment to fail. This one checks the order itself. */
	@Test
	void aTransferHoldsNothingWhileItWaitsForTheAccountWithTheLowerId() throws Exception {
		Customer siti = newCustomer();
		UUID high;
		UUID low;
		do {
			high = newAccount(siti, 10_000);
			low = newAccount(siti, 0);
		}
		while (high.toString().compareTo(low.toString()) < 0);
		UUID from = high;
		UUID to = low;

		CompletableFuture<Response> waiting = transaction.execute(tx -> {
			db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(to).query(UUID.class).single();
			CompletableFuture<Response> transfer = CompletableFuture.supplyAsync(() -> transfer(siti, "k1", from, to, 1_000));
			await().until(() -> count("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") == 1);

			assertThat(db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE SKIP LOCKED").param(from).query(UUID.class).list())
					.as("the other account is still free").hasSize(1);
			return transfer;
		});
		assertThat(waiting.get(10, TimeUnit.SECONDS).status()).isEqualTo(201);
	}
}
