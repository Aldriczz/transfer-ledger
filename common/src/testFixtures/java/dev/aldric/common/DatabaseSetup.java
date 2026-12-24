package dev.aldric.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

/** Runs db/setup.sql without psql, so the tests and the demo have the same users and rights as a real server. */
public final class DatabaseSetup {

	/** The databases exist only on this computer and only while a test or the demo runs. */
	public static final String PASSWORD = "only-on-this-computer";

	private DatabaseSetup() {
	}

	/** EmbeddedPostgres.getJdbcUrl puts a user into the address, and that one would win over the user of the service. */
	public static String url(int port, String database) {
		return "jdbc:postgresql://localhost:" + port + "/" + database;
	}

	public static void run(DataSource administrator) throws SQLException, IOException {
		// Every module of this project runs in its own folder, one below the root.
		String script = Files.readString(Path.of("../db/setup.sql")).replaceAll("(?m)^--.*$", "")
				.replaceAll(":'\\w+'", "'" + PASSWORD + "'");
		try (Connection connection = administrator.getConnection(); Statement sql = connection.createStatement()) {
			// One by one, because PostgreSQL does not create a database together with anything else.
			for (String statement : script.split(";")) {
				if (!statement.isBlank()) {
					sql.execute(statement);
				}
			}
		}
	}
}
