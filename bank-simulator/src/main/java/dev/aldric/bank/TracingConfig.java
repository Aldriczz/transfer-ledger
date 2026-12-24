package dev.aldric.bank;

import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

@Configuration
class TracingConfig {

	/** The ledger's dashboard asks for the summary every few seconds. Only payments are worth a trace. */
	@Bean
	ObservationPredicate onlyPayments() {
		return (name, context) -> !(context instanceof ServerRequestObservationContext request)
				|| request.getCarrier().getRequestURI().startsWith("/payments");
	}
}
