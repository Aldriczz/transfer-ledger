package dev.aldric.demo;

import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.Writer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Stream;

import dev.aldric.common.DatabaseSetup;
import dev.aldric.common.LocalRedis;
import dev.aldric.common.SigningKeyFile;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import kafka.server.KafkaConfig;
import kafka.server.KafkaRaftServer;
import kafka.tools.StorageTool;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.utils.Time;
import org.springframework.util.FileSystemUtils;

/**
 * Runs everything on one computer without Docker: PostgreSQL as a child process, Kafka inside this
 * process, and the services as child processes from the same jars that the containers use.
 * Jaeger shows the traces, if scripts/get-tools.sh has downloaded it.
 * All data is gone when it stops. Arguments: the ledger, statement and bank jars, the log and the tools folder,
 * the Jaeger configuration, and "load-test" to run without traces and without a limit for each customer.
 */
class Demo {

	private static final List<Process> SERVICES = new ArrayList<>();
	private static final String TRACES = "http://127.0.0.1:4318/v1/traces";
	/** The demo does not start it. Without it, it shows how the services do without Redis. */
	private static final String REDIS = LocalRedis.URL;

	public static void main(String[] args) throws Exception {
		File logs = new File(args[3]);
		logs.mkdirs();

		System.out.println("Starting PostgreSQL and Kafka ...");
		File temp = new File(System.getProperty("java.io.tmpdir"));
		File databaseFiles = new File(temp, "postgres-data");
		cleanUpLastRun(temp, databaseFiles);
		// This library turns both off to make tests fast. A commit must reach the disk, as on a real server,
		// or a load test would measure something that no ledger may do.
		EmbeddedPostgres postgres = EmbeddedPostgres.builder().setDataDirectory(databaseFiles)
				.setServerConfig("fsync", "on").setServerConfig("synchronous_commit", "on").start();
		DatabaseSetup.run(postgres.getPostgresDatabase());
		String kafka = startKafka(new File(temp, "kafka-data"));

		try {
			boolean loadTest = args[6].equals("load-test");
			String bankKey = UUID.randomUUID().toString();
			File keys = new File(temp, "signing-keys");
			FileSystemUtils.deleteRecursively(keys);
			SigningKeyFile.create(keys.toPath(), Instant.now());
			boolean tracing = !loadTest && startJaeger(new File(args[4]), new File(args[5]), logs);
			String ledgerDatabase = DatabaseSetup.url(postgres.getPort(), "ledger");
			String statementDatabase = DatabaseSetup.url(postgres.getPort(), "statements");

			start(args[2], "bank-simulator", Map.of("BANK_API_KEY", bankKey), tracing, logs);
			System.out.println("Creating the tables ...");
			migrate(args[0], "ledger", ledgerDatabase, logs);
			start(args[0], "ledger-api", Map.ofEntries(
					Map.entry("DB_URL", ledgerDatabase), Map.entry("DB_USER", "ledger_service"),
					Map.entry("DB_PASSWORD", DatabaseSetup.PASSWORD), Map.entry("KAFKA_BOOTSTRAP_SERVERS", kafka),
					Map.entry("REDIS_URL", REDIS), Map.entry("AUTH_KEYS_FOLDER", keys.getPath()),
					// The load test has only two customers. Their requests are still counted.
					Map.entry("LIMITS_CHANGES_PER_CUSTOMER", loadTest ? "100000000" : "600"),
					Map.entry("BANK_URL", "http://127.0.0.1:3202"), Map.entry("BANK_API_KEY", bankKey)), tracing, logs);
			migrate(args[1], "statement", statementDatabase, logs);
			start(args[1], "statement-service", Map.of(
					"DB_URL", statementDatabase, "DB_USER", "statement_service", "DB_PASSWORD", DatabaseSetup.PASSWORD,
					"KAFKA_BOOTSTRAP_SERVERS", kafka, "REDIS_URL", REDIS, "LEDGER_URL", "http://127.0.0.1:3200"),
					tracing, logs);
			waitUntilReady(3200);
			waitUntilReady(3201);
			waitUntilReady(3202);

			System.out.println("""

					Ready.
					  Operations page     http://localhost:3200/dashboard/index.html  (log in as operator)
					  Ledger API          http://localhost:3200/swagger-ui.html
					  Statement service   http://localhost:3201/swagger-ui.html
					  Traces              %s
					  Redis               %s
					  Customers           siti, budi, operator, operator2 (password: demo-password)
					  Try it              bash scripts/try-it.sh  (in a second terminal, Git Bash on Windows)
					  Steady traffic      bash scripts/traffic.sh
					  Logs                %s

					Press Enter to stop.
					""".formatted(loadTest ? "off" : tracing ? "http://localhost:16686" : "run scripts/get-tools.sh once to see them",
					LocalRedis.isRunning() ? "in use" : "not running, so there is no logout before the end of a token (see README)", logs));
			System.in.read();
		}
		finally {
			System.out.println("Stopping ...");
			SERVICES.forEach(Process::destroy);
			for (Process service : SERVICES) {
				service.waitFor();
			}
			postgres.close();
		}
		// Ends Kafka too, which runs in this process. The next start deletes its files.
		System.exit(0);
	}

