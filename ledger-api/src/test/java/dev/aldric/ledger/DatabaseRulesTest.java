package dev.aldric.ledger;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** These tests skip the Java code and talk to PostgreSQL directly: the database must refuse on its own. */
class DatabaseRulesTest extends LedgerTest {

	Customer siti;
	UUID from;
	UUID transfer;

	@BeforeEach
	void oneTransfer() {
		siti = newCustomer();
		from = newAccount(siti, 10_000);
		transfer = UUID.fromString(transfer(siti, "k1", from, newAccount(newCustomer(), 0), 1_000).text("id"));
	}

	@Test
	void postingsAndTransfersCannotBeChangedOrDeleted() {
		assertRefused("UPDATE postings SET amount = amount * 2 WHERE transfer_id = '" + transfer + "'");
		assertRefused("DELETE FROM postings WHERE transfer_id = '" + transfer + "'");
		assertRefused("TRUNCATE postings");
		assertRefused("UPDATE transfers SET amount = 5 WHERE id = '" + transfer + "'");
		assertRefused("DELETE FROM transfers WHERE id = '" + transfer + "'");
		assertRefused("TRUNCATE transfers CASCADE");
		assertThat(count("SELECT count(*) FROM postings WHERE transfer_id = ?", transfer)).isEqualTo(2);
	}

	@Test
	void aCustomerAccountCannotGoBelowZero() {
		assertThatThrownBy(() -> db.sql("UPDATE accounts SET balance = -1 WHERE id = ?").param(from).update())
				.isInstanceOf(DataAccessException.class).hasMessageContaining("balance_not_negative");
	}

	@Test
	void oneKeyCannotHaveTwoTransfers() {
		assertThatThrownBy(() -> db.sql("""
				INSERT INTO transfers (id, requested_by, idempotency_key, from_account_id, to_account_id, amount, description, status)
				SELECT gen_random_uuid(), requested_by, idempotency_key, from_account_id, to_account_id, amount, description, status
				FROM transfers WHERE id = ?""").param(transfer).update())
				.isInstanceOf(DataAccessException.class).hasMessageContaining("one_transfer_per_key");
	}

	private void assertRefused(String sql) {
		assertThatThrownBy(() -> db.sql(sql).update()).as(sql)
				.isInstanceOf(DataAccessException.class).hasMessageContaining("cannot be changed");
	}
}
