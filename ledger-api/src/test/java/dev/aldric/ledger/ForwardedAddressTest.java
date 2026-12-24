package dev.aldric.ledger;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** On Kubernetes, Spring Boot believes these headers unless it is told not to. */
@DirtiesContext
class ForwardedAddressTest extends LedgerTest {

	@DynamicPropertySource
	static void onKubernetes(DynamicPropertyRegistry settings) {
		settings.add("spring.main.cloud-platform", () -> "kubernetes");
		settings.add("limits.sign-ins-per-address", () -> "3");
	}

	@Test
	void anInventedAddressDoesNotAvoidTheLimit() {
		for (int i = 0; i < 3; i++) {
			assertThat(login("203.0.113." + i).status()).isEqualTo(401);
		}
		Response refused = login("203.0.113.99");
		assertThat(refused.status()).isEqualTo(429);
		assertThat(refused.text("detail")).contains("address");
	}

	/** Each time another name, so that only the limit for the address can refuse it. */
	private Response login(String inventedAddress) {
		return post("/auth/token", null, null, "{\"username\":\"%s\",\"password\":\"wrong\"}".formatted(UUID.randomUUID()),
				"X-Forwarded-For", inventedAddress);
	}
}
