package dev.aldric.common;

import java.time.Duration;
import java.time.Instant;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/**
 * The tokens that were ended before their time. The signature of such a token is still good, so every
 * service has to look here for each request. The ledger writes the list, and both services read it.
 */
@Component
public class EndedTokens implements OAuth2TokenValidator<Jwt> {

	/** Spring accepts a token until a minute after its end, because clocks differ. The entry must live longer. */
	private static final Duration CLOCKS_DIFFER = Duration.ofMinutes(2);

	private final Redis redis;

	public EndedTokens(Redis redis) {
		this.redis = redis;
	}

	@Override
	public OAuth2TokenValidatorResult validate(Jwt token) {
		// Without Redis the token is accepted. The other choice is to refuse every request, see DESIGN.md.
		boolean ended = token.getId() == null || redis.ask(r -> r.hasKey(key(token))).orElse(false);
		return ended ? OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "this token was ended", null))
				: OAuth2TokenValidatorResult.success();
	}

	/** @return false when it could not be saved, so the token stays valid until its time is over */
	public boolean end(Jwt token) {
		Duration rest = Duration.between(Instant.now(), token.getExpiresAt()).plus(CLOCKS_DIFFER);
		return redis.ask(r -> {
			r.opsForValue().set(key(token), "", rest);
			return true;
		}).orElse(false);
	}

	private static String key(Jwt token) {
		return "ended-token:" + token.getId();
	}
}
