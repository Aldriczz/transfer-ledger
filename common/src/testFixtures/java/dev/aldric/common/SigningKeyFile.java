package dev.aldric.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;

/** Does what scripts/new-signing-key.sh does, for the tests and the demo. */
public final class SigningKeyFile {

	private SigningKeyFile() {
	}

	/** @return the name of the key */
	public static String create(Path folder, Instant signsFrom) {
		return create(folder, signsFrom, 2048);
	}

	public static String create(Path folder, Instant signsFrom, int bits) {
		String name = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmm'Z'").withZone(ZoneOffset.UTC).format(signsFrom);
		try {
			KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
			rsa.initialize(bits);
			Files.createDirectories(folder);
			Files.writeString(folder.resolve(name + ".pem"), "-----BEGIN PRIVATE KEY-----\n"
					+ Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(rsa.generateKeyPair().getPrivate().getEncoded())
					+ "\n-----END PRIVATE KEY-----\n");
			return name;
		}
		catch (IOException | NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
