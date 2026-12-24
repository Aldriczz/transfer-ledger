package dev.aldric.ledger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import dev.aldric.ledger.payout.PayoutWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** The part from the outbox to Kafka is in OutboxTest, which has a broker. */
class TracingTest extends LedgerTest {

	private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";

	@Autowired
	PayoutWorker worker;

	@Test
	void theTraceOfTheRequestIsSavedAndReachesTheBankLater() throws Exception {
		Customer siti = newCustomer();
		UUID account = newAccount(siti, 100_000);
		BANK.reset();

		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/payouts"))
				.header("Authorization", "Bearer " + siti.token()).header("Idempotency-Key", "k1")
				.header("Content-Type", "application/json").header("traceparent", "00-" + TRACE + "-00f067aa0ba902b7-01")
				.POST(HttpRequest.BodyPublishers.ofString("""
						{"fromAccountId":"%s","bankCode":"BCA","accountNumber":"1234567890","amount":30000}""".formatted(account)))
				.build();
		assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(202);

		assertThat(db.sql("SELECT traceparent FROM outbox WHERE transfer_id = (SELECT id FROM payouts ORDER BY created_at DESC LIMIT 1)")
				.query(String.class).single()).startsWith("00-" + TRACE);

		worker.run();
		worker.finishRunning();
		assertThat(BANK.traceparents).hasSize(1).first().asString().startsWith("00-" + TRACE);
	}
}
