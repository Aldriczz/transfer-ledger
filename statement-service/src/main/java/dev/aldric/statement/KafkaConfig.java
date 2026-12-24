package dev.aldric.statement;

import dev.aldric.common.TransferCompleted;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

@Configuration
class KafkaConfig {

	static final String DEAD_LETTER_TOPIC = TransferCompleted.TOPIC + "-dlt";

	/** The ledger creates this topic too. Whichever service starts first creates it. */
	@Bean
	NewTopic transferCompleted() {
		return TopicBuilder.name(TransferCompleted.TOPIC).partitions(3).build();
	}

	/** A bad event keeps its partition number, so this topic needs as many partitions as the other one. */
	@Bean
	NewTopic deadLetterTopic() {
		return TopicBuilder.name(DEAD_LETTER_TOPIC).partitions(3).build();
	}

	/**
	 * Two kinds of failure need opposite treatment. An event that can never work goes to the dead-letter
	 * topic at once. Anything else, such as a database that is away, is tried again until it works,
	 * because skipping a good event would leave a gap in a statement.
	 */
	@Bean
	DefaultErrorHandler errorHandler(KafkaTemplate<String, String> kafka) {
		ExponentialBackOff retryForever = new ExponentialBackOff(500, 2);
		retryForever.setMaxInterval(10_000);
		DefaultErrorHandler handler = new DefaultErrorHandler(new DeadLetterPublishingRecoverer(kafka), retryForever);
		handler.addNotRetryableExceptions(JacksonException.class, InvalidEventException.class,
				DataIntegrityViolationException.class);
		return handler;
	}
}
