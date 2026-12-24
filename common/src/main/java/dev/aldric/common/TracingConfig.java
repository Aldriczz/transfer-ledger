package dev.aldric.common;

import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

@Configuration
public class TracingConfig {

	/** Health checks and the polling dashboard would bury the traces of real payments. */
	@Bean
	ObservationPredicate onlyCustomerRequests() {
		return (name, context) -> !(context instanceof ServerRequestObservationContext request)
				|| !request.getCarrier().getRequestURI().matches("/(actuator|operations)/.*");
	}
}
