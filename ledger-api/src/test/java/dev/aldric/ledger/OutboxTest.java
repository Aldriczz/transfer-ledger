package dev.aldric.ledger;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import dev.aldric.common.TransferCompleted;
import dev.aldric.ledger.outbox.Outbox;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@DirtiesContext
class OutboxTest extends LedgerTest {

	private static final EmbeddedKafkaKraftBroker KAFKA = startKafka();

	@Autowired
	Outbox outbox;

	@Autowired
	KafkaTemplate<String, String> kafka;

	@DynamicPropertySource
	static void kafkaAddress(DynamicPropertyRegistry settings) {
		settings.add("spring.kafka.bootstrap-servers", KAFKA::getBrokersAsString);
		settings.add("spring.kafka.producer.properties.max.block.ms", () -> "1000");
		settings.add("spring.kafka.producer.properties.request.timeout.ms", () -> "1000");
		settings.add("spring.kafka.producer.properties.delivery.timeout.ms", () -> "2000");
	}

	private static EmbeddedKafkaKraftBroker startKafka() {
		EmbeddedKafkaKraftBroker kafka = new EmbeddedKafkaKraftBroker(1, 3);
		kafka.afterPropertiesSet();
		return kafka;
	}

	@AfterAll
	static void stopKafka() {
		KAFKA.destroy();
	}

	@Test
	void transferAndOutboxRowCommitTogether() {
		Customer siti = newCustomer();
		UUID from = newAccount(siti, 10_000);
		UUID to = newAccount(newCustomer(), 0);

		db.sql("ALTER TABLE outbox RENAME TO outbox_broken").update();
		try {
			assertThat(transfer(siti, "k1", from, to, 1_000).status()).isEqualTo(500);
		}
		finally {
			db.sql("ALTER TABLE outbox_broken RENAME TO outbox").update();
		}

		assertThat(balance(from)).isEqualTo(10_000);
		assertThat(count("SELECT count(*) FROM transfers WHERE requested_by = ?", siti.id())).isZero();
		// The failed attempt left nothing behind, so the client can retry with the same key.
		assertThat(transfer(siti, "k1", from, to, 1_000).status()).isEqualTo(201);
	}

	@Test
	void transfersSucceedWhileKafkaIsDownAndEventsArriveLater() {
		while (outbox.publishPending() > 0) {
			// Other tests left events behind. Send them first.
		}
		KAFKA.getCluster().brokers().get(0).shutdown();

		Customer siti = newCustomer();
		UUID from = newAccount(siti, 10_000);
		UUID to = newAccount(newCustomer(), 0);
		List<String> transfers = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			Response response = transfer(siti, "k" + i, from, to, 1_000);
			assertThat(response.status()).isEqualTo(201);
			transfers.add(response.text("id"));
		}
		assertThat(outbox.publishPending()).as("nothing is sent while Kafka is down").isZero();
		long waiting = count("SELECT count(*) FROM outbox WHERE published_at IS NULL");
		assertThat(waiting).as("three transfers and the opening balance").isEqualTo(4);

		KAFKA.getCluster().brokers().get(0).startup();

