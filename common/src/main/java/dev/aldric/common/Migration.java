package dev.aldric.common;

import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Changing the tables needs the owner of the database, and the service must not be able to do it.
 * So the same jar has two ways to run: "java -jar x.jar migrate" changes the tables and ends, and without
 * the word it is the service, which only looks whether every migration is there.
 */
@Configuration
public class Migration {

	/** @return true when the program was started only for this */
	public static boolean ranInsteadOfTheService(String[] args) {
		if (args.length == 0 || !args[0].equals("migrate")) {
			return false;
		}
		List<String> locations = new ArrayList<>(List.of("classpath:db/migration"));
		if ("demo".equals(System.getenv("SPRING_PROFILES_ACTIVE"))) {
			locations.add("classpath:db/demo");
		}
		run(System.getenv("DB_URL"), System.getenv("DB_OWNER_USER"), System.getenv("DB_OWNER_PASSWORD"), locations);
		return true;
	}

	public static void run(String url, String owner, String password, List<String> locations) {
		// Waits up to half a minute for a database that is still starting.
		Flyway.configure().dataSource(url, owner, password).connectRetries(5)
				.locations(locations.toArray(String[]::new)).failOnMissingLocations(false).load().migrate();
	}

	/** Without this, Spring Boot would try to migrate with the user of the service. */
	@Bean
	FlywayMigrationStrategy onlyCheck() {
		return Flyway::validate;
	}
}
