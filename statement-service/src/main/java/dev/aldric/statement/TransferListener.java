package dev.aldric.statement;

import java.time.ZoneOffset;

import dev.aldric.common.TransferCompleted;
import dev.aldric.common.TransferCompleted.Side;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Turns each event into two statement lines. KafkaConfig decides what happens when this throws. */
@Component
class TransferListener {

	private static final Logger log = LoggerFactory.getLogger(TransferListener.class);

	private final JdbcClient db;
	private final JsonMapper json;

	TransferListener(JdbcClient db, JsonMapper json) {
		this.db = db;
		this.json = json;
	}

	/** Kafka marks the message as done only after this returns, so a crash halfway means it is read again. */
	@KafkaListener(topics = TransferCompleted.TOPIC)
	@Transactional
	public void onMessage(ConsumerRecord<String, String> message) {
		TransferCompleted event = parse(message.value());
		int added = addLine(event, event.from(), event.to(), -event.amount())
				+ addLine(event, event.to(), event.from(), event.amount());
		log.atInfo().addKeyValue("transferId", event.transferId()).addKeyValue("duplicate", added == 0)
				.log("event handled");
	}

	private TransferCompleted parse(String value) {
		TransferCompleted event = value == null ? null : json.readValue(value, TransferCompleted.class);
		if (event == null) {
			throw new InvalidEventException("the message is empty");
		}
		return event;
	}

	private int addLine(TransferCompleted event, Side account, Side counterparty, long amount) {
		return db.sql("""
				INSERT INTO statement_lines (account_id, posting_id, transfer_id, owner_id, counterparty_account_id,
				                             amount, balance_after, description, occurred_at)
				VALUES (:account, :posting, :transfer, :owner, :counterparty, :amount, :balance, :description, :occurredAt)
				ON CONFLICT (account_id, posting_id) DO NOTHING""")
				.param("account", account.accountId())
				.param("posting", account.postingId())
				.param("transfer", event.transferId())
				.param("owner", account.ownerId())
				.param("counterparty", counterparty.accountId())
				.param("amount", amount)
				.param("balance", account.balanceAfter())
				.param("description", event.description())
				.param("occurredAt", event.occurredAt().atOffset(ZoneOffset.UTC))
				.update();
	}
}
