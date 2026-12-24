package dev.aldric.ledger.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.common.EndedTokens;
import dev.aldric.common.PlainText;
import dev.aldric.common.SecurityConfig;
import dev.aldric.ledger.limits.Limits;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuthController {

	private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(30);

	// 72 bytes is the most that BCrypt reads.
	record LoginRequest(
			@NotBlank @Size(max = 50) @Pattern(regexp = PlainText.FORMAT, message = PlainText.MESSAGE) String username,
			@NotBlank @Size(max = 72) String password) {
	}

	record LoginResponse(String accessToken, long expiresInSeconds) {
	}

	private record Customer(UUID id, String passwordHash, boolean isOperator) {
	}

	private final JdbcClient db;
	private final JwtEncoder tokens;
	private final SigningKeys keys;
	private final EndedTokens ended;
	private final Limits limits;
	private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
	private final String unknownUserHash = passwords.encode("no customer has this password");

	AuthController(JdbcClient db, JwtEncoder tokens, SigningKeys keys, EndedTokens ended, Limits limits) {
		this.db = db;
		this.tokens = tokens;
		this.keys = keys;
		this.ended = ended;
		this.limits = limits;
	}

	@PostMapping("/auth/token")
	@SecurityRequirements
	LoginResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
		// Counts before the password is checked, so parallel guesses cannot slip through.
		limits.countSignIn(http.getRemoteAddr(), request.username());

		Optional<Customer> customer = db
				.sql("SELECT id, password_hash, is_operator FROM customers WHERE username = :username")
				.param("username", request.username())
				.query(Customer.class)
				.optional();
		// Always run BCrypt, so the response time does not tell which usernames exist.
		String hash = customer.map(Customer::passwordHash).orElse(unknownUserHash);
		if (!passwords.matches(request.password(), hash) || customer.isEmpty()) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "wrong_credentials", "The username or password is wrong.");
		}
		limits.forgetSignIns(request.username());

		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
				// The name of this one token, so that it can be ended early.
				.id(UUID.randomUUID().toString())
				.issuer(SecurityConfig.ISSUER)
				.subject(customer.get().id().toString())
				.issuedAt(now)
				.expiresAt(now.plus(TOKEN_LIFETIME))
				.claim("scope", customer.get().isOperator() ? "operator" : "customer")
				.build();
		String token = tokens.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
				.getTokenValue();
		return new LoginResponse(token, TOKEN_LIFETIME.toSeconds());
	}

	@PostMapping("/auth/logout")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "End this token now, in all services",
			description = "Answers 503 when that is not possible at the moment. The token then stays valid until its time is over.")
	void logout(@AuthenticationPrincipal Jwt token) {
		if (!ended.end(token)) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "logout_not_saved",
					"The token could not be ended early. It stays valid until " + token.getExpiresAt() + ".");
		}
	}

	/** The standard place and format for public keys (RFC 7517). There is nothing secret in the answer. */
	@GetMapping("/.well-known/jwks.json")
	@SecurityRequirements
	@Operation(summary = "The public keys that check our tokens")
	Map<String, Object> publicKeys() {
		return keys.publicKeys().toJSONObject();
	}
}
