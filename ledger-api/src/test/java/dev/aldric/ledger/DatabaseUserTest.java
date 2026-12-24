package dev.aldric.ledger;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a mistake in the code, or an SQL injection, could do: everything here runs as the user of the service. */
class DatabaseUserTest extends LedgerTest {

	@Autowired
	JdbcClient service;

	@ParameterizedTest
	@ValueSource(strings = {
			"UPDATE transfers SET amount = 1",
			"DELETE FROM transfers",
			"TRUNCATE transfers CASCADE",
			"UPDATE postings SET amount = 1",
			"DELETE FROM postings",
			"INSERT INTO accounts (owner_id, name, balance) SELECT id, 'rich', 1000000 FROM customers LIMIT 1",
			"INSERT INTO accounts (owner_id, name, may_go_negative) SELECT id, 'mint', true FROM customers LIMIT 1",
			"UPDATE accounts SET may_go_negative = true",
			"UPDATE accounts SET owner_id = owner_id",
			"DELETE FROM accounts",
			"UPDATE customers SET is_operator = true",
			"INSERT INTO customers (id, username, password_hash) VALUES (gen_random_uuid(), 'x', 'x')",
			"UPDATE payouts SET amount = 1",
			"UPDATE payouts SET account_number = '1'",
			"DELETE FROM payouts",
			"UPDATE outbox SET payload = 'x'",
			"INSERT INTO flyway_schema_history SELECT * FROM flyway_schema_history" })
	void theServiceMayNot(String sql) {
		assertThatThrownBy(() -> service.sql(sql).update()).rootCause().hasMessageContaining("permission denied");
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"ALTER TABLE postings DISABLE TRIGGER USER",
			"DROP TRIGGER postings_append_only ON postings",
			"ALTER TABLE accounts DROP CONSTRAINT balance_not_negative",
			"DROP TABLE postings" })
	void theServiceCannotSwitchOffTheRules(String sql) {
		assertThatThrownBy(() -> service.sql(sql).update()).rootCause().hasMessageContaining("must be owner");
	}

	@Test
	void theServiceCannotCreateTablesOrBecomeSomebodyElse() {
		assertThatThrownBy(() -> service.sql("CREATE TABLE mine (id int)").update())
				.rootCause().hasMessageContaining("permission denied");
		assertThatThrownBy(() -> service.sql("SET ROLE ledger_owner").update())
				.rootCause().hasMessageContaining("permission denied");
		assertThat(service.sql("SELECT rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls FROM pg_roles WHERE rolname = current_user")
				.query(Boolean.class).single()).isFalse();
	}

	@Test
	void eachServiceReachesOnlyItsOwnDatabase() {
		assertThat(connect("statement_service", "ledger")).isFalse();
		assertThat(connect("ledger_service", "statements")).isFalse();
	}

	/** Without this test, a missing right would show only when that part of the code runs in production. */
	@Test
	void theServiceMayDoItsWork() {
		Customer siti = newCustomer();
		UUID account = newAccount(siti, 1_000);
		assertThat(balance(account)).isEqualTo(1_000);
	}

	private boolean connect(String user, String database) {
		return db.sql("SELECT has_database_privilege(?, ?, 'CONNECT')").params(user, database).query(Boolean.class).single();
	}
}
