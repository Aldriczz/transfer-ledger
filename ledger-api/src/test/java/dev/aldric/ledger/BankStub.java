package dev.aldric.ledger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A bank for the tests: it pays one key once, remembers what it did, and misbehaves on demand.
 * The tests compare its memory with the ledger.
 */
class BankStub {

	enum Behaviour {
		PAY,
		REJECT,
		/** The dangerous one: the money is gone, and the caller never hears about it. */
		PAY_BUT_NEVER_ANSWER,
		/** The same silence, but nothing was paid. */
		LOSE_THE_REQUEST,
		/** Everything fails, also the question about a status. */
		OFFLINE,
		/** Pays, but answers with something nobody agreed on. */
		PAY_BUT_ANSWER_NONSENSE,
		/** Pays, but answers with a word that is not final. */
		PAY_BUT_SAY_PENDING,
		/** Understands the request and refuses it as wrong. Nothing was paid. */
		REFUSE_THE_REQUEST,
		/** The address for payments does not exist. Nothing was paid. */
		PAYMENTS_NOT_FOUND,
		/** Pays, but the answer is about something else. */
		PAY_BUT_NAME_ANOTHER_AMOUNT,
		PAY_BUT_NAME_ANOTHER_KEY
	}

	volatile Behaviour behaviour = Behaviour.PAY;
	volatile long answerDelayMillis;
	/** Only payments to this account number get the delay. Null means all. */
	volatile String slowAccount;

	/** What the bank decided, by key. */
	final Map<String, String> decisions = new ConcurrentHashMap<>();
	/** Lines of the statement as JSON. A test fills it, because the stub itself does not know the amounts. */
	final List<String> statement = new CopyOnWriteArrayList<>();
	/** What it calls its newest line, when that is not the truth. */
	volatile Integer pretendedLast;
	/** Every request that arrived, for example "POST key". */
	final List<String> requests = new CopyOnWriteArrayList<>();
	final List<String> traceparents = new CopyOnWriteArrayList<>();

	private final HttpServer server;

	BankStub() {
		try {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/payments", this::handle);
		server.createContext("/statement", call -> {
			int after = Integer.parseInt(call.getRequestURI().getQuery().substring("after=".length()));
			// Pages of two lines, so that every test with three lines also tests the paging.
			List<String> page = after >= statement.size() ? List.of()
					: statement.subList(after, Math.min(after + 2, statement.size()));
			answer(call, behaviour == Behaviour.OFFLINE ? 503 : 200,
					"{\"last\":%d,\"lines\":[%s]}".formatted(pretendedLast == null ? statement.size() : pretendedLast, String.join(",", page)));
		});
		server.start();
	}

	void addToStatement(Object key, long amount) {
		statement.add("{\"number\":%d,\"key\":\"%s\",\"amount\":%d,\"bookedAt\":\"2026-01-01T00:00:00Z\"}"
				.formatted(statement.size() + 1, key, amount));
	}

	String url() {
		return "http://localhost:" + server.getAddress().getPort();
	}

	void reset() {
		behaviour = Behaviour.PAY;
		answerDelayMillis = 0;
		slowAccount = null;
		requests.clear();
		traceparents.clear();
	}

	long count(String method, Object key) {
		return requests.stream().filter((method + " " + key)::equals).count();
	}

	private void handle(HttpExchange call) throws IOException {
		Behaviour now = behaviour;
		boolean payment = call.getRequestMethod().equals("POST");
		String key = payment ? call.getRequestHeaders().getFirst("Idempotency-Key")
				: call.getRequestURI().getPath().substring("/payments/".length());
		requests.add(call.getRequestMethod() + " " + key);
		if (call.getRequestHeaders().getFirst("traceparent") != null) {
			traceparents.add(call.getRequestHeaders().getFirst("traceparent"));
		}
		String body = new String(call.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
		if (slowAccount == null || body.contains(slowAccount)) {
			sleep(answerDelayMillis);
		}

		if (now == Behaviour.OFFLINE) {
			answer(call, 503, "{}");
			return;
		}
		if (payment && now == Behaviour.LOSE_THE_REQUEST) {
			sleep(1_500);
			answer(call, 504, "{}");
			return;
		}
		if (payment && (now == Behaviour.REFUSE_THE_REQUEST || now == Behaviour.PAYMENTS_NOT_FOUND)) {
			answer(call, now == Behaviour.REFUSE_THE_REQUEST ? 422 : 404, "{}");
			return;
		}
		if (payment) {
			boolean isNew = decisions.putIfAbsent(key, now == Behaviour.REJECT ? "REJECTED" : "PAID") == null;
			if (isNew && now == Behaviour.PAY_BUT_NEVER_ANSWER) {
				sleep(1_500);
			}
			if (isNew && now == Behaviour.PAY_BUT_ANSWER_NONSENSE) {
				answer(call, 200, "<html>Welcome</html>");
				return;
			}
			if (isNew && now == Behaviour.PAY_BUT_NAME_ANOTHER_AMOUNT) {
				answer(call, 200, "{\"status\":\"PAID\",\"order\":{\"amount\":1}}");
				return;
			}
			if (isNew && now == Behaviour.PAY_BUT_NAME_ANOTHER_KEY) {
				answer(call, 200, "{\"status\":\"PAID\",\"key\":\"another\"}");
				return;
			}
			if (isNew && now == Behaviour.PAY_BUT_SAY_PENDING) {
				answer(call, 200, "{\"status\":\"PENDING\"}");
				return;
			}
		}
		String decision = decisions.get(key);
		if (decision == null) {
			answer(call, 404, "{}");
		}
		else {
			answer(call, 200, "{\"status\":\"" + decision + "\",\"reason\":\"account closed\"}");
		}
	}

	private static void answer(HttpExchange call, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		call.getResponseHeaders().add("Content-Type", "application/json");
		call.sendResponseHeaders(status, bytes.length);
		call.getResponseBody().write(bytes);
		call.close();
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
