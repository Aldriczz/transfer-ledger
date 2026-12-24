package dev.aldric.ledger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import dev.aldric.common.DatabaseSetup;
import dev.aldric.common.Migration;
import dev.aldric.common.SigningKeyFile;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Starts the whole service on a random port, against a real PostgreSQL that runs as a child process.
 * Kafka is not running here: its address points to a port where nothing listens.
 */
// Every customer of every test logs in from one address. Not a dynamic setting, so that a test can choose its own.
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "limits.sign-ins-per-address=1000000")
public abstract class LedgerTest {

	protected static final BankStub BANK = new BankStub();
	protected static final Path KEYS = signingKeys();
	private static final EmbeddedPostgres POSTGRES = startPostgres();
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final JsonMapper JSON = JsonMapper.shared();
	private static final String PASSWORD = "test-password";
	private static final String PASSWORD_HASH = new BCryptPasswordEncoder(4).encode(PASSWORD);

	@LocalServerPort
	int port;

	/** For preparing, damaging and checking data. The service itself uses another user, who may do much less. */
	protected static final DataSource ADMINISTRATOR = POSTGRES.getDatabase("postgres", "ledger");
	protected final JdbcClient db = JdbcClient.create(ADMINISTRATOR);
	/** Holds what {@link #db} does together. */
	protected final TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(ADMINISTRATOR));

	private static Path signingKeys() {
		try {
			Path folder = Files.createTempDirectory("signing-keys");
			SigningKeyFile.create(folder, Instant.now().minus(Duration.ofDays(1)));
			return folder;
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static EmbeddedPostgres startPostgres() {
		try {
			EmbeddedPostgres postgres = EmbeddedPostgres.start();
			prepare(postgres);
			return postgres;
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** The same users, rights and tables as on a real server. */
	static void prepare(EmbeddedPostgres postgres) {
		try {
			DatabaseSetup.run(postgres.getPostgresDatabase());
		}
		catch (SQLException | IOException e) {
			throw new IllegalStateException(e);
		}
		Migration.run(url(postgres), "ledger_owner", DatabaseSetup.PASSWORD, List.of("classpath:db/migration"));
	}

	/** Another database on the same server. */
	protected static String databaseUrl(String name) {
		return DatabaseSetup.url(POSTGRES.getPort(), name);
	}

	static String url(EmbeddedPostgres postgres) {
		return DatabaseSetup.url(postgres.getPort(), "ledger");
	}

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry settings) {
		settings.add("DB_URL", () -> url(POSTGRES));
		settings.add("DB_USER", () -> "ledger_service");
		settings.add("DB_PASSWORD", () -> DatabaseSetup.PASSWORD);
		settings.add("KAFKA_BOOTSTRAP_SERVERS", () -> "localhost:1");
		settings.add("AUTH_KEYS_FOLDER", KEYS::toString);
		// Nothing listens there. RedisTest has the tests with Redis.
		settings.add("REDIS_URL", () -> "redis://127.0.0.1:1");
		settings.add("BANK_URL", BANK::url);
		settings.add("BANK_API_KEY", () -> "only-for-tests");
		settings.add("spring.http.clients.read-timeout", () -> "1s");
		// Tests call the publisher and the payout worker themselves when they need them.
		settings.add("ledger.outbox.poll-delay", () -> "1h");
		settings.add("ledger.payouts.poll-delay", () -> "1h");
		settings.add("ledger.bank-statement.every", () -> "1h");
		settings.add("ledger.books-check.every", () -> "1h");
	}

	public record Response(int status, JsonNode body, HttpResponse<String> raw) {
		public String text(String field) {
			return body.path(field).asString();
		}
	}

	public record Customer(UUID id, String token) {
	}

	protected Customer newCustomer() {
		return newCustomer(false);
	}

	protected Customer newCustomer(boolean operator) {
		UUID id = UUID.randomUUID();
		db.sql("INSERT INTO customers (id, username, password_hash, is_operator) VALUES (?, ?, ?, ?)")
				.params(id, id.toString(), PASSWORD_HASH, operator)
				.update();
		Response login = post("/auth/token", null, null,
				"{\"username\":\"%s\",\"password\":\"%s\"}".formatted(id, PASSWORD));
		return new Customer(id, login.text("accessToken"));
	}

	/** Opens an account and pays the opening balance into it from a new funding account. */
	protected UUID newAccount(Customer owner, long balance) {
		UUID account = UUID.fromString(post("/accounts", owner, null, "{\"name\":\"test\"}").text("id"));
		if (balance > 0) {
			Customer operator = newCustomer(true);
			UUID funding = db.sql("INSERT INTO accounts (owner_id, name, may_go_negative) VALUES (?, 'funding', true) RETURNING id")
					.param(operator.id()).query(UUID.class).single();
			Response funded = transfer(operator, UUID.randomUUID().toString(), funding, account, balance);
			if (funded.status() != 201) {
				throw new IllegalStateException("funding failed: " + funded);
			}
		}
		return account;
	}

	protected long balance(UUID account) {
		return db.sql("SELECT balance FROM accounts WHERE id = ?").param(account).query(Long.class).single();
	}

	protected long count(String sql, Object... params) {
		return db.sql(sql).params(params).query(Long.class).single();
	}

	protected Response transfer(Customer caller, String key, UUID from, UUID to, long amount) {
		return post("/transfers", caller, key, transferBody(from, to, amount));
	}

	protected static String transferBody(UUID from, UUID to, Object amount) {
		return "{\"fromAccountId\":\"%s\",\"toAccountId\":\"%s\",\"amount\":%s}".formatted(from, to, amount);
	}

	protected Response post(String path, Customer caller, String idempotencyKey, String body, String... headers) {
		HttpRequest.Builder request = request(path, caller).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body));
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		if (headers.length > 0) {
			request.headers(headers);
		}
		return send(request.build());
	}

	protected Response get(String path, Customer caller) {
		return send(request(path, caller).build());
	}

	private HttpRequest.Builder request(String path, Customer caller) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
		if (caller != null) {
			request.header("Authorization", "Bearer " + caller.token());
		}
		return request;
	}

	private static Response send(HttpRequest request) {
		try {
			HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
			boolean json = response.headers().firstValue("Content-Type").orElse("").contains("json");
			return new Response(response.statusCode(), JSON.readTree(json ? response.body() : "{}"), response);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	/** Runs all calls on their own threads and releases them at the same moment. */
	protected static <T> List<T> atTheSameTime(List<Callable<T>> calls) throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		try (ExecutorService threads = Executors.newFixedThreadPool(calls.size())) {
			List<Future<T>> running = new ArrayList<>();
			for (Callable<T> call : calls) {
				running.add(threads.submit(() -> {
					start.await();
					return call.call();
				}));
			}
			start.countDown();
			List<T> results = new ArrayList<>();
			for (Future<T> one : running) {
				results.add(one.get());
			}
			return results;
		}
	}
}
