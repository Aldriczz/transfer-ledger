package dev.aldric.ledger.operations;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import dev.aldric.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** The operator's view of the bank. Payments do not go through here. */
@Component
class BankConsole {

	/** The paid numbers are null when the bank does not answer. */
	record Health(boolean answering, long millis, Long paidPayments, Long paidTotal) {
	}

	private record Summary(long payments, long total) {
	}

	record StatementLine(long number, String key, long amount, Instant bookedAt) {
		StatementLine {
			Objects.requireNonNull(key, "key");
			Objects.requireNonNull(bookedAt, "bookedAt");
		}
	}

	/** {@code last} is the number of the newest line that the bank has. */
	record StatementPage(long last, List<StatementLine> lines) {
		StatementPage {
			Objects.requireNonNull(lines, "lines");
		}
	}

	private final RestClient http;

	BankConsole(@Value("${bank.url}") String url, @Value("${bank.api-key}") String apiKey) {
		// Not Spring's shared builder: that one is traced, and this is called every few seconds.
		JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
		requests.setReadTimeout(Duration.ofSeconds(2));
		this.http = RestClient.builder().requestFactory(requests).baseUrl(url).defaultHeader("X-Api-Key", apiKey).build();
	}

	Health health() {
		long start = System.nanoTime();
		try {
			Summary summary = http.get().uri("/summary").retrieve().requiredBody(Summary.class);
			return new Health(true, millisSince(start), summary.payments(), summary.total());
		}
		catch (RestClientException e) {
			return new Health(false, millisSince(start), null, null);
		}
	}

	/** The next lines of the statement. An empty page is the end. */
	StatementPage statement(long after) {
		return http.get().uri("/statement?after={after}", after).retrieve().requiredBody(StatementPage.class);
	}

	Map<?, ?> fault() {
		return orBadGateway(() -> http.get().uri("/fault").retrieve().requiredBody(Map.class));
	}

	Map<?, ?> setFault(String fault) {
		return orBadGateway(() -> http.put().uri("/fault").body(Map.of("fault", fault)).retrieve().requiredBody(Map.class));
	}

	private static Map<?, ?> orBadGateway(Supplier<Map<?, ?>> call) {
		try {
			return call.get();
		}
		catch (RestClientException e) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, "bank_unreachable", "The simulated bank does not answer.");
		}
	}

	private static long millisSince(long start) {
		return Duration.ofNanos(System.nanoTime() - start).toMillis();
	}
}
