package dev.aldric.ledger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import dev.aldric.common.LocalRedis;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Two instances of the service that share one real Redis. */
@EnabledIf(value = "dev.aldric.common.LocalRedis#isRunning", disabledReason = LocalRedis.WHY_SKIPPED)
@DirtiesContext
class RedisTest extends LedgerTest {

	private static ConfigurableApplicationContext second;

	@Autowired
	ConfigurableApplicationContext first;
	@Autowired
	StringRedisTemplate redis;

	@DynamicPropertySource
	static void withRedis(DynamicPropertyRegistry settings) {
		settings.add("spring.data.redis.url", () -> LocalRedis.URL);
		settings.add("limits.changes-per-customer", () -> "20");
	}

	@BeforeEach
	void emptyRedisAndASecondInstance() {
		redis.execute((RedisCallback<Void>) connection -> {
			connection.serverCommands().flushAll();
			return null;
		});
		if (second == null) {
			second = new SpringApplicationBuilder(LedgerApiApplication.class).initializers(context -> context.getEnvironment()
					.getPropertySources().addFirst(first.getEnvironment().getPropertySources().get("Dynamic Test Properties")))
					.run("--server.port=0");
		}
	}

	@AfterAll
	static void stop() {
		if (second != null) {
			second.close();
		}
	}

	@Test
	void theInstancesCountSignInsTogether() throws Exception {
		Customer siti = newCustomer();
		String wrong = "{\"username\":\"%s\",\"password\":\"wrong\"}".formatted(siti.id());
		for (int i = 0; i < 3; i++) {
			assertThat(post("/auth/token", null, null, wrong).status()).isEqualTo(401);
		}
		for (int i = 0; i < 2; i++) {
			assertThat(onSecond("POST", "/auth/token", null, wrong).statusCode()).isEqualTo(401);
		}
		Response refused = post("/auth/token", null, null, wrong);
		assertThat(refused.status()).isEqualTo(429);
		assertThat(refused.raw().headers().firstValueAsLong("Retry-After").getAsLong()).isBetween(50L, 60L);
		assertThat(onSecond("POST", "/auth/token", null, wrong).statusCode()).isEqualTo(429);

		String key = "limit:sign-in-user:" + siti.id();
		assertThat(redis.getExpire(key)).as("the count ends by itself").isBetween(50L, 60L);
		redis.delete(key);
		assertThat(onSecond("POST", "/auth/token", null, wrong).statusCode()).as("a minute later").isEqualTo(401);
	}

	@Test
	void theInstancesCountChangesTogetherAndForEachCustomer() throws Exception {
		Customer siti = newCustomer();
		String account = "{\"name\":\"test\"}";
		for (int i = 0; i < 10; i++) {
			assertThat(post("/accounts", siti, null, account).status()).isEqualTo(201);
			assertThat(onSecond("POST", "/accounts", siti, account).statusCode()).isEqualTo(201);
		}
		Response refused = post("/accounts", siti, null, account);
		assertThat(refused.status()).isEqualTo(429);
		assertThat(refused.text("code")).isEqualTo("too_many_requests");
		assertThat(onSecond("POST", "/accounts", siti, account).statusCode()).isEqualTo(429);
		assertThat(get("/accounts", siti).status()).as("reading is not limited").isEqualTo(200);
		assertThat(post("/accounts", newCustomer(), null, account).status()).as("somebody else").isEqualTo(201);
	}

	@Test
	void aLogoutEndsThisTokenEverywhereAndNoOther() throws Exception {
		Customer siti = newCustomer();
		Customer budi = newCustomer();
		assertThat(onSecond("GET", "/accounts", siti, "").statusCode()).isEqualTo(200);

		assertThat(post("/auth/logout", siti, null, "").status()).isEqualTo(204);
		assertThat(get("/accounts", siti).status()).isEqualTo(401);
		assertThat(onSecond("GET", "/accounts", siti, "").statusCode()).isEqualTo(401);
		assertThat(get("/accounts", budi).status()).isEqualTo(200);

		String entry = redis.keys("ended-token:*").iterator().next();
		assertThat(redis.getExpire(entry)).as("longer than the token, and not for ever").isBetween(31 * 60L, 33 * 60L);
	}

	/** Redis accepts the connection and says nothing, which is worse than refusing it. */
	@Test
	void aRedisThatHangsCostsOneRequestAMomentAndNotEveryRequest() {
		Customer siti = newCustomer();
		redis.execute((RedisCallback<Object>) connection -> connection.execute("CLIENT", "PAUSE".getBytes(), "3000".getBytes(), "ALL".getBytes()));

		assertThat(millisFor(siti)).as("the first one waits for the timeout").isBetween(150L, 1_000L);
		assertThat(millisFor(siti)).as("the next one does not ask").isLessThan(150);
		assertThat(post("/auth/logout", siti, null, "").status()).isEqualTo(503);

		await().atMost(Duration.ofSeconds(15)).until(() -> post("/auth/logout", siti, null, "").status() == 204);
		assertThat(get("/accounts", siti).status()).isEqualTo(401);
	}

	private long millisFor(Customer customer) {
		long start = System.nanoTime();
		assertThat(get("/accounts", customer).status()).isEqualTo(200);
		return Duration.ofNanos(System.nanoTime() - start).toMillis();
	}

	private static HttpResponse<String> onSecond(String method, String path, Customer caller, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:"
				+ second.getEnvironment().getProperty("local.server.port") + path))
				.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
		if (caller != null) {
			request.header("Authorization", "Bearer " + caller.token());
		}
		try (HttpClient http = HttpClient.newHttpClient()) {
			return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		}
	}
}
