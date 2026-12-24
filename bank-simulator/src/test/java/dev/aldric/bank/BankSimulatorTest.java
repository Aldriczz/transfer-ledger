package dev.aldric.bank;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The ledger's tests use their own small stub. These check that the simulator keeps the same promises. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = { "BANK_API_KEY=test-key", "bank.silence=2s" })
class BankSimulatorTest {

	private static final HttpClient HTTP = HttpClient.newHttpClient();

	@LocalServerPort
	int port;

	@Autowired
	Faults faults;

	private final String key = UUID.randomUUID().toString();

	@AfterEach
	void repair() {
		faults.set(Fault.NONE);
	}

	@Test
	void oneKeyIsPaidOnce() throws Exception {
		String before = get("/summary").body();
		assertThat(pay(key, 5_000).body()).contains("\"PAID\"");
		String after = get("/summary").body();
		assertThat(after).isNotEqualTo(before);

		assertThat(pay(key, 5_000).body()).contains("\"PAID\"");
		assertThat(get("/summary").body()).isEqualTo(after);
		assertThat(pay(key, 6_000).statusCode()).as("the same key for another payment").isEqualTo(409);
	}

	@Test
	void silenceAfterPayingHidesAPaymentThatHappened() throws Exception {
		faults.set(Fault.SILENT_AFTER_PAYING);
		assertThatThrownBy(() -> pay(key, 5_000)).isInstanceOf(HttpTimeoutException.class);
		assertThat(get("/payments/" + key).body()).contains("\"PAID\"");
	}

	@Test
	void silenceWithoutPayingLeavesNothing() throws Exception {
		faults.set(Fault.SILENT_WITHOUT_PAYING);
		assertThatThrownBy(() -> pay(key, 5_000)).isInstanceOf(HttpTimeoutException.class);
		assertThat(get("/payments/" + key).statusCode()).isEqualTo(404);
	}

	@Test
	void aRejectionStaysARejection() throws Exception {
		faults.set(Fault.REJECT);
		assertThat(pay(key, 5_000).body()).contains("\"REJECTED\"");
		faults.set(Fault.NONE);
		assertThat(pay(key, 5_000).body()).contains("\"REJECTED\"");
	}

	/** The status of the payment looks fine, so only the statement can show this. */
	@Test
	void theStatementShowsMoneyThatLeftTwice() throws Exception {
		long before = linesOnTheStatement();
		faults.set(Fault.PAYS_TWICE);
		assertThat(pay(key, 5_000).body()).contains("\"PAID\"");
		assertThat(pay(key, 5_000).body()).as("a repeat does not pay again").contains("\"PAID\"");
		faults.set(Fault.REJECT);
		pay(UUID.randomUUID().toString(), 5_000);

		String newLines = get("/statement?after=" + before).body();
		assertThat(newLines).contains("\"last\":" + (before + 2), "\"number\":" + (before + 1), "\"number\":" + (before + 2))
				.containsOnlyOnce("\"last\"");
		assertThat(newLines.split(key, -1)).as("this key, two times").hasSize(3);
		assertThat(get("/statement?after=" + (before + 2)).body()).contains("\"lines\":[]");
	}

	private long linesOnTheStatement() throws Exception {
		return Long.parseLong(get("/statement?after=999999999").body().replaceAll(".*\"last\":(\\d+).*", "$1"));
	}

	@Test
	void offlineAnswersNothingUseful() throws Exception {
		faults.set(Fault.OFFLINE);
		assertThat(pay(key, 5_000).statusCode()).isEqualTo(503);
		assertThat(get("/payments/" + key).statusCode()).isEqualTo(503);
	}

	@Test
	void theKeyIsRequiredAndTheFaultSwitchDoesNotExistOutsideTheDemo() throws Exception {
		HttpRequest withoutKey = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/summary")).build();
		assertThat(HTTP.send(withoutKey, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
		assertThat(get("/fault").statusCode()).isEqualTo(404);
		HttpRequest health = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health/readiness")).build();
		assertThat(HTTP.send(health, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
	}

	private HttpResponse<String> pay(String key, long amount) throws Exception {
		return HTTP.send(request("/payments").header("Idempotency-Key", key).header("Content-Type", "application/json")
				.timeout(Duration.ofSeconds(1))
				.POST(HttpRequest.BodyPublishers.ofString(
						"{\"bankCode\":\"BCA\",\"accountNumber\":\"1234567890\",\"amount\":" + amount + "}")).build(),
				HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> get(String path) throws Exception {
		return HTTP.send(request(path).build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("X-Api-Key", "test-key");
	}
}
