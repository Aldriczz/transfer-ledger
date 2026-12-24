package dev.aldric.ledger;

import java.io.IOException;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** Has its own PostgreSQL, because it stops it. */
@DirtiesContext
class DatabaseOutageTest extends LedgerTest {

	private static EmbeddedPostgres ownPostgres;

	@DynamicPropertySource
	static void ownDatabase(DynamicPropertyRegistry settings) throws IOException {
		ownPostgres = EmbeddedPostgres.start();
		prepare(ownPostgres);
		settings.add("spring.datasource.url", () -> url(ownPostgres));
	}

	@Test
	void withoutADatabaseTheServiceIsAliveButNotReady() throws IOException {
		assertThat(get("/actuator/health/readiness", null).status()).isEqualTo(200);

		ownPostgres.close();

		assertThat(get("/actuator/health/readiness", null).status()).isEqualTo(503);
		assertThat(get("/actuator/health/liveness", null).status()).isEqualTo(200);
	}
}