		// The client needs a moment to notice that Kafka is back, as it does in production.
		await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
			outbox.publishPending();
			assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isZero();
		});
		assertThat(outbox.publishPending()).as("a sent event is not sent again").isZero();

		List<ConsumerRecord<String, String>> records = readAll();
		assertThat(records).extracting(ConsumerRecord::key).containsAll(transfers);
		TransferCompleted event = records.stream().filter(r -> r.key().equals(transfers.get(0))).findFirst()
				.map(r -> JsonMapper.shared().readValue(r.value(), TransferCompleted.class)).orElseThrow();
		assertThat(event.amount()).isEqualTo(1_000);
		assertThat(event.from().accountId()).isEqualTo(from);
		assertThat(event.from().ownerId()).isEqualTo(siti.id());
		assertThat(event.from().balanceAfter()).isEqualTo(9_000);
		assertThat(event.to().accountId()).isEqualTo(to);
		assertThat(event.to().balanceAfter()).isEqualTo(1_000);
	}

	@Test
	void theTraceOfTheRequestTravelsWithTheEvent() {
		Customer siti = newCustomer();
		UUID transfer = UUID.fromString(transfer(siti, "k1", newAccount(siti, 10_000), newAccount(newCustomer(), 0), 1_000).text("id"));
		String saved = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
		db.sql("UPDATE outbox SET traceparent = ? WHERE transfer_id = ?").params(saved, transfer).update();

		await().atMost(Duration.ofSeconds(30)).until(() -> {
			outbox.publishPending();
			return count("SELECT count(*) FROM outbox WHERE published_at IS NULL") == 0;
		});

		ConsumerRecord<String, String> event = readAll().stream().filter(r -> r.key().equals(transfer.toString()))
				.findFirst().orElseThrow();
		String received = new String(event.headers().lastHeader("traceparent").value(), StandardCharsets.UTF_8);
		assertThat(received).startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-").isNotEqualTo(saved);
	}

	@Test
	void oneRunEmptiesALongQueueAndAnEventThatIsTooLargeDoesNotBlockTheOthers() {
		await().atMost(Duration.ofSeconds(30)).until(() -> {
			outbox.publishPending();
			return count("SELECT count(*) FROM outbox WHERE published_at IS NULL") == 0;
		});
		UUID tooLarge = UUID.randomUUID();
		db.sql("INSERT INTO outbox (transfer_id, payload) VALUES (?, repeat('x', 2000000))").param(tooLarge).update();
		db.sql("INSERT INTO outbox (transfer_id, payload) SELECT gen_random_uuid(), 'long queue' FROM generate_series(1, 350)").update();
		try {
			for (int i = 0; i < 5; i++) {
				outbox.publishPending();
			}
			assertThat(db.sql("SELECT transfer_id FROM outbox WHERE published_at IS NULL").query(UUID.class).list())
					.containsExactly(tooLarge);
		}
		finally {
			db.sql("DELETE FROM outbox WHERE transfer_id = ?").param(tooLarge).update();
		}
	}

	/** A too large message fails before it is sent. Here Kafka itself refuses it, and the answer arrives later. */
	@Test
	void anEventThatKafkaRefusesIsNotMarkedAsSent() throws Exception {
		await().atMost(Duration.ofSeconds(30)).until(() -> {
			outbox.publishPending();
			return count("SELECT count(*) FROM outbox WHERE published_at IS NULL") == 0;
		});
		UUID refused = UUID.randomUUID();
		UUID accepted = UUID.randomUUID();
		setLargestMessage("10000");
		try {
			db.sql("INSERT INTO outbox (transfer_id, payload) VALUES (?, repeat('x', 50000)), (?, 'small')")
					.params(refused, accepted).update();
			await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
				outbox.publishPending();
				assertThat(db.sql("SELECT transfer_id FROM outbox WHERE published_at IS NULL").query(UUID.class).list())
						.containsExactly(refused);
			});
		}
		finally {
			db.sql("DELETE FROM outbox WHERE transfer_id = ?").param(refused).update();
			setLargestMessage("1048588");
		}
	}

	private void setLargestMessage(String bytes) throws Exception {
		ConfigResource topic = new ConfigResource(ConfigResource.Type.TOPIC, TransferCompleted.TOPIC);
		try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBrokersAsString()))) {
			admin.incrementalAlterConfigs(Map.of(topic, List.of(new AlterConfigOp(
					new ConfigEntry("max.message.bytes", bytes), AlterConfigOp.OpType.SET)))).all().get();
		}
		// The broker applies the change a moment later.
		boolean small = bytes.length() < 6;
		await().atMost(Duration.ofSeconds(20)).until(() -> {
			try {
				kafka.send(TransferCompleted.TOPIC, "probe", "x".repeat(50_000)).get();
				return !small;
			}
			catch (ExecutionException e) {
				return small;
			}
		});
	}

	@Test
	void onlyOldEventsThatWereSentAreDeleted() {
		UUID old = outboxRow("now() - interval '25 hours'");
		UUID recent = outboxRow("now() - interval '23 hours'");
		UUID unsent = outboxRow("NULL");

		outbox.deleteOld();

		assertThat(db.sql("SELECT transfer_id FROM outbox WHERE transfer_id IN (?, ?, ?)").params(old, recent, unsent)
				.query(UUID.class).list()).containsExactlyInAnyOrder(recent, unsent);
		db.sql("DELETE FROM outbox WHERE transfer_id = ?").param(unsent).update();
	}

	private UUID outboxRow(String publishedAt) {
		UUID id = UUID.randomUUID();
		db.sql("INSERT INTO outbox (transfer_id, payload, created_at, published_at) VALUES (?, 'old', now() - interval '30 days', "
				+ publishedAt + ")").param(id).update();
		return id;
	}

	/** Reads the topic from the start until no more messages arrive for two seconds. */
	private static List<ConsumerRecord<String, String>> readAll() {
		Map<String, Object> settings = KafkaTestUtils.consumerProps(KAFKA, "test", false);
		settings.put("key.deserializer", StringDeserializer.class);
		settings.put("value.deserializer", StringDeserializer.class);
		settings.put("auto.offset.reset", "earliest");
		List<ConsumerRecord<String, String>> all = new ArrayList<>();
		try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<String, String>(settings).createConsumer()) {
			consumer.subscribe(List.of(TransferCompleted.TOPIC));
			ConsumerRecords<String, String> batch;
			while (!(batch = consumer.poll(Duration.ofSeconds(2))).isEmpty() || all.isEmpty()) {
				batch.forEach(all::add);
			}
		}
		return all;
	}
}
