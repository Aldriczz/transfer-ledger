package dev.aldric.statement;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.Duration;

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The public keys of the ledger. With them this service can check a token and cannot make one. */
@Configuration
class LedgerKeys {

	private static final int LARGEST_ANSWER = 50_000;
	private static final long ANSWER_WITHIN = 5_000;

	@Bean
	JWKSource<SecurityContext> publicKeys(@Value("${ledger.url}") String ledger) {
		return source(ledger, Duration.ofMinutes(5), Duration.ofSeconds(30));
	}

	/**
	 * Reads the keys again when the cache is old, and at once when a token names an unknown key, but at most
	 * twice in {@code pause}. Otherwise invented key names could be used to flood the ledger.
	 */
	static JWKSource<SecurityContext> source(String ledger, Duration cache, Duration pause) {
		return JWKSourceBuilder
				.create(url(ledger + "/.well-known/jwks.json"),
						new DefaultResourceRetriever(1_000, 2_000, LARGEST_ANSWER))
				.cache(cache.toMillis(), ANSWER_WITHIN)
				.refreshAheadCache(false)
				.rateLimited(pause.toMillis())
				// The ledger may be away for a while. The keys that we have stay good.
				.outageTolerant(Duration.ofHours(4).toMillis())
				.build();
	}

	private static URL url(String text) {
		try {
			return URI.create(text).toURL();
		}
		catch (MalformedURLException e) {
			throw new IllegalArgumentException("ledger.url is not an address: " + text, e);
		}
	}
}
