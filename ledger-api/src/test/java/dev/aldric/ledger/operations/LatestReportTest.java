package dev.aldric.ledger.operations;

import java.time.Duration;

import dev.aldric.ledger.LedgerTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

class LatestReportTest extends LedgerTest {

	@Autowired
	JdbcClient service;

	/** Prometheus asks every few seconds, and a comparison reads the whole history. */
	@Test
	void anInstanceThatHasNotReadTheStatementYetComparesOnlyOnce() {
		BankStatement statement = new BankStatement(service, null, null, new SimpleMeterRegistry(), Duration.ofHours(1));
		assertThat(statement.latest()).isSameAs(statement.latest());
	}
}
