package dev.aldric.ledger.reconciliation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import dev.aldric.ledger.LedgerTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

class BooksMonitorTest extends LedgerTest {

	@Autowired
	BooksMonitor monitor;

	@Test
	void theMetricsForTheAlertsFollowTheBooks() {
		UUID account = newAccount(newCustomer(), 1_000);
		monitor.check();
		assertThat(metrics()).contains("ledger_books_balanced 1.0").containsPattern("ledger_books_check_age_seconds [0-9]\\.0");

		db.sql("UPDATE accounts SET balance = balance + 7 WHERE id = ?").param(account).update();
		try {
			monitor.check();
		}
		finally {
			db.sql("UPDATE accounts SET balance = balance - 7 WHERE id = ?").param(account).update();
		}
		assertThat(metrics()).contains("ledger_books_balanced 0.0");

		monitor.check();
		assertThat(metrics()).contains("ledger_books_balanced 1.0");
	}

	/** Percentiles over several instances need buckets, which are off by default. */
	@Test
	void answerTimesHaveBuckets() {
		metrics();
		assertThat(metrics()).containsPattern("http_server_requests_seconds_bucket\\{[^}]*le=\"0\\.5\"");
	}

	/** A rule with a misspelled name never fires, and its own test does not notice. */
	@Test
	void theRulesUseMetricsThatExist() throws Exception {
		String rules = Files.readString(Path.of("../helm/transfer-ledger/files/alerts.yml"));
		String metrics = metrics();
		assertThat(Pattern.compile("\\b(ledger_(?!payouts_attempts)\\w+|redis_up)\\b").matcher(rules).results().map(MatchResult::group).distinct())
				.hasSizeGreaterThan(6).allSatisfy(name -> assertThat(metrics).contains("\n" + name));
	}

	private String metrics() {
		return get("/actuator/prometheus", null).raw().body();
	}
}
