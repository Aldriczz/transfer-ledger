package dev.aldric.statement;

import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.aldric.common.ApiException;
import dev.aldric.common.TransferCompleted;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Keeps the events that could not be read until an operator has sent them again or closed them. */
@Component
class DeadLetters {

	/** {@code message} is cut after 1,000 characters. */
	record DeadLetter(long id, Instant failedAt, String key, String message, String problem) {
	}

	private record Stored(long id, String messageKey, byte[] message) {
	}

	private static final int AT_ONCE = 100;

	private final JdbcClient db;
	private final KafkaTemplate<String, String> kafka;

	DeadLetters(JdbcClient db, KafkaTemplate<String, String> kafka, MeterRegistry metrics) {
		this.db = db;
		this.kafka = kafka;
		Gauge.builder("statement.dead.letters", this, DeadLetters::count)
				.description("Events that could not be read and that nobody has dealt with")
				.register(metrics);
	}

	@KafkaListener(topics = KafkaConfig.DEAD_LETTER_TOPIC, groupId = "statement-dead-letters", concurrency = "1")
	public void store(ConsumerRecord<String, String> message) {
		db.sql("""
				INSERT INTO dead_letters (kafka_partition, kafka_offset, failed_at, message_key, message, problem)
				VALUES (:partition, :offset, :failedAt, :key, :message, :problem)
				ON CONFLICT DO NOTHING""")
				.param("partition", message.partition())
				.param("offset", message.offset())
				.param("failedAt", Instant.ofEpochMilli(message.timestamp()).atOffset(ZoneOffset.UTC))
				.param("key", message.key() == null ? null : forDatabase(message.key()), Types.VARCHAR)
				.param("message", message.value() == null ? null : message.value().getBytes(StandardCharsets.UTF_8), Types.BINARY)
				.param("problem", problem(message))
				.update();
	}

	List<DeadLetter> open() {
		return db.sql("""
				SELECT id, failed_at, message_key AS key, message, problem FROM dead_letters
				WHERE closed_at IS NULL ORDER BY id LIMIT :limit""")
				.param("limit", AT_ONCE)
				.query((row, number) -> new DeadLetter(row.getLong("id"), row.getTimestamp("failed_at").toInstant(),
						row.getString("key"), shortened(row.getBytes("message")), row.getString("problem")))
				.list();
	}

	/**
	 * Sends the event to the normal topic, as if it were new. A repeat changes nothing there, and an event that
	 * fails again comes back as a new dead letter. A crash before the commit only means that it is sent twice.
	 *
	 * @return false when there is no such open letter
	 */
	@Transactional
	public boolean resend(long id, UUID operator) {
		Optional<Stored> found = lock(id);
		if (found.isEmpty()) {
			return false;
		}
		Stored letter = found.get();
		try {
			kafka.send(TransferCompleted.TOPIC, letter.messageKey(),
					letter.message() == null ? null : new String(letter.message(), StandardCharsets.UTF_8)).get(10, TimeUnit.SECONDS);
		}
		catch (KafkaException | ExecutionException | TimeoutException e) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "kafka_unreachable", "Kafka did not take the event. It is still a dead letter.");
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "stopping", "This instance is stopping. Try again.");
		}
		close(id, operator, "RESENT", null);
		return true;
	}

	/**
	 * For an event that can never work. The row stays, with the name of the operator and the reason.
	 *
	 * @return false when there is no such open letter
	 */
	@Transactional
	public boolean drop(long id, UUID operator, String reason) {
		if (lock(id).isEmpty()) {
			return false;
		}
		close(id, operator, "DROPPED", reason);
		return true;
	}

	private Optional<Stored> lock(long id) {
		return db.sql("SELECT id, message_key, message FROM dead_letters WHERE id = :id AND closed_at IS NULL FOR UPDATE")
				.param("id", id).query(Stored.class).optional();
	}

	private void close(long id, UUID operator, String as, String note) {
		db.sql("UPDATE dead_letters SET closed_at = now(), closed_by = :operator, closed_as = :as, note = :note WHERE id = :id")
				.param("operator", operator)
				.param("as", as)
				.param("note", note, Types.VARCHAR)
				.param("id", id)
				.update();
	}

	private double count() {
		return db.sql("SELECT count(*) FROM dead_letters WHERE closed_at IS NULL").query(Long.class).single();
	}

	private static String problem(ConsumerRecord<String, String> message) {
		Header header = message.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_MESSAGE);
		String text = header == null ? "unknown" : forDatabase(new String(header.value(), StandardCharsets.UTF_8));
		return text.length() > 1_000 ? text.substring(0, 1_000) : text;
	}

	/** PostgreSQL does not accept this one character in a text. */
	private static String forDatabase(String text) {
		return text.replace('\0', ' ');
	}

	private static String shortened(byte[] message) {
		if (message == null) {
			return null;
		}
		String text = new String(message, StandardCharsets.UTF_8);
		return text.length() > 1_000 ? text.substring(0, 1_000) : text;
	}
}
