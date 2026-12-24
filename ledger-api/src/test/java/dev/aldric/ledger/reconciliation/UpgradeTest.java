package dev.aldric.ledger.reconciliation;

import java.util.List;

import dev.aldric.common.DatabaseSetup;
import dev.aldric.common.Migration;
import dev.aldric.ledger.LedgerTest;
import dev.aldric.ledger.reconciliation.ReconciliationController.Report;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;

/** All other tests begin with an empty database. An installation that is already in use must survive the migrations too. */
class UpgradeTest extends LedgerTest {

	@Test
	void theBooksOfAnOlderVersionStillBalance() {
		db.sql("CREATE DATABASE older_ledger OWNER ledger_owner").update();
		String url = databaseUrl("older_ledger");
		DriverManagerDataSource owner = new DriverManagerDataSource(url, "ledger_owner", DatabaseSetup.PASSWORD);
		Flyway.configure().dataSource(owner).locations("classpath:db/migration").target("3").load().migrate();
		JdbcClient old = JdbcClient.create(owner);
		// 100,000 came in, 30,000 are on the way to the bank, and 20,000 have been paid.
		old.sql("""
				INSERT INTO customers (id, username, password_hash) VALUES ('00000000-0000-4000-8000-000000000001', 'siti', '!');
				INSERT INTO accounts (id, owner_id, name, may_go_negative)
				VALUES ('00000000-0000-4000-8000-00000000000a', '00000000-0000-4000-8000-000000000001', 'funding', true),
				       ('00000000-0000-4000-8000-00000000000b', '00000000-0000-4000-8000-000000000001', 'daily', false);
				INSERT INTO transfers (id, requested_by, idempotency_key, from_account_id, to_account_id, amount, description, status, kind)
				VALUES ('00000000-0000-4000-8000-0000000000f1', '00000000-0000-4000-8000-000000000001', 'k1',
				        '00000000-0000-4000-8000-00000000000a', '00000000-0000-4000-8000-00000000000b', 100000, '', 'COMPLETED', 'TRANSFER'),
				       ('00000000-0000-4000-8000-0000000000f2', '00000000-0000-4000-8000-000000000001', 'k2',
				        '00000000-0000-4000-8000-00000000000b', 'ffffffff-ffff-4fff-bfff-000000000001', 30000, '', 'COMPLETED', 'PAYOUT'),
				       ('00000000-0000-4000-8000-0000000000f3', '00000000-0000-4000-8000-000000000001', 'k3',
				        '00000000-0000-4000-8000-00000000000b', 'ffffffff-ffff-4fff-bfff-000000000001', 20000, '', 'COMPLETED', 'PAYOUT'),
				       ('00000000-0000-4000-8000-0000000000f4', 'ffffffff-ffff-4fff-bfff-000000000000', 'finish-f3',
				        'ffffffff-ffff-4fff-bfff-000000000001', 'ffffffff-ffff-4fff-bfff-000000000002', 20000, '', 'COMPLETED', 'PAYOUT');
				INSERT INTO postings (transfer_id, account_id, amount)
				SELECT id, from_account_id, -amount FROM transfers UNION ALL SELECT id, to_account_id, amount FROM transfers;
				UPDATE accounts a SET balance = (SELECT sum(amount) FROM postings WHERE account_id = a.id);
				INSERT INTO payouts (id, bank_code, account_number, amount, state, finish_transfer_id, attempts)
				VALUES ('00000000-0000-4000-8000-0000000000f2', 'BCA', '1234567890', 30000, 'SUBMITTED', NULL, 3),
				       ('00000000-0000-4000-8000-0000000000f3', 'BCA', '1234567890', 20000, 'PAID', '00000000-0000-4000-8000-0000000000f4', 1)""")
				.update();

		Migration.run(url, "ledger_owner", DatabaseSetup.PASSWORD, List.of("classpath:db/migration"));

		Report report = new ReconciliationController(JdbcClient.create(
				new DriverManagerDataSource(url, "ledger_service", DatabaseSetup.PASSWORD))).check();
		assertThat(report.balanced()).as(report.toString()).isTrue();
		assertThat(report.openPayouts()).isEqualTo(30_000);
		assertThat(report.paidPayouts()).isEqualTo(20_000);
		assertThat(old.sql("SELECT count(*) FROM payouts WHERE first_attempt_at IS NULL").query(Long.class).single())
				.as("otherwise a key that the bank has forgotten could be sent again").isZero();
	}
}
