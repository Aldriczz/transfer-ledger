package dev.aldric.ledger.auth;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The keys that sign tokens, one file for each. The name of a file is the moment from which it signs, for
 * example 2026-12-24T1200Z.pem. So a new key is published first and used later, on all instances at the
 * same moment. To rotate, add a file. scripts/new-signing-key.sh makes one.
 */
@Component
class SigningKeys {

	private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);
	private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmm'Z'").withZone(ZoneOffset.UTC);
	private static final int SMALLEST_KEY = 2048;

	private record Key(Instant signsFrom, RSAKey pair) {
	}

	private final Path folder;
	/** Newest first. */
	private volatile List<Key> keys;
	private volatile JWKSet publicKeys;

	SigningKeys(@Value("${auth.keys-folder}") Path folder) throws IOException {
		this.folder = folder;
		use(read());
	}

	/** A key that was removed from the folder is no longer accepted, and a new one is published. */
	@Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
	void readAgain() {
		try {
			use(read());
		}
		catch (IOException | RuntimeException e) {
			// Better to go on with the keys that work than to stop all logins.
			log.error("the signing keys could not be read again, so the old ones stay in use", e);
		}
	}

	/** The key for a new token, with its private half. */
	RSAKey current() {
		return current(keys);
	}

	/** All keys without their private half, also the ones that sign later or no longer. */
	JWKSet publicKeys() {
		return publicKeys;
	}

	private void use(List<Key> found) {
		publicKeys = new JWKSet(found.stream().<JWK>map(key -> key.pair().toPublicJWK()).toList());
		keys = found;
	}

	private static RSAKey current(List<Key> keys) {
		Instant now = Instant.now();
		return keys.stream().filter(key -> !key.signsFrom().isAfter(now)).findFirst()
				.orElseThrow(() -> new IllegalStateException("no signing key is valid yet")).pair();
	}

	private List<Key> read() throws IOException {
		List<Key> found = new ArrayList<>();
		try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.pem")) {
			for (Path file : files) {
				found.add(read(file));
			}
		}
		found.sort(Comparator.comparing(Key::signsFrom).reversed());
		current(found);
		return List.copyOf(found);
	}

	private static Key read(Path file) throws IOException {
		String name = file.getFileName().toString().replace(".pem", "");
		try {
			String base64 = Files.readString(file).replaceAll("-----(BEGIN|END) PRIVATE KEY-----|\\s", "");
			KeyFactory rsa = KeyFactory.getInstance("RSA");
			RSAPrivateCrtKey secret = (RSAPrivateCrtKey) rsa
					.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
			if (secret.getModulus().bitLength() < SMALLEST_KEY) {
				throw new IllegalStateException(file + " has fewer than " + SMALLEST_KEY + " bits");
			}
			RSAPublicKey open = (RSAPublicKey) rsa
					.generatePublic(new RSAPublicKeySpec(secret.getModulus(), secret.getPublicExponent()));
			return new Key(NAME.parse(name, Instant::from), new RSAKey.Builder(open).privateKey(secret).keyID(name).build());
		}
		catch (GeneralSecurityException | IllegalArgumentException | DateTimeParseException e) {
			// The message names the file and never its content.
			throw new IllegalStateException(file + " must be an RSA key in PKCS#8 format with a name like 2026-12-24T1200Z.pem", e);
		}
	}
}
