package dev.aldric.statement;

import dev.aldric.common.ApiErrors;
import dev.aldric.common.EndedTokens;
import dev.aldric.common.Migration;
import dev.aldric.common.Redis;
import dev.aldric.common.SecurityConfig;
import dev.aldric.common.TracingConfig;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import({ SecurityConfig.class, ApiErrors.class, TracingConfig.class, Migration.class, Redis.class,
		EndedTokens.class })
@OpenAPIDefinition(info = @Info(title = "Statement service", version = "1",
		description = "Account statements, built from the ledger's events. Uses the token from the ledger API."),
		security = @SecurityRequirement(name = "token"))
public class StatementServiceApplication {

	public static void main(String[] args) {
		if (Migration.ranInsteadOfTheService(args)) {
			return;
		}
		SpringApplication.run(StatementServiceApplication.class, args);
	}
}
