package dev.aldric.ledger.auth;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/** Both beans look at the keys again each time, so a rotation needs no restart. */
@Configuration
class KeysConfig {

	/** Checks tokens, see SecurityConfig. The statement service gets the same keys over HTTP. */
	@Bean
	JWKSource<SecurityContext> publicKeys(SigningKeys keys) {
		return (selector, context) -> selector.select(keys.publicKeys());
	}

	/** Also writes the name of the key into the token. */
	@Bean
	JwtEncoder jwtEncoder(SigningKeys keys) {
		return new NimbusJwtEncoder((selector, context) -> selector.select(new JWKSet(keys.current())));
	}
}
