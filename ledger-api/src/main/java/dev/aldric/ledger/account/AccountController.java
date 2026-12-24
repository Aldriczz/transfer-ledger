package dev.aldric.ledger.account;

import java.util.List;
import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.common.PlainText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/accounts")
class AccountController {

	record OpenAccountRequest(
			@NotBlank @Size(max = 60) @Pattern(regexp = PlainText.FORMAT, message = PlainText.MESSAGE) String name) {
	}

	record AccountResponse(UUID id, String name, long balance) {
	}

	private record Account(UUID id, UUID ownerId, String name, long balance) {
	}

	private final JdbcClient db;

	AccountController(JdbcClient db) {
		this.db = db;
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	AccountResponse open(@AuthenticationPrincipal Jwt token, @Valid @RequestBody OpenAccountRequest request) {
		return db.sql("INSERT INTO accounts (owner_id, name) VALUES (:owner, :name) RETURNING id, name, balance")
				.param("owner", UUID.fromString(token.getSubject()))
				.param("name", request.name())
				.query(AccountResponse.class)
				.single();
	}

	@GetMapping
	List<AccountResponse> mine(@AuthenticationPrincipal Jwt token) {
		return db.sql("SELECT id, name, balance FROM accounts WHERE owner_id = :owner ORDER BY created_at, id")
				.param("owner", UUID.fromString(token.getSubject()))
				.query(AccountResponse.class)
				.list();
	}

	@GetMapping("/{id}")
	AccountResponse one(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
		Account account = db.sql("SELECT id, owner_id, name, balance FROM accounts WHERE id = :id")
				.param("id", id)
				.query(Account.class)
				.optional()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "account_not_found", "There is no such account."));
		if (!account.ownerId().equals(UUID.fromString(token.getSubject()))) {
			throw new ApiException(HttpStatus.FORBIDDEN, "not_your_account", "This account belongs to someone else.");
		}
		return new AccountResponse(account.id(), account.name(), account.balance());
	}
}
