package dev.aldric.ledger.operations;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Every change of every account, for services that build something from it and have to build it again. */
@RestController
class HistoryController {

	/** The same facts that the event TransferCompleted has, for one of its two accounts. */
	record Line(long postingId, UUID accountId, UUID ownerId, UUID transferId, UUID counterpartyAccountId, long amount,
			long balanceAfter, String description, Instant occurredAt) {
	}

	/** {@code through} is the last posting of this reading. Send it with the request for the next page. */
	record Page(long through, List<Line> lines) {
	}

	private final JdbcClient db;

	HistoryController(JdbcClient db) {
		this.db = db;
	}

	// shortcut: the balance before a page is added up from the first posting, keep daily balances when accounts get very long.
	@GetMapping("/operations/history")
	@Operation(summary = "All postings in their order, page by page",
			description = "Ends a minute before now. A younger posting could belong to a transfer that is not committed yet, "
					+ "and a reader who saw a gap there would take it for the truth.")
	Page history(@RequestParam(defaultValue = "0") @Min(0) long after, @RequestParam(required = false) @Min(0) Long through,
			@RequestParam(defaultValue = "1000") @Min(1) @Max(5000) int limit) {
		long end = through != null ? through : lastOldPosting();
		List<Line> lines = db.sql("""
				WITH page AS (
				    SELECT id, account_id, transfer_id, amount FROM postings
				    WHERE id > :after AND id <= :end ORDER BY id LIMIT :limit),
				before AS (
				    SELECT account_id, (SELECT coalesce(sum(o.amount), 0) FROM postings o
				                        WHERE o.account_id = a.account_id AND o.id <= :after)::bigint AS balance
				    FROM (SELECT DISTINCT account_id FROM page) a)
				SELECT p.id AS posting_id, p.account_id, a.owner_id, p.transfer_id,
				       CASE p.account_id WHEN t.from_account_id THEN t.to_account_id ELSE t.from_account_id END AS counterparty_account_id,
				       p.amount, (b.balance + sum(p.amount) OVER (PARTITION BY p.account_id ORDER BY p.id))::bigint AS balance_after,
				       t.description, t.created_at AS occurred_at
				FROM page p JOIN before b USING (account_id) JOIN accounts a ON a.id = p.account_id JOIN transfers t ON t.id = p.transfer_id
				ORDER BY p.id""")
				.param("after", after)
				.param("end", end)
				.param("limit", limit)
				.query(Line.class)
				.list();
		return new Page(end, lines);
	}

	private long lastOldPosting() {
		return db.sql("SELECT id FROM postings WHERE created_at < now() - interval '1 minute' ORDER BY id DESC LIMIT 1")
				.query(Long.class).optional().orElse(0L);
	}
}
