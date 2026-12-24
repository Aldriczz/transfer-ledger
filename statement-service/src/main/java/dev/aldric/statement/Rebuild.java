package dev.aldric.statement;

import java.net.http.HttpClient;
import java.time.Duration;

import dev.aldric.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/**
 * Makes the statements equal to the history of the ledger: missing lines are added, wrong ones corrected and
 * unknown ones removed. Customers can read all the time. New events may arrive in the meantime.
 */
@Component
class Rebuild {

	private static final Logger log = LoggerFactory.getLogger(Rebuild.class);
	private static final int PAGE = 1_000;

	/** {@code through} is the last posting that was compared. Younger ones come from Kafka as always. */
	record Result(long checked, long added, long corrected, long removed, long through) {
	}

	private record Page(long through, JsonNode lines) {
	}

	private record Written(long added, long corrected) {
	}

	private final JdbcClient db;
	private final TransactionTemplate transaction;
	private final RestClient ledger;

	Rebuild(JdbcClient db, TransactionTemplate transaction, @Value("${ledger.url}") String ledger) {
		this.db = db;
		this.transaction = transaction;
		JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
		requests.setReadTimeout(Duration.ofSeconds(30));
		this.ledger = RestClient.builder().requestFactory(requests).baseUrl(ledger).build();
	}

	/**
	 * Each page is one transaction, so a rebuild that stops halfway has done no harm and can start again.
	 *
	 * @param token of the operator who asked. The ledger checks it once more, so this service needs no rights of its own.
	 */
	// shortcut: runs inside the request, make it a job with a saved position when it takes longer than a token lives.
	Result run(String token) {
		long checked = 0;
		long added = 0;
		long corrected = 0;
		long removed = 0;
		long after = 0;
		Page page = read(token, "/operations/history?after={after}&limit={limit}", after, PAGE);
		while (true) {
			boolean isLast = page.lines().size() < PAGE;
			long from = after;
			long to = isLast ? page.through() : page.lines().get(page.lines().size() - 1).path("postingId").asLong();
			String lines = page.lines().toString();
			removed += transaction.execute(tx -> remove(from, to, lines));
			Written written = transaction.execute(tx -> write(lines));
			checked += page.lines().size();
			added += written.added();
			corrected += written.corrected();
			if (isLast) {
				Result result = new Result(checked, added, corrected, removed, to);
				log.info("statements rebuilt: {}", result);
				return result;
			}
			after = to;
			page = read(token, "/operations/history?after={after}&limit={limit}&through={through}", after, PAGE, page.through());
		}
	}

	private Page read(String token, String uri, Object... values) {
		try {
			return ledger.get().uri(uri, values).headers(headers -> headers.setBearerAuth(token)).retrieve().requiredBody(Page.class);
		}
		catch (RestClientException e) {
			log.warn("the rebuild stopped: {}", e.getMessage());
			throw new ApiException(HttpStatus.BAD_GATEWAY, "ledger_unreachable",
					"The ledger did not send its history. The lines so far are correct. Start the rebuild again.");
		}
	}

	/** Lines in this range that the ledger does not know. */
	private int remove(long from, long to, String lines) {
		return db.sql("""
				DELETE FROM statement_lines s
				WHERE s.posting_id > :from AND s.posting_id <= :to
				  AND NOT EXISTS (SELECT FROM jsonb_to_recordset(:lines::jsonb) AS l ("postingId" bigint, "accountId" uuid)
				                  WHERE l."postingId" = s.posting_id AND l."accountId" = s.account_id)""")
				.param("from", from).param("to", to).param("lines", lines).update();
	}

	private Written write(String lines) {
		return db.sql("""
				WITH written AS (
				    INSERT INTO statement_lines (account_id, posting_id, transfer_id, owner_id, counterparty_account_id,
				                                 amount, balance_after, description, occurred_at)
				    SELECT "accountId", "postingId", "transferId", "ownerId", "counterpartyAccountId",
				           amount, "balanceAfter", description, "occurredAt"
				    FROM jsonb_to_recordset(:lines::jsonb) AS l ("accountId" uuid, "postingId" bigint, "transferId" uuid,
				         "ownerId" uuid, "counterpartyAccountId" uuid, amount bigint, "balanceAfter" bigint, description text,
				         "occurredAt" timestamptz)
				    ON CONFLICT (account_id, posting_id) DO UPDATE
				    SET transfer_id = excluded.transfer_id, owner_id = excluded.owner_id,
				        counterparty_account_id = excluded.counterparty_account_id, amount = excluded.amount,
				        balance_after = excluded.balance_after, description = excluded.description, occurred_at = excluded.occurred_at
				    WHERE statement_lines IS DISTINCT FROM excluded
				    RETURNING old.account_id IS NULL AS is_new)
				SELECT count(*) FILTER (WHERE is_new) AS added, count(*) FILTER (WHERE NOT is_new) AS corrected FROM written""")
				.param("lines", lines)
				.query(Written.class)
				.single();
	}
}
