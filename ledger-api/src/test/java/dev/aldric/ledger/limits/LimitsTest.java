package dev.aldric.ledger.limits;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;

import dev.aldric.common.Redis;
import dev.aldric.common.TooManyRequestsException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** How one instance counts while Redis is away. RedisTest has the tests with Redis. */
class LimitsTest {

	private Instant now = Instant.parse("2026-01-01T00:00:00Z");

	private final Redis away = new Redis(null, new SimpleMeterRegistry()) {
		@Override
		public <T> Optional<T> ask(Function<StringRedisTemplate, T> question) {
			return Optional.empty();
		}
	};
	private final Limits limits = new Limits(away, () -> now, 2, 4, 3);

	@Test
	void aLimitEndsAfterAMinuteAndSaysHowLongToWait() {
		limits.countSignIn("10.0.0.1", "siti");
		now = now.plusSeconds(20);
		limits.countSignIn("10.0.0.1", "siti");
		TooManyRequestsException refused = refused("10.0.0.1", "siti");
		assertThat(refused.code()).isEqualTo("too_many_attempts");
		assertThat(refused.waitSeconds()).as("the minute began with the first attempt").isEqualTo(40);

		now = now.plusSeconds(40);
		assertThatCode(() -> limits.countSignIn("10.0.0.1", "siti")).doesNotThrowAnyException();
	}

	@Test
	void oneAddressCannotTryManyNames() {
		for (int i = 0; i < 4; i++) {
			limits.countSignIn("10.0.0.1", "name" + i);
		}
		assertThat(refused("10.0.0.1", "another").getMessage()).contains("address");
		assertThatCode(() -> limits.countSignIn("10.0.0.2", "another")).as("somebody else").doesNotThrowAnyException();
	}

	@Test
	void aCorrectPasswordForgetsTheAttemptsOfTheNameButNotOfTheAddress() {
		for (int i = 0; i < 4; i++) {
			limits.countSignIn("10.0.0.1", "siti");
			limits.forgetSignIns("siti");
		}
		assertThat(refused("10.0.0.1", "siti").getMessage()).contains("address");
	}

	@Test
	void eachCustomerHasHisOwnLimitForChanges() {
		for (int i = 0; i < 3; i++) {
			limits.countChange("siti");
		}
		assertThat(catchThrowableOfType(TooManyRequestsException.class, () -> limits.countChange("siti")).code())
				.isEqualTo("too_many_requests");
		assertThatCode(() -> limits.countChange("budi")).doesNotThrowAnyException();
	}

	@Test
	void countsThatAreOverAreForgottenAndOthersStay() {
		limits.countSignIn("10.0.0.1", "old");
		now = now.plusSeconds(59);
		limits.countSignIn("10.0.0.2", "siti");
		limits.countSignIn("10.0.0.2", "siti");
		now = now.plusSeconds(2);
		limits.deleteOld();
		assertThat(refused("10.0.0.2", "siti")).isNotNull();
	}

	private TooManyRequestsException refused(String address, String username) {
		return catchThrowableOfType(TooManyRequestsException.class, () -> limits.countSignIn(address, username));
	}
}
