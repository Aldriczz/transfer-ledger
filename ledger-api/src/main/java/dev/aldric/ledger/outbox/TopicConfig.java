package dev.aldric.ledger.outbox;

import dev.aldric.common.TransferCompleted;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
class TopicConfig {

	/** Spring creates the topic at startup when Kafka is reachable and the topic is missing. */
	@Bean
	NewTopic transferCompleted() {
		return TopicBuilder.name(TransferCompleted.TOPIC).partitions(3).build();
	}
}
