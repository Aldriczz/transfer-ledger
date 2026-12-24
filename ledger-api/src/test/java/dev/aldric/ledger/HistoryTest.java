package dev.aldric.ledger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class HistoryTest extends LedgerTest {

	/** The statement service gets the same facts in both ways, so a rebuild must not change a correct statement. */
	@Test
	void theHistorySaysExactlyWhatTheEventsSaid() {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 10_000);
		UUID to = newAccount(newCustomer(), 5_000);
		for (int i = 1; i <= 5; i++) {
			assertThat(transfer(siti, "k" + i, from, to, i * 100).status()).isEqualTo(201);
		}
		long first = count("""
				SELECT min(id) FROM postings
				WHERE transfer_id IN (SELECT transfer_id FROM postings WHERE account_id IN (?, ?))""", from, to);
		long last = count("SELECT max(id) FROM postings");

		Map<Long, JsonNode> lines = new HashMap<>();
		long after = first - 1;
		JsonNode page;
		do {
			// Pages of three cut transfers in half, and the balance must go on correctly on the next page.
			page = history("after=" + after + "&limit=3&through=" + last).path("lines");
			for (JsonNode line : page) {
				after = line.path("postingId").asLong();
				lines.put(after, line);
			}
		}
		while (!page.isEmpty());

		List<String> events = db.sql("SELECT payload FROM outbox WHERE transfer_id IN (SELECT transfer_id FROM postings WHERE account_id IN (?, ?))")
				.params(from, to).query(String.class).list();
		assertThat(events).hasSize(7);
		for (String payload : events) {
			JsonNode event = JsonMapper.shared().readTree(payload);
			assertThat(asText(lines.get(event.path("from").path("postingId").asLong()))).isEqualTo(asText(event, "from", "to", -1));
			assertThat(asText(lines.get(event.path("to").path("postingId").asLong()))).isEqualTo(asText(event, "to", "from", 1));
		}
	}

	@Test
	void postingsOfTheLastMinuteAreLeftOut() {
		newAccount(newCustomer(), 1_000);
		long newest = count("SELECT max(id) FROM postings");
		JsonNode page = history("after=0");
		assertThat(page.path("through").asLong()).isLessThan(newest);
		page.path("lines").forEach(line -> assertThat(line.path("postingId").asLong()).isLessThanOrEqualTo(page.path("through").asLong()));
	}

	@Test
	void onlyOperatorsSeeTheHistoryOfEverybody() {
		assertThat(get("/operations/history", newCustomer()).status()).isEqualTo(403);
	}

	private JsonNode history(String query) {
		Response response = get("/operations/history?" + query, newCustomer(true));
		assertThat(response.status()).as(response.raw().body()).isEqualTo(200);
		return response.body();
	}

	private static String asText(JsonNode line) {
		return List.of(line.path("transferId"), line.path("accountId"), line.path("ownerId"), line.path("counterpartyAccountId"),
				line.path("amount").asLong(), line.path("balanceAfter"), line.path("description"), line.path("occurredAt")).toString();
	}

	private static String asText(JsonNode event, String side, String other, int sign) {
		JsonNode account = event.path(side);
		return List.of(event.path("transferId"), account.path("accountId"), account.path("ownerId"), event.path(other).path("accountId"),
				sign * event.path("amount").asLong(), account.path("balanceAfter"), event.path("description"), event.path("occurredAt")).toString();
	}
}
