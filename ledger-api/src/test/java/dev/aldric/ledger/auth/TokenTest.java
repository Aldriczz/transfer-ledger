package dev.aldric.ledger.auth;

import java.nio.file.Files;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import dev.aldric.common.SigningKeyFile;
import dev.aldric.ledger.LedgerTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

class TokenTest extends LedgerTest {

	@Autowired
	SigningKeys keys;

	@Test
	void aRotationNeedsNoRestartAndEndsNoToken() throws Exception {
		Customer before = newCustomer();
		String oldKey = keyOf(before);

		String newKey = SigningKeyFile.create(KEYS, Instant.now());
		keys.readAgain();
		Customer after = newCustomer();
		assertThat(keyOf(after)).isEqualTo(newKey).isNotEqualTo(oldKey);
		assertThat(get("/accounts", before).status()).isEqualTo(200);
		assertThat(get("/accounts", after).status()).isEqualTo(200);

		Files.delete(KEYS.resolve(oldKey + ".pem"));
		keys.readAgain();
		assertThat(get("/accounts", before).status()).as("its key was withdrawn").isEqualTo(401);
		assertThat(get("/accounts", after).status()).isEqualTo(200);
	}

	@Test
	void thePublishedKeysHoldNothingSecret() {
		Response response = get("/.well-known/jwks.json", null);
		assertThat(response.status()).isEqualTo(200);
		JsonNode key = response.body().path("keys").get(0);
		assertThat(key.propertyNames()).containsExactlyInAnyOrder("kty", "e", "kid", "n");
	}

	@Test
	void onlyOurOwnSignatureCounts() throws Exception {
		Customer siti = newCustomer();
		assertThat(accepts(sign(siti, JWSAlgorithm.RS256, Instant.now().plusSeconds(60)))).as("the test signs correctly").isTrue();

		assertThat(accepts(sign(siti, JWSAlgorithm.RS256, Instant.now().minusSeconds(120)))).as("too old").isFalse();
		assertThat(accepts(sign(siti, JWSAlgorithm.PS256, Instant.now().plusSeconds(60)))).as("another algorithm").isFalse();
		RSAKey foreign = new RSAKeyGenerator(2048).keyID(keys.current().getKeyID()).generate();
		assertThat(accepts(sign(foreign, claims(siti, Instant.now().plusSeconds(60))))).as("a foreign key under our name").isFalse();
		assertThat(accepts(sign(keys.current(), new JWTClaimsSet.Builder(claims(siti, Instant.now().plusSeconds(60)))
				.issuer("another-ledger").build()))).as("our key, but made for somebody else").isFalse();
		assertThat(accepts(new PlainJWT(claims(siti, Instant.now().plusSeconds(60))).serialize())).as("no signature").isFalse();

		// The public key is no secret, so it must not work as one.
		SignedJWT confused = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(keys.current().getKeyID()).build(),
				claims(siti, Instant.now().plusSeconds(60)));
		confused.sign(new MACSigner(keys.current().toRSAPublicKey().getEncoded()));
		assertThat(accepts(confused.serialize())).isFalse();
	}

	@Test
	void withoutRedisALogoutSaysThatItDidNotWork() {
		Customer siti = newCustomer();
		Response response = post("/auth/logout", siti, null, "");
		assertThat(response.status()).isEqualTo(503);
		assertThat(response.text("code")).isEqualTo("logout_not_saved");
		assertThat(response.text("detail")).contains("stays valid until");
		assertThat(get("/accounts", siti).status()).isEqualTo(200);
		assertThat(get("/actuator/prometheus", null).raw().body()).contains("redis_up 0.0");
	}

	private boolean accepts(String token) {
		return get("/accounts", new Customer(UUID.randomUUID(), token)).status() == 200;
	}

	private String sign(Customer customer, JWSAlgorithm algorithm, Instant end) throws JOSEException {
		SignedJWT token = new SignedJWT(new JWSHeader.Builder(algorithm).keyID(keys.current().getKeyID()).build(),
				claims(customer, end));
		token.sign(new RSASSASigner(keys.current()));
		return token.serialize();
	}

	private static String sign(RSAKey key, JWTClaimsSet claims) throws JOSEException {
		SignedJWT token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
		token.sign(new RSASSASigner(key));
		return token.serialize();
	}

	private static JWTClaimsSet claims(Customer customer, Instant end) {
		return new JWTClaimsSet.Builder().jwtID("x").issuer("transfer-ledger").subject(customer.id().toString())
				.expirationTime(Date.from(end)).build();
	}

	private static String keyOf(Customer customer) throws Exception {
		return SignedJWT.parse(customer.token()).getHeader().getKeyID();
	}
}
