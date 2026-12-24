package dev.aldric.ledger;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Kafka is not running in this test. The service must still report that it is ready. */
class OperationsTest extends LedgerTest {

	@Autowired
	ConfigurableApplicationContext service;

	@Test
	void isAliveAndReadyWithoutKafka() {
		assertThat(get("/actuator/health/liveness", null).text("status")).isEqualTo("UP");
		assertThat(get("/actuator/health/readiness", null).text("status")).isEqualTo("UP");
	}

	@Test
	void metricsShowTheOutboxLag() {
		newAccount(newCustomer(), 1_000);

		String metrics = get("/actuator/prometheus", null).raw().body();
		double pending = metrics.lines().filter(line -> line.startsWith("ledger_outbox_pending"))
				.mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ')))).sum();

		assertThat(pending).isPositive();
		assertThat(metrics).contains("ledger_outbox_lag_seconds", "ledger_transfers_total");
	}

	@Test
	void apiDocumentationIsGenerated() {
		Response docs = get("/v3/api-docs", null);
		assertThat(docs.status()).isEqualTo(200);
		assertThat(docs.body().path("paths").propertyNames())
				.contains("/transfers", "/accounts", "/accounts/{id}", "/auth/token", "/reconciliation");
	}

	@Test
	void unknownPathUsesTheSameErrorFormat() {
		Response response = get("/nothing-here", newCustomer());
		assertThat(response.status()).isEqualTo(404);
		assertThat(response.text("code")).isEqualTo("not_found");
	}

	@Test
	@DirtiesContext
	void aStopSignalLetsARunningTransferFinish() throws Exception {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 10_000);
		UUID to = newAccount(newCustomer(), 0);

		// Hold a lock on the account, so that the transfer is still in progress when the service stops.
		CompletableFuture<Response> running = transaction.execute(tx -> {
			db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(from).query(UUID.class).single();
			CompletableFuture<Response> request = CompletableFuture.supplyAsync(() -> transfer(siti, "k1", from, to, 1_000));
			await().until(() -> count("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") == 1);
			CompletableFuture.runAsync(service::close);
			await().until(() -> refusesNewConnections());
			assertThat(request).isNotDone();
			return request;
		});

		assertThat(running.get(15, TimeUnit.SECONDS).status()).isEqualTo(201);
	}

	private boolean refusesNewConnections() {
		try (java.net.Socket socket = new java.net.Socket("localhost", port)) {
			return false;
		}
		catch (java.io.IOException e) {
			return true;
		}
	}
}
