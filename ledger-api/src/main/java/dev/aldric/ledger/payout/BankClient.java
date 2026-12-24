package dev.aldric.ledger.payout;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Turns whatever the bank does into one of five answers. Timeouts are set in application.yml. */
@Component
public class BankClient {

	public enum Outcome {
		PAID,
		REJECTED,
		/** The bank does not know this key. */
		UNKNOWN_KEY,
		/** The bank calls the request itself wrong. Sending the same again will probably not help. */
		REFUSED,
		/** A timeout, an error, or something unreadable. The money may or may not have moved. */
		NO_CLEAR_ANSWER
	}

	public record Answer(Outcome outcome, String reason) {
	}

	private record Order(Long amount) {
	}

	private record BankPayment(String key, String status, String reason, Order order) {

		/** Only what the bank mentions is compared. */
		boolean isAbout(UUID expectedKey, long expectedAmount) {
			return (key == null || key.equals(expectedKey.toString()))
					&& (order == null || order.amount() == null || order.amount() == expectedAmount);
		}
	}

	/** Request timeout, too early and too many requests. These answers ask for the same request again. */
	private static final Set<Integer> TEMPORARY = Set.of(408, 425, 429);

	private final RestClient http;

	BankClient(RestClient.Builder http, @Value("${bank.url}") String url, @Value("${bank.api-key}") String apiKey) {
		this.http = http.baseUrl(url).defaultHeader("X-Api-Key", apiKey).build();
	}

	/**
	 * Sending this twice with the same key pays once, as long as the bank remembers the key.
	 * That is the promise of the bank that everything here rests on.
	 */
	public Answer pay(UUID key, String bankCode, String accountNumber, long amount) {
		try {
			return read(key, amount, http.post().uri("/payments")
					.header("Idempotency-Key", key.toString())
					.body(Map.of("bankCode", bankCode, "accountNumber", accountNumber, "amount", amount))
					.retrieve().body(BankPayment.class));
		}
		catch (RestClientException e) {
			return problem(e);
		}
	}

	public Answer status(UUID key, long amount) {
		try {
			return read(key, amount, http.get().uri("/payments/{key}", key).retrieve().body(BankPayment.class));
		}
		catch (HttpClientErrorException.NotFound e) {
			// Only for this question. A 404 for a new payment means that the address is wrong.
			return new Answer(Outcome.UNKNOWN_KEY, "the bank does not know this payout");
		}
		catch (RestClientException e) {
			return problem(e);
		}
	}

	private static Answer read(UUID key, long amount, BankPayment payment) {
		if (payment != null && !payment.isAbout(key, amount)) {
			return new Answer(Outcome.NO_CLEAR_ANSWER, "the bank answered about another payment");
		}
		// Only these two words are final. An empty body or a new word must not move money.
		return switch (payment == null || payment.status() == null ? "" : payment.status()) {
			case "PAID" -> new Answer(Outcome.PAID, null);
			case "REJECTED" -> new Answer(Outcome.REJECTED, payment.reason());
			default -> new Answer(Outcome.NO_CLEAR_ANSWER, "unexpected answer from the bank");
		};
	}

	private static Answer problem(RestClientException e) {
		if (e instanceof HttpClientErrorException refusal && !TEMPORARY.contains(refusal.getStatusCode().value())) {
			return new Answer(Outcome.REFUSED, "the bank refused the request with " + refusal.getStatusCode().value());
		}
		return new Answer(Outcome.NO_CLEAR_ANSWER, describe(e));
	}

	private static String describe(RestClientException e) {
		if (e instanceof RestClientResponseException response) {
			return "the bank answered " + response.getStatusCode().value();
		}
		Throwable cause = e.getMostSpecificCause();
		return cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException
				? "the bank did not answer in time" : "no connection to the bank";
	}
}
