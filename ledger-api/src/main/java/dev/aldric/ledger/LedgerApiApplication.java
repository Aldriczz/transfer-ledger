package dev.aldric.ledger;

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
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@Import({ SecurityConfig.class, ApiErrors.class, TracingConfig.class, Migration.class, Redis.class,
		EndedTokens.class })
@OpenAPIDefinition(info = @Info(title = "Ledger API", version = "1",
		description = "Accounts, transfers, refunds and payouts in whole rupiah. Demo project with invented data."),
		security = @SecurityRequirement(name = "token"))
public class LedgerApiApplication {

	public static void main(String[] args) {
		if (Migration.ranInsteadOfTheService(args)) {
			return;
		}
		SpringApplication.run(LedgerApiApplication.class, args);
	}
}
