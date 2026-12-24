package dev.aldric.ledger;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LoginLimitTest extends LedgerTest {

	@Test
	void theSixthAttemptInAMinuteIsRefusedEvenWithTheRightPassword() {
		Customer siti = newCustomer();
		for (int i = 0; i < 5; i++) {
			assertThat(login(siti.id(), "wrong").status()).isEqualTo(401);
		}
		Response blocked = login(siti.id(), "test-password");
		assertThat(blocked.status()).isEqualTo(429);
		assertThat(blocked.text("code")).isEqualTo("too_many_attempts");
		assertThat(blocked.raw().headers().firstValueAsLong("Retry-After").getAsLong()).isBetween(1L, 60L);
	}

	@Test
	void theRightPasswordEndsTheCount() {
		Customer siti = newCustomer();
		for (int i = 0; i < 3; i++) {
			for (int j = 0; j < 4; j++) {
				assertThat(login(siti.id(), "wrong").status()).isEqualTo(401);
			}
			assertThat(login(siti.id(), "test-password").status()).isEqualTo(200);
		}
	}

	@Test
	void parallelGuessesDoNotGetMoreAttempts() throws Exception {
		Customer siti = newCustomer();
		List<Response> responses = atTheSameTime(Collections.nCopies(30, () -> login(siti.id(), "wrong")));
		assertThat(responses.stream().filter(r -> r.status() == 401)).hasSize(5);
		assertThat(responses.stream().filter(r -> r.status() == 429)).hasSize(25);
	}

	@Test
	void anUnknownNameIsLimitedInTheSameWay() {
		UUID nobody = UUID.randomUUID();
		for (int i = 0; i < 5; i++) {
			assertThat(login(nobody, "wrong").status()).isEqualTo(401);
		}
		assertThat(login(nobody, "wrong").status()).isEqualTo(429);
	}

	private Response login(UUID username, String password) {
		return post("/auth/token", null, null, "{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password));
	}
}
