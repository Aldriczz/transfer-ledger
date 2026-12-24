package dev.aldric.ledger.auth;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import com.nimbusds.jose.jwk.JWK;
import dev.aldric.common.SigningKeyFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SigningKeysTest {

	@TempDir
	Path folder;
	String yesterday;

	@BeforeEach
	void oneKey() {
		yesterday = SigningKeyFile.create(folder, Instant.now().minus(Duration.ofDays(1)));
	}

	@Test
	void aKeyForLaterIsPublishedNowAndSignsLater() throws IOException {
		String tomorrow = SigningKeyFile.create(folder, Instant.now().plus(Duration.ofDays(1)));
		SigningKeys keys = new SigningKeys(folder);
		assertThat(keys.current().getKeyID()).isEqualTo(yesterday);
		assertThat(keys.publicKeys().getKeys()).extracting(JWK::getKeyID).containsExactlyInAnyOrder(yesterday, tomorrow);
		assertThat(keys.publicKeys().getKeys()).noneMatch(JWK::isPrivate);
	}

	@Test
	void aNewKeyIsFoundWithoutARestartAndTheOldOneStillCounts() throws IOException {
		SigningKeys keys = new SigningKeys(folder);
		String now = SigningKeyFile.create(folder, Instant.now());
		keys.readAgain();
		assertThat(keys.current().getKeyID()).isEqualTo(now);
		assertThat(keys.publicKeys().getKeyByKeyId(yesterday)).isNotNull();

		Files.delete(folder.resolve(yesterday + ".pem"));
		keys.readAgain();
		assertThat(keys.publicKeys().getKeyByKeyId(yesterday)).as("removed").isNull();
	}

	@Test
	void aDamagedFileStopsTheStartButNotARunningService() throws IOException {
		SigningKeys keys = new SigningKeys(folder);
		Path damaged = Files.writeString(folder.resolve("2026-01-01T0000Z.pem"), "not a key");
		keys.readAgain();
		assertThat(keys.current().getKeyID()).isEqualTo(yesterday);
		assertThatThrownBy(() -> new SigningKeys(folder)).hasMessageContaining("2026-01-01T0000Z.pem");

		Files.delete(damaged);
		Files.delete(folder.resolve(yesterday + ".pem"));
		keys.readAgain();
		assertThat(keys.current().getKeyID()).as("an empty folder must not stop all logins").isEqualTo(yesterday);
		assertThatThrownBy(() -> new SigningKeys(folder)).hasMessageContaining("no signing key");
	}

	@Test
	void weakKeysAndUnclearNamesAreRefused(@TempDir Path other) throws IOException {
		SigningKeyFile.create(other, Instant.now(), 1024);
		assertThatThrownBy(() -> new SigningKeys(other)).hasMessageContaining("2048");

		Files.move(folder.resolve(yesterday + ".pem"), folder.resolve("newest.pem"));
		assertThatThrownBy(() -> new SigningKeys(folder)).hasMessageContaining("newest.pem");
	}
}
