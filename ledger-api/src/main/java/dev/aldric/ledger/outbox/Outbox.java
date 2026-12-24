package dev.aldric.ledger.outbox;

import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.aldric.common.TransferCompleted;
import dev.aldric.ledger.tracing.StoredTrace;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Events wait in a table until Kafka has them. The row is written in the same transaction as the
 * transfer, so there is never a transfer without its event or an event without its transfer.
 */
@Component
public class Outbox {

	private static final Logger log = LoggerFactory.getLogger(Outbox.class);
	private static final int BATCH_SIZE = 100;

	private record Row(long id, UUID transferId, String payload, String traceparent) {
	}

	private final JdbcClient db;
	private final KafkaTemplate<String, String> kafka;
	private final JsonMapper json;
	private final StoredTrace trace;
	private final TransactionTemplate transaction;
	private final Duration keepSent;

	Outbox(JdbcClient db, KafkaTemplate<String, String> kafka, JsonMapper json, StoredTrace trace, TransactionTemplate transaction,
			MeterRegistry metrics, @Value("${ledger.outbox.keep-sent}") Duration keepSent) {
		this.db = db;
		this.kafka = kafka;
		this.json = json;
		this.trace = trace;
		this.transaction = transaction;
		this.keepSent = keepSent;
		Gauge.builder("ledger.outbox.pending", this, Outbox::pendingEvents)
				.description("Events that are not in Kafka yet")
				.register(metrics);
		Gauge.builder("ledger.outbox.lag", this, Outbox::oldestPendingSeconds)
				.description("Age of the oldest event that is not in Kafka yet")
				.baseUnit("seconds")
				.register(metrics);
	}

	/** Call this inside the transaction that makes the change. */
	public void add(TransferCompleted event) {
		db.sql("INSERT INTO outbox (transfer_id, payload, traceparent) VALUES (:transfer, :payload, :traceparent)")
				.param("transfer", event.transferId())
				.param("payload", json.writeValueAsString(event))
				.param("traceparent", trace.current(), Types.VARCHAR)
				.update();
	}

	/**
	 * Sends waiting events and marks each one after Kafka confirms it. A crash between those two steps
	 * sends the event again later, so consumers must accept duplicates.
	 *
	 * @return how many events were sent
	 */
	@Scheduled(initialDelayString = "${ledger.outbox.poll-delay}", fixedDelayString = "${ledger.outbox.poll-delay}")
	public int publishPending() {
		int sent = 0;
		int batch;
		do {
			// Not @Transactional: a call within the same object would go past the proxy that starts the transaction.
			batch = transaction.execute(tx -> publishBatch());
			sent += batch;
		} while (batch == BATCH_SIZE);
		return sent;
	}

	// shortcut: one database connection stays open while a batch is sent, use change data capture (Debezium) if that hurts.
	private int publishBatch() {
		// SKIP LOCKED: with two instances running, each takes rows that the other is not sending.
		List<Row> rows = db.sql("""
				SELECT id, transfer_id, payload, traceparent
				FROM outbox
				WHERE published_at IS NULL
				ORDER BY id
				LIMIT :limit
				FOR UPDATE SKIP LOCKED""")
				.param("limit", BATCH_SIZE)
				.query(Row.class)
				.list();

		// First hand over all events, then wait. The Kafka client sends them together. Waiting after each
		// event costs its 5 ms collecting time (linger.ms) and a round trip every time.
		Map<Row, CompletableFuture<?>> sending = new LinkedHashMap<>();
		for (Row row : rows) {
			try {
				trace.continueFrom(row.traceparent(), "outbox publish", () -> sending.put(row,
						kafka.send(TransferCompleted.TOPIC, row.transferId().toString(), row.payload())));
			}
			catch (KafkaException e) {
				warn(row, e);
				if (e.getCause() instanceof org.apache.kafka.common.errors.TimeoutException) {
					// Kafka is away. Each further event would also wait for max.block.ms.
					break;
				}
			}
		}

		List<Long> confirmed = new ArrayList<>();
		for (Map.Entry<Row, CompletableFuture<?>> event : sending.entrySet()) {
			try {
				event.getValue().get(15, TimeUnit.SECONDS);
				confirmed.add(event.getKey().id());
				log.atInfo().addKeyValue("transferId", event.getKey().transferId()).log("event sent");
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
			catch (ExecutionException | TimeoutException e) {
				// The row stays unpublished. The next run tries it again.
				warn(event.getKey(), e);
			}
		}
		if (!confirmed.isEmpty()) {
			db.sql("UPDATE outbox SET published_at = now() WHERE id IN (:ids)").param("ids", confirmed).update();
		}
		return confirmed.size();
	}

	private static void warn(Row row, Exception e) {
		log.atWarn().addKeyValue("transferId", row.transferId()).addKeyValue("reason", e.toString())
				.log("event not sent, will retry");
	}

	/** Rows that Kafka has are only useful for looking into a problem, so they go after a while. */
	@Scheduled(initialDelay = 1, fixedDelay = 60, timeUnit = TimeUnit.MINUTES)
	public int deleteOld() {
		return db.sql("DELETE FROM outbox WHERE published_at < now() - :keep * interval '1 second'")
				.param("keep", keepSent.toSeconds())
				.update();
	}

	private double pendingEvents() {
		return db.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single();
	}

	private double oldestPendingSeconds() {
		return db.sql("SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0) FROM outbox WHERE published_at IS NULL")
				.query(Double.class).single();
	}
}