	/** Ctrl+C can end this process before it stops PostgreSQL. The next start then stops it and deletes the files. */
	private static void cleanUpLastRun(File temp, File databaseFiles) throws Exception {
		File pidFile = new File(databaseFiles, "postmaster.pid");
		if (pidFile.exists()) {
			// Line 1 is the process id, line 3 its start time. Checking both avoids stopping an unrelated process.
			List<String> lines = Files.readAllLines(pidFile.toPath());
			long startedAt = Long.parseLong(lines.get(2).trim());
			ProcessHandle.of(Long.parseLong(lines.get(0).trim()))
					.filter(old -> old.info().startInstant()
							.filter(start -> Math.abs(start.getEpochSecond() - startedAt) <= 5).isPresent())
					.ifPresent(old -> {
						System.out.println("Stopping the PostgreSQL that the last demo left behind ...");
						old.destroyForcibly();
						old.onExit().join();
					});
			// Its child processes notice within a moment and exit too.
			Thread.sleep(2000);
		}
		FileSystemUtils.deleteRecursively(databaseFiles);
		File kafkaFiles = new File(temp, "kafka-data");
		if (kafkaFiles.exists()) {
			// Kafka protects some of its files against changes, and Windows does not delete such files.
			try (Stream<Path> files = Files.walk(kafkaFiles.toPath())) {
				files.forEach(file -> file.toFile().setWritable(true));
			}
			FileSystemUtils.deleteRecursively(kafkaFiles.toPath());
		}
	}

	/**
	 * Does what the scripts kafka-storage and kafka-server-start of Kafka do. The broker for tests that comes
	 * with Spring is shorter, but it listens on all network addresses, and nobody has to log in here.
	 */
	private static String startKafka(File files) throws Exception {
		files.mkdirs();
		int brokerPort = freePort();
		int controllerPort = freePort();
		Properties settings = new Properties();
		settings.putAll(Map.ofEntries(
				Map.entry("process.roles", "broker,controller"),
				Map.entry("node.id", "1"),
				Map.entry("listeners", "PLAINTEXT://127.0.0.1:" + brokerPort + ",CONTROLLER://127.0.0.1:" + controllerPort),
				Map.entry("controller.listener.names", "CONTROLLER"),
				Map.entry("controller.quorum.voters", "1@127.0.0.1:" + controllerPort),
				Map.entry("log.dirs", files.getPath()),
				// One broker cannot keep the three copies that these topics have by default.
				Map.entry("offsets.topic.replication.factor", "1"),
				Map.entry("transaction.state.log.replication.factor", "1"),
				Map.entry("transaction.state.log.min.isr", "1"),
				Map.entry("group.initial.rebalance.delay.ms", "0")));
		File file = new File(files.getParentFile(), "kafka.properties");
		try (Writer writer = Files.newBufferedWriter(file.toPath())) {
			settings.store(writer, null);
		}
		if (StorageTool.execute(new String[] { "format", "-t", Uuid.randomUuid().toString(), "-c", file.getPath() },
				new PrintStream(OutputStream.nullOutputStream())) != 0) {
			throw new IllegalStateException("Kafka could not prepare " + files);
		}
		new KafkaRaftServer(KafkaConfig.fromProps(settings), Time.SYSTEM).startup();
		return "127.0.0.1:" + brokerPort;
	}

	private static int freePort() throws Exception {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
	}

	private static boolean startJaeger(File tools, File configuration, File logs) throws Exception {
		File[] found = tools.listFiles((folder, name) -> name.equals("jaeger") || name.equals("jaeger.exe"));
		if (found == null || found.length == 0) {
			return false;
		}
		SERVICES.add(new ProcessBuilder(found[0].getPath(), "--config=" + configuration.getPath()).redirectErrorStream(true)
				.redirectOutput(new File(logs, "jaeger.log")).start());
		System.out.println("Starting jaeger ...");
		return true;
	}

	private static void start(String jar, String name, Map<String, String> settings, boolean tracing, File logs)
			throws Exception {
		ProcessBuilder service = new ProcessBuilder(java(), "-Xmx256m", "-jar", jar)
				.redirectErrorStream(true)
				.redirectOutput(new File(logs, name + ".log"));
		service.environment().put("SPRING_PROFILES_ACTIVE", "demo");
		// The demo passwords are public, so other computers on the network must not reach the services.
		service.environment().put("SERVER_ADDRESS", "127.0.0.1");
		service.environment().putAll(settings);
		if (tracing) {
			service.environment().put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", TRACES);
		}
		SERVICES.add(service.start());
		System.out.println("Starting " + name + " ...");
	}

	/** The owner of the tables is used only here, before the service starts. */
	private static void migrate(String jar, String name, String database, File logs) throws Exception {
		ProcessBuilder migration = new ProcessBuilder(java(), "-Xmx256m", "-jar", jar, "migrate").redirectErrorStream(true)
				.redirectOutput(new File(logs, name + "-migration.log"));
		migration.environment().putAll(Map.of("SPRING_PROFILES_ACTIVE", "demo", "DB_URL", database,
				"DB_OWNER_USER", name + "_owner", "DB_OWNER_PASSWORD", DatabaseSetup.PASSWORD));
		if (migration.start().waitFor() != 0) {
			throw new IllegalStateException("The tables could not be created. See the logs.");
		}
	}

	private static String java() {
		return ProcessHandle.current().info().command().orElseThrow();
	}

	private static void waitUntilReady(int port) throws Exception {
		HttpRequest request = HttpRequest
				.newBuilder(URI.create("http://localhost:" + port + "/actuator/health/readiness")).build();
		try (HttpClient http = HttpClient.newHttpClient()) {
			for (int second = 0; second < 90; second++) {
				if (SERVICES.stream().anyMatch(service -> !service.isAlive())) {
					throw new IllegalStateException("A service stopped. Is port 3200, 3201 or 3202 in use? See the logs.");
				}
				try {
					if (http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
						return;
					}
				}
				catch (java.io.IOException notListeningYet) {
					// Try again below.
				}
				Thread.sleep(1000);
			}
		}
		throw new IllegalStateException("Port " + port + " did not become ready. See the logs.");
	}
}
