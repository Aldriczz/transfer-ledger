package dev.aldric.statement;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;

import javax.sql.DataSource;

import dev.aldric.common.ApiException;
import dev.aldric.common.DatabaseSetup;
import dev.aldric.common.EndedTokens;
import dev.aldric.common.LocalRedis;
import dev.aldric.common.Migration;
import dev.aldric.common.TransferCompleted;
import dev.aldric.common.TransferCompleted.Side;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Runs the service against a real PostgreSQL and a Kafka broker inside the test process. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@EmbeddedKafka(partitions = 3)
@DirtiesContext
class StatementTest {

	private static final EmbeddedPostgres POSTGRES = startPostgres();
	static final LedgerStub LEDGER = new LedgerStub();
	private static final JsonMapper JSON = JsonMapper.shared();

	@LocalServerPort
	int port;

	private static final DataSource ADMINISTRATOR = POSTGRES.getDatabase("postgres", "statements");

	/** Not the user of the service, who may do much less. */
	final JdbcClient db = JdbcClient.create(ADMINISTRATOR);
	final TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(ADMINISTRATOR));

	/** With the rights that the service has. */
	@Autowired
	JdbcClient service;
	@Autowired
	KafkaTemplate<String, String> kafka;

	@Autowired
	EmbeddedKafkaBroker broker;
	@Autowired
	DeadLetters deadLetters;
	@Autowired
	EndedTokens endedTokens;
	@Autowired
	JwtDecoder decoder;

	private final UUID siti = UUID.randomUUID();
	private final UUID account = UUID.randomUUID();

	private static EmbeddedPostgres startPostgres() {
		try {
			EmbeddedPostgres postgres = EmbeddedPostgres.start();
			DatabaseSetup.run(postgres.getPostgresDatabase());
			Migration.run(DatabaseSetup.url(postgres.getPort(), "statements"), "statement_owner", DatabaseSetup.PASSWORD,
					List.of("classpath:db/migration"));
			return postgres;
		}
		catch (IOException | SQLException e) {
			throw new IllegalStateException(e);
		}
	}

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry settings) {
		settings.add("DB_URL", () -> DatabaseSetup.url(POSTGRES.getPort(), "statements"));
		settings.add("DB_USER", () -> "statement_service");
		settings.add("DB_PASSWORD", () -> DatabaseSetup.PASSWORD);
		settings.add("LEDGER_URL", LEDGER::url);
		settings.add("spring.data.redis.url", () -> LocalRedis.isRunning() ? LocalRedis.URL : "redis://127.0.0.1:1");
	}

	@Test
	void anEventBecomesOneLineForEachAccount() throws Exception {
		TransferCompleted event = payment(1, 3_000, 7_000);
		send(event);

		JsonNode line = waitForLines(1).get(0);
		assertThat(line.path("amount").asLong()).isEqualTo(-3_000);
		assertThat(line.path("balanceAfter").asLong()).isEqualTo(7_000);
		assertThat(line.path("description").asString()).isEqualTo("rent");

		JsonNode other = statement(event.to().accountId(), event.to().ownerId(), "").path("lines").get(0);
		assertThat(other.path("amount").asLong()).isEqualTo(3_000);
		assertThat(other.path("counterpartyAccountId").asString()).isEqualTo(account.toString());
	}

	@Test
	void theTraceInTheMessageIsContinued() throws Exception {
		TransferCompleted event = payment(1, 3_000, 7_000);
		ProducerRecord<String, String> message = new ProducerRecord<>(TransferCompleted.TOPIC, JSON.writeValueAsString(event));
		String trace = "4bf92f3577b34da6a3ce929d0e0e4736";
		message.headers().add("traceparent", ("00-" + trace + "-00f067aa0ba902b7-01").getBytes(StandardCharsets.UTF_8));
		// A plain producer. Spring's own would replace the header with a trace of its own.
		try (Producer<String, String> producer = kafka.getProducerFactory().createNonTransactionalProducer()) {
			producer.send(message).get();
		}

		await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(FinishedSpans.TRACE_IDS).contains(trace));
	}

	@Test
	void aRepeatedEventIsIgnored() throws Exception {
		TransferCompleted first = payment(1, 3_000, 7_000);
		send(first);
		send(first);
		send(first);
		// This one goes to the same partition, so once it is visible the repeats have been handled too.
		sendWithKey(first.transferId().toString(), JSON.writeValueAsString(payment(2, 1_000, 6_000)));

		assertThat(waitForLines(2)).hasSize(2);
		assertThat(deadLetterKeys()).as("a repeat is normal, not an error").doesNotContain(first.transferId().toString());
	}

	@Test
	void eventsThatArriveOutOfOrderStillGiveAnOrderedStatement() throws Exception {
		send(payment(30, 1_000, 7_000));
		waitForLines(1);
		send(payment(10, 1_000, 9_000));
		send(payment(20, 1_000, 8_000));

		assertThat(waitForLines(3)).extracting(line -> line.path("balanceAfter").asLong())
				.containsExactly(7_000L, 8_000L, 9_000L);
		assertThat(statement(account, siti, "?limit=1&before=30").path("lines").get(0).path("balanceAfter").asLong())
				.as("second page").isEqualTo(8_000);
	}

	@Test
	void oneBlockedPartitionDoesNotStopTheOthers() {
		TransferCompleted blocked = payment(1, 1_000, 9_000);
		transaction.executeWithoutResult(tx -> {
			// The same line in an open transaction makes the listener wait for its end.
			db.sql("""
					INSERT INTO statement_lines (account_id, posting_id, transfer_id, owner_id, counterparty_account_id,
					                             amount, balance_after, description, occurred_at)
					VALUES (?, 1, ?, ?, ?, 1, 1, 'open', now())""")
					.params(account, blocked.transferId(), siti, UUID.randomUUID()).update();
			kafka.send(TransferCompleted.TOPIC, 0, "k", JSON.writeValueAsString(blocked));
			await().atMost(Duration.ofSeconds(30)).until(() -> db
					.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'").query(Long.class).single() == 1);

			for (int partition : new int[] { 1, 2 }) {
				for (int i = 0; i < 10; i++) {
					long posting = 100 - 2 * i - partition;
					kafka.send(TransferCompleted.TOPIC, partition, "k", JSON.writeValueAsString(payment(posting, 1_000, posting)));
				}
			}
			assertThat(waitForLines(20)).extracting(line -> line.path("balanceAfter").asLong())
					.as("written by two threads, still newest first").isSortedAccordingTo(java.util.Comparator.reverseOrder());
			tx.setRollbackOnly();
		});

		assertThat(waitForLines(21)).as("the blocked one comes last").hasSize(21);
	}

	@ParameterizedTest
	@ValueSource(strings = { "not json", "{}", "null", "[1,2]",
			"{\"transferId\":\"00000000-0000-0000-0000-000000000001\",\"amount\":-5}" })
	void anEventThatCanNeverWorkGoesToTheDeadLetterTopicAndDoesNotBlockOthers(String bad) throws Exception {
		String key = UUID.randomUUID().toString();
		sendWithKey(key, bad);
		sendWithKey(key, JSON.writeValueAsString(payment(1, 1_000, 9_000)));

		waitForLines(1);
		assertThat(deadLetterKeys()).contains(key);
	}

	@Test
	void anEventWithoutABalanceIsNotReadAsZero() throws Exception {
		TransferCompleted event = payment(1, 1_000, 9_000);
		String key = event.transferId().toString();
		sendWithKey(key, JSON.writeValueAsString(event).replaceAll(",\"balanceAfter\":\\d+", ""));

		await().atMost(Duration.ofSeconds(30)).until(() -> deadLetterKeys().contains(key));
	}

	/** The event was good, and the reader was not. After the repair it is sent again. */
	@Test
	void aDeadLetterCanBeSentAgainOnce() throws Exception {
		TransferCompleted event = payment(1, 1_000, 9_000);
		long id = newDeadLetter(event);
		assertThat(deadLetter(id).path("problem").asString()).isEqualTo("a mistake in the reader");

		assertThat(post("/operations/dead-letters/" + id + "/resend", "").statusCode()).isEqualTo(204);
		waitForLines(1);
		assertThat(deadLetter(id)).as("dealt with").isNull();
		assertThat(post("/operations/dead-letters/" + id + "/resend", "").statusCode()).isEqualTo(404);
	}

	@Test
	void anEventThatFailsAgainIsANewDeadLetterAndCanBeClosed() throws Exception {
		String key = "broken \0 key " + UUID.randomUUID();
		sendWithKey(key, "not json \0");
		JsonNode first = await().atMost(Duration.ofSeconds(30)).until(() -> deadLetterWithKey(key), letter -> letter != null);
		assertThat(first.path("message").asString()).isEqualTo("not json \0");
		assertThat(first.path("problem").asString()).isNotBlank();
		assertThat(get("/actuator/prometheus", null).body()).containsPattern("statement_dead_letters [1-9]");

		post("/operations/dead-letters/" + first.path("id") + "/resend", "");
		JsonNode again = await().atMost(Duration.ofSeconds(30)).until(() -> deadLetterWithKey(key), letter -> letter != null);
		assertThat(again.path("id").asLong()).isGreaterThan(first.path("id").asLong());

		String drop = "/operations/dead-letters/" + again.path("id") + "/drop";
		assertThat(post(drop, "{\"reason\":\"\"}").statusCode()).as("it needs a reason").isEqualTo(400);
		assertThat(post(drop, "{\"reason\":\"sent by a test\"}").statusCode()).isEqualTo(204);
		assertThat(deadLetterWithKey(key)).isNull();
		assertThat(db.sql("SELECT note FROM dead_letters WHERE id = ?").param(again.path("id").asLong()).query(String.class).single())
				.as("closed, not deleted").isEqualTo("sent by a test");
	}

	@Test
	void aRebuildAddsCorrectsAndRemovesLinesAndLeavesYoungOnesAlone() throws Exception {
		db.sql("DELETE FROM statement_lines").update();
		LEDGER.history.clear();
		// More than one page.
		for (long i = 1; i <= 1_500; i++) {
			LEDGER.history.put(i, historyLine(i, 10, i * 10));
		}
		LEDGER.historyThrough = 1_500;
		insertLine(3, 10, 30);
		insertLine(7, 10, 999);
		insertLine(1_400, 77, 14_000);
		UUID unknown = UUID.randomUUID();
		db.sql("UPDATE statement_lines SET account_id = ? WHERE posting_id = 3").param(unknown).update();
		insertLine(1_501, 10, 15_010);

		assertThat(rebuild()).isEqualTo("1500 checked, 1498 added, 2 corrected, 1 removed");
		assertThat(LEDGER.tokens).as("the ledger decides who may read it").allMatch(token -> token.startsWith("Bearer ey"));
		assertThat(db.sql("SELECT count(*) FROM statement_lines WHERE account_id = ? AND amount = 10 AND balance_after = posting_id * 10")
				.param(account).query(Long.class).single()).as("the 1,500 and the young one").isEqualTo(1_501);
		assertThat(rebuild()).as("nothing left to do").isEqualTo("1500 checked, 0 added, 0 corrected, 0 removed");
	}

	@Test
	void aRebuildWithoutTheLedgerChangesNothing() throws Exception {
		LEDGER.history.clear();
		insertLine(1, 10, 10);
		LEDGER.away = true;
		try {
			HttpResponse<String> response = post("/operations/statements/rebuild", "");
			assertThat(response.statusCode()).isEqualTo(502);
			assertThat(response.body()).contains("ledger_unreachable");
		}
		finally {
			LEDGER.away = false;
		}
		assertThat(statement(account, siti, "").path("lines")).hasSize(1);
	}

	@Test
	@EnabledIf(value = "dev.aldric.common.LocalRedis#isRunning", disabledReason = LocalRedis.WHY_SKIPPED)
	void aTokenThatWasEndedInTheLedgerIsRefusedHereToo() throws Exception {
		insertLine(1, 10, 10);
		String path = "/accounts/" + account + "/statement";
		String ended = LEDGER.token(siti, "customer");
		String other = LEDGER.token(siti, "customer");
		assertThat(send("GET", path, ended, "").statusCode()).isEqualTo(200);
		assertThat(endedTokens.end(decoder.decode(ended))).isTrue();
		assertThat(send("GET", path, ended, "").statusCode()).isEqualTo(401);
		assertThat(send("GET", path, other, "").statusCode()).isEqualTo(200);
	}

	@ParameterizedTest
	@CsvSource({ "GET, /operations/dead-letters", "POST, /operations/dead-letters/resend", "POST, /operations/dead-letters/1/resend",
			"POST, /operations/dead-letters/1/drop", "POST, /operations/statements/rebuild" })
	void onlyOperatorsRepair(String method, String path) throws Exception {
		String body = "{\"reason\":\"mine\"}";
		assertThat(send(method, path, LEDGER.token(siti, "customer"), body).statusCode()).isEqualTo(403);
		assertThat(send(method, path, null, body).statusCode()).isEqualTo(401);
	}

	/** Kafka does that after a crash between saving the letter and saying so. */
	@Test
	void aDeadLetterThatKafkaDeliversTwiceIsKeptOnce() {
		String key = "twice " + UUID.randomUUID();
		ConsumerRecord<String, String> letter = new ConsumerRecord<>(KafkaConfig.DEAD_LETTER_TOPIC, 0, System.nanoTime(), key, "not json");
		deadLetters.store(letter);
		deadLetters.store(letter);
		long id = db.sql("SELECT id FROM dead_letters WHERE message_key = ?").param(key).query(Long.class).single();
		assertThat(deadLetters.drop(id, siti, "sent by a test")).isTrue();
	}

	@Test
	void aDeadLetterStaysOpenWhenKafkaDoesNotTakeIt() {
		long id = newDeadLetter(payment(1, 1_000, 9_000));
		DefaultKafkaProducerFactory<String, String> nobody = new DefaultKafkaProducerFactory<>(Map.of("bootstrap.servers", "localhost:1",
				"max.block.ms", 500), new StringSerializer(), new StringSerializer());
		try {
			DeadLetters away = new DeadLetters(service, new KafkaTemplate<>(nobody), new SimpleMeterRegistry());
			assertThatThrownBy(() -> away.resend(id, siti)).isInstanceOf(ApiException.class).hasMessageContaining("still a dead letter");
		}
		finally {
			nobody.destroy();
		}
		assertThat(isOpen(id)).isTrue();
		db.sql("UPDATE dead_letters SET closed_at = now(), closed_by = ?, closed_as = 'DROPPED' WHERE id = ?").params(siti, id).update();
	}

	/** Two operators press the button at the same time, or one of them closes a letter meanwhile. */
	@Test
	void sendingAllAgainSkipsALetterThatSomebodyClosedMeanwhile() throws Exception {
		long closedByAnother = newDeadLetter(payment(1, 1_000, 9_000));
		long other = newDeadLetter(payment(2, 1_000, 8_000));
		try (var operator = Executors.newSingleThreadExecutor()) {
			Future<HttpResponse<String>> all = transaction.execute(tx -> {
				db.sql("UPDATE dead_letters SET closed_at = now(), closed_by = ?, closed_as = 'DROPPED' WHERE id = ?")
						.params(siti, closedByAnother).update();
				Future<HttpResponse<String>> call = operator.submit(() -> post("/operations/dead-letters/resend", ""));
				await().atMost(Duration.ofSeconds(30)).until(() -> db
						.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'").query(Long.class).single() == 1);
				return call;
			});
			assertThat(all.get().statusCode()).as(all.get().body()).isEqualTo(200);
		}
		assertThat(db.sql("SELECT closed_as FROM dead_letters WHERE id = ?").param(closedByAnother).query(String.class).single())
				.isEqualTo("DROPPED");
		assertThat(isOpen(other)).as("the ones after it are still sent").isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "TRUNCATE statement_lines", "DELETE FROM dead_letters", "UPDATE dead_letters SET message = NULL",
			"CREATE TABLE mine (id int)" })
	void theUserOfTheServiceMayNot(String sql) {
		assertThatThrownBy(() -> service.sql(sql).update()).rootCause().hasMessageContaining("permission denied");
	}

	private long newDeadLetter(TransferCompleted event) {
		return db.sql("""
				INSERT INTO dead_letters (kafka_partition, kafka_offset, failed_at, message_key, message, problem)
				VALUES (0, ?, now(), ?, ?, 'a mistake in the reader') RETURNING id""")
				.params(System.nanoTime(), event.transferId().toString(), JSON.writeValueAsBytes(event)).query(Long.class).single();
	}

	private boolean isOpen(long deadLetter) {
		return db.sql("SELECT closed_at IS NULL FROM dead_letters WHERE id = ?").param(deadLetter).query(Boolean.class).single();
	}

	private String rebuild() throws Exception {
		HttpResponse<String> response = post("/operations/statements/rebuild", "");
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		JsonNode result = JSON.readTree(response.body());
		return "%s checked, %s added, %s corrected, %s removed".formatted(result.path("checked"), result.path("added"),
				result.path("corrected"), result.path("removed"));
	}

	private String historyLine(long posting, long amount, long balanceAfter) {
		return """
				{"postingId":%d,"accountId":"%s","ownerId":"%s","transferId":"%s","counterpartyAccountId":"%s","amount":%d,
				 "balanceAfter":%d,"description":"it's \\"rent\\"","occurredAt":"2026-01-01T00:00:00.123456Z"}"""
				.formatted(posting, account, siti, new UUID(0, posting), new UUID(0, 1), amount, balanceAfter);
	}

	private void insertLine(long posting, long amount, long balanceAfter) {
		db.sql("""
				INSERT INTO statement_lines (account_id, posting_id, transfer_id, owner_id, counterparty_account_id,
				                             amount, balance_after, description, occurred_at)
				VALUES (?, ?, ?, ?, ?, ?, ?, 'it''s "rent"', '2026-01-01T00:00:00.123456Z')""")
				.params(account, posting, new UUID(0, posting), siti, new UUID(0, 1), amount, balanceAfter).update();
	}

	private JsonNode deadLetter(long id) throws Exception {
		return findDeadLetter(letter -> letter.path("id").asLong() == id);
	}

	private JsonNode deadLetterWithKey(String key) throws Exception {
		return findDeadLetter(letter -> letter.path("key").asString("").equals(key.replace('\0', ' ')));
	}

	private JsonNode findDeadLetter(Predicate<JsonNode> wanted) throws Exception {
		HttpResponse<String> response = send("GET", "/operations/dead-letters", LEDGER.token(siti, "operator"), "");
		assertThat(response.statusCode()).isEqualTo(200);
		for (JsonNode letter : JSON.readTree(response.body())) {
			if (wanted.test(letter)) {
				return letter;
			}
		}
		return null;
	}

	/** As an operator. */
	private HttpResponse<String> post(String path, String body) throws Exception {
		return send("POST", path, LEDGER.token(siti, "operator"), body);
	}

	@Test
	void aDatabaseFailureIsRetriedAndLosesNothing() throws Exception {
		db.sql("ALTER TABLE statement_lines RENAME TO statement_lines_broken").update();
		TransferCompleted event = payment(1, 1_000, 9_000);
		send(event);
		Thread.sleep(3_000);
		db.sql("ALTER TABLE statement_lines_broken RENAME TO statement_lines").update();

		waitForLines(1);
		assertThat(deadLetterKeys()).doesNotContain(event.transferId().toString());
	}

	@Test
	void onlyTheOwnerCanReadAStatement() throws Exception {
		send(payment(1, 1_000, 9_000));
		waitForLines(1);

		assertThat(get("/accounts/" + account + "/statement", UUID.randomUUID()).statusCode()).isEqualTo(403);
		assertThat(get("/accounts/" + account + "/statement", null).statusCode()).isEqualTo(401);
		assertThat(get("/accounts/" + UUID.randomUUID() + "/statement", siti).statusCode()).isEqualTo(404);
		HttpResponse<String> badPage = get("/accounts/" + account + "/statement?limit=0", siti);
		assertThat(badPage.statusCode()).isEqualTo(400);
		assertThat(JSON.readTree(badPage.body()).path("fields").propertyNames()).containsExactly("limit");
	}

	@Test
	void probesMetricsAndDocumentationAreAvailable() throws Exception {
		assertThat(get("/actuator/health/liveness", null).body()).contains("UP");
		assertThat(get("/actuator/health/readiness", null).body()).contains("UP");
		assertThat(get("/v3/api-docs", null).body()).contains("/accounts/{id}/statement");
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(get("/actuator/prometheus", null).body())
				.contains("kafka_consumer_fetch_manager_records_lag"));
	}

	@TestConfiguration
	static class FinishedSpans {

		static final Set<String> TRACE_IDS = ConcurrentHashMap.newKeySet();

		@Bean
		SpanProcessor rememberTraceIds() {
			return new SpanProcessor() {
				@Override
				public void onStart(Context parent, ReadWriteSpan span) {
				}

				@Override
				public boolean isStartRequired() {
					return false;
				}

				@Override
				public void onEnd(ReadableSpan span) {
					TRACE_IDS.add(span.getSpanContext().getTraceId());
				}

				@Override
				public boolean isEndRequired() {
					return true;
				}
			};
		}
	}

	private TransferCompleted payment(long postingId, long amount, long balanceAfter) {
		return new TransferCompleted(UUID.randomUUID(), amount, "rent", Instant.now(),
				new Side(account, siti, postingId, balanceAfter),
				new Side(UUID.randomUUID(), UUID.randomUUID(), postingId + 1, amount));
	}

	private void send(TransferCompleted event) throws Exception {
		sendWithKey(event.transferId().toString(), JSON.writeValueAsString(event));
	}

	private void sendWithKey(String key, String value) throws Exception {
		kafka.send(TransferCompleted.TOPIC, key, value).get();
	}

	private List<JsonNode> waitForLines(int count) {
		return await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until(() -> {
			List<JsonNode> lines = new ArrayList<>();
			statement(account, siti, "").path("lines").forEach(lines::add);
			return lines;
		}, lines -> lines.size() >= count);
	}

	private JsonNode statement(UUID accountId, UUID caller, String query) throws Exception {
		HttpResponse<String> response = get("/accounts/" + accountId + "/statement" + query, caller);
		assertThat(response.statusCode()).isEqualTo(200);
		return JSON.readTree(response.body());
	}

	private HttpResponse<String> get(String path, UUID caller) throws Exception {
		return send("GET", path, caller == null ? null : LEDGER.token(caller, "customer"), "");
	}

	private HttpResponse<String> send(String method, String path, String token, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		try (HttpClient http = HttpClient.newHttpClient()) {
			return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		}
	}

	private List<String> deadLetterKeys() {
		Map<String, Object> settings = KafkaTestUtils.consumerProps(broker, UUID.randomUUID().toString(), false);
		settings.put("key.deserializer", StringDeserializer.class);
		settings.put("value.deserializer", StringDeserializer.class);
		settings.put("auto.offset.reset", "earliest");
		List<String> keys = new ArrayList<>();
		try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<String, String>(settings).createConsumer()) {
			consumer.subscribe(List.of(KafkaConfig.DEAD_LETTER_TOPIC));
			// The first poll joins the group, so allow a few empty ones.
			for (int i = 0; i < 5; i++) {
				consumer.poll(Duration.ofSeconds(1)).forEach(record -> keys.add(record.key()));
			}
		}
		return keys;
	}
}
