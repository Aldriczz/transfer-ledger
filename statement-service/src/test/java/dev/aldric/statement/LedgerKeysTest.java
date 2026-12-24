package dev.aldric.statement;

import java.time.Duration;
import java.util.UUID;

import com.nimbusds.jose.jwk.RSAKey;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerKeysTest {

	private final LedgerStub ledger = new LedgerStub();
	private final NimbusJwtDecoder decoder = decoder(Duration.ofMinutes(5), Duration.ofSeconds(30));
	private final String token = ledger.token(UUID.randomUUID(), "customer");

	@Test
	void theKeysAreReadOnceAndNotForEveryToken() {
		for (int i = 0; i < 50; i++) {
			decoder.decode(token);
		}
		assertThat(ledger.questions).hasValue(1);
	}

	@Test
	void aTokenWithANewKeyWorksAtOnce() {
		decoder.decode(token);
		RSAKey newKey = LedgerStub.newKey();
		ledger.published.add(newKey.toPublicJWK());
		assertThatCode(() -> decoder.decode(LedgerStub.token(UUID.randomUUID(), "customer", newKey))).doesNotThrowAnyException();
	}

	@Test
	void inventedKeyNamesDoNotFloodTheLedger() {
		decoder.decode(token);
		for (int i = 0; i < 20; i++) {
			String invented = LedgerStub.token(UUID.randomUUID(), "customer", LedgerStub.newKeyLike(i));
			assertThatThrownBy(() -> decoder.decode(invented)).isInstanceOf(JwtException.class);
		}
		assertThat(ledger.questions.get()).isLessThanOrEqualTo(3);
		assertThatCode(() -> decoder.decode(token)).as("good tokens still work").doesNotThrowAnyException();
	}

	@Test
	void theKeysOutliveTheLedger() throws Exception {
		NimbusJwtDecoder decoder = decoder(Duration.ofSeconds(1), Duration.ofMillis(100));
		decoder.decode(token);
		ledger.away = true;
		Thread.sleep(1_500);
		assertThatCode(() -> decoder.decode(token)).doesNotThrowAnyException();
		assertThat(ledger.questions.get()).as("it did ask again").isGreaterThan(1);
	}

	@Test
	void withoutAnyKeyTheTokenIsNotCalledWrong() {
		ledger.away = true;
		assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtException.class).isNotInstanceOf(BadJwtException.class);
	}

	private NimbusJwtDecoder decoder(Duration cache, Duration pause) {
		return NimbusJwtDecoder.withJwkSource(LedgerKeys.source(ledger.url(), cache, pause)).build();
	}
}
