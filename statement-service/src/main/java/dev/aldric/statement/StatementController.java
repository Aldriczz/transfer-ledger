package dev.aldric.statement;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.aldric.common.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class StatementController {

	record Line(long postingId, UUID transferId, UUID counterpartyAccountId, long amount, long balanceAfter,
			String description, Instant occurredAt) {
	}

	record Statement(UUID accountId, List<Line> lines) {
	}

	private final JdbcClient db;

	StatementController(JdbcClient db) {
		this.db = db;
	}

	@GetMapping("/accounts/{id}/statement")
	@Operation(summary = "Read an account statement, newest line first",
			description = "New transfers appear here shortly after the ledger accepts them.")
	Statement statement(@AuthenticationPrincipal Jwt token, @PathVariable UUID id,
			@Parameter(description = "For the next page, send the postingId of the last line you have")
			@RequestParam(defaultValue = "" + Long.MAX_VALUE) @Min(1) long before,
			@RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {

		UUID owner = db.sql("SELECT owner_id FROM statement_lines WHERE account_id = :id LIMIT 1")
				.param("id", id)
				.query(UUID.class)
				.optional()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "no_statement",
						"There are no transfers for this account yet."));
		if (!owner.equals(UUID.fromString(token.getSubject()))) {
			throw new ApiException(HttpStatus.FORBIDDEN, "not_your_account", "This account belongs to someone else.");
		}

		List<Line> lines = db.sql("""
				SELECT posting_id, transfer_id, counterparty_account_id, amount, balance_after, description, occurred_at
				FROM statement_lines
				WHERE account_id = :id AND posting_id < :before
				ORDER BY posting_id DESC
				LIMIT :limit""")
				.param("id", id)
				.param("before", before)
				.param("limit", limit)
				.query(Line.class)
				.list();
		return new Statement(id, lines);
	}
}
