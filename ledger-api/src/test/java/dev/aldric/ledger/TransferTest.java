package dev.aldric.ledger;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class TransferTest extends LedgerTest {

	@Test
	void movesMoneyAndWritesTwoPostingsThatSumToZero() {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 100_000);
		UUID to = newAccount(newCustomer(), 0);

		Response response = transfer(siti, "k1", from, to, 30_000);

		assertThat(response.status()).isEqualTo(201);
		assertThat(response.text("status")).isEqualTo("COMPLETED");
		assertThat(balance(from)).isEqualTo(70_000);
		assertThat(balance(to)).isEqualTo(30_000);
		UUID id = UUID.fromString(response.text("id"));
		assertThat(db.sql("SELECT amount FROM postings WHERE transfer_id = ? ORDER BY amount").param(id)
				.query(Long.class).list()).containsExactly(-30_000L, 30_000L);
	}

	@Test
	void refusesToOverdraw() {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 10_000);
		UUID to = newAccount(newCustomer(), 0);

		Response response = transfer(siti, "k1", from, to, 10_001);

		assertThat(response.status()).isEqualTo(422);
		assertThat(response.text("code")).isEqualTo("insufficient_funds");
		assertThat(balance(from)).isEqualTo(10_000);
		assertThat(balance(to)).isZero();
	}

	@Test
	void callerCannotMoveMoneyFromSomeoneElsesAccount() {
		UUID victim = newAccount(newCustomer(), 50_000);
		Customer attacker = newCustomer();
		UUID own = newAccount(attacker, 0);

		Response response = transfer(attacker, "k1", victim, own, 1);

		assertThat(response.status()).isEqualTo(403);
		assertThat(response.text("code")).isEqualTo("not_your_account");
		assertThat(balance(victim)).isEqualTo(50_000);
		assertThat(get("/accounts/" + victim, attacker).status()).isEqualTo(403);
	}

	@Test
	void unknownAccountIsNotFound() {
		Customer siti = newCustomer();
		UUID own = newAccount(siti, 1_000);

		assertThat(transfer(siti, "k1", own, UUID.randomUUID(), 1).status()).isEqualTo(404);
		assertThat(transfer(siti, "k2", UUID.randomUUID(), own, 1).status()).isEqualTo(404);
	}

	@ParameterizedTest
	@ValueSource(strings = { "0", "-5", "10.5", "10.0", "1000000001", "99999999999999999999", "null", "\"abc\"" })
	void refusesAnAmountThatIsNotAPositiveWholeNumber(String amount) {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 1_000);
		UUID to = newAccount(newCustomer(), 0);

		Response response = post("/transfers", siti, "k1", transferBody(from, to, amount));

		assertThat(response.status()).isEqualTo(400);
		assertThat(response.text("code")).isEqualTo("invalid_request");
		assertThat(response.raw().headers().firstValue("Content-Type")).hasValue("application/problem+json");
		assertThat(balance(from)).isEqualTo(1_000);
	}

	@Test
	void refusesOtherInvalidInput() {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 1_000);
		UUID to = newAccount(newCustomer(), 0);
		String good = transferBody(from, to, 1);

		assertThat(post("/transfers", siti, null, good).status()).as("no key").isEqualTo(400);
		assertThat(post("/transfers", siti, "x".repeat(101), good).status()).as("long key").isEqualTo(400);
		assertThat(post("/transfers", siti, "k", "not json").status()).as("bad JSON").isEqualTo(400);
		assertThat(post("/transfers", siti, "k", "{}").body().path("fields").propertyNames())
				.as("missing fields are named").contains("fromAccountId", "toAccountId", "amount");
		assertThat(post("/transfers", siti, "k", good.replace("}", ",\"description\":\"a\\u0000b\"}")).status())
				.as("PostgreSQL cannot store a zero byte").isEqualTo(400);
		Response toItself = transfer(siti, "k", from, from, 1);
		assertThat(toItself.status()).isEqualTo(400);
		assertThat(toItself.text("code")).isEqualTo("same_account");
		assertThat(balance(from)).isEqualTo(1_000);
	}

	/** Half of an emoji. PostgreSQL would save it as "?", and the retry would then look like another request. */
	@Test
	void refusesTextWithABrokenCharacter() {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 1_000);
		UUID to = newAccount(newCustomer(), 0);
		String body = transferBody(from, to, 1).replace("}", ",\"description\":\"%s\"}");

		assertThat(post("/transfers", siti, "k1", body.formatted("a\\ud83d")).status()).isEqualTo(400);
		assertThat(post("/accounts", siti, null, "{\"name\":\"a\\ud83d\"}").status()).isEqualTo(400);
		assertThat(balance(from)).isEqualTo(1_000);

		assertThat(post("/transfers", siti, "k1", body.formatted("a\\ud83d\\ude00")).status()).as("a whole emoji").isEqualTo(201);
		assertThat(post("/transfers", siti, "k1", body.formatted("a\\ud83d\\ude00")).status()).as("its retry").isEqualTo(201);
	}

	@Test
	void everyRequestNeedsAValidToken() {
		String body = transferBody(UUID.randomUUID(), UUID.randomUUID(), 1);
		Customer forged = new Customer(UUID.randomUUID(), newCustomer().token() + "x");

		for (Customer caller : new Customer[] { null, forged }) {
			Response response = post("/transfers", caller, "k", body);
			assertThat(response.status()).isEqualTo(401);
			assertThat(response.text("code")).isEqualTo("unauthenticated");
			assertThat(response.raw().headers().firstValue("Content-Type")).hasValue("application/problem+json");
		}
		assertThat(post("/auth/token", null, null, "{\"username\":\"nobody\",\"password\":\"x\"}").text("code"))
				.isEqualTo("wrong_credentials");
	}
}
