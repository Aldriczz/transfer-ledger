package dev.aldric.statement;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/** Plays the ledger: publishes keys and signs tokens with them. */
class LedgerStub {

	final List<JWK> published = new CopyOnWriteArrayList<>();
	final AtomicInteger questions = new AtomicInteger();
	volatile boolean away;
	/** Lines of the history as JSON, by the number of their posting. */
	final SortedMap<Long, String> history = new ConcurrentSkipListMap<>();
	volatile long historyThrough;
	final List<String> tokens = new CopyOnWriteArrayList<>();
	private final HttpServer server;
	private final RSAKey key = newKey();

	LedgerStub() {
		published.add(key.toPublicJWK());
		try {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		server.createContext("/.well-known/jwks.json", call -> {
			questions.incrementAndGet();
			byte[] body = new JWKSet(published).toString().getBytes(StandardCharsets.UTF_8);
			call.getResponseHeaders().add("Content-Type", "application/json");
			call.sendResponseHeaders(away ? 503 : 200, body.length);
			call.getResponseBody().write(body);
			call.close();
		});
		server.createContext("/operations/history", call -> {
			tokens.add(call.getRequestHeaders().getFirst("Authorization"));
			Map<String, String> query = Arrays.stream(call.getRequestURI().getQuery().split("&"))
					.collect(Collectors.toMap(part -> part.split("=")[0], part -> part.split("=")[1]));
			long after = Long.parseLong(query.get("after"));
			long through = Long.parseLong(query.getOrDefault("through", String.valueOf(historyThrough)));
			String lines = history.entrySet().stream().filter(line -> line.getKey() > after && line.getKey() <= through)
					.limit(Integer.parseInt(query.get("limit"))).map(Map.Entry::getValue).collect(Collectors.joining(","));
			byte[] body = "{\"through\":%d,\"lines\":[%s]}".formatted(through, lines).getBytes(StandardCharsets.UTF_8);
			call.getResponseHeaders().add("Content-Type", "application/json");
			call.sendResponseHeaders(away ? 503 : 200, body.length);
			call.getResponseBody().write(body);
			call.close();
		});
		server.start();
	}

	String url() {
		return "http://localhost:" + server.getAddress().getPort();
	}

	static RSAKey newKey() {
		try {
			return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final RSAKey INVENTED = newKey();

	/** The same key under another name. Making real ones takes too long. */
	static RSAKey newKeyLike(int number) {
		return new RSAKey.Builder(INVENTED).keyID("invented-" + number).build();
	}

	String token(UUID caller, String scope) {
		return token(caller, scope, key);
	}

	static String token(UUID caller, String scope, RSAKey key) {
		SignedJWT token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
				new JWTClaimsSet.Builder().jwtID(UUID.randomUUID().toString()).issuer("transfer-ledger")
						.subject(caller.toString()).claim("scope", scope).expirationTime(Date.from(Instant.now().plusSeconds(60)))
						.build());
		try {
			token.sign(new RSASSASigner(key));
		}
		catch (JOSEException e) {
			throw new IllegalStateException(e);
		}
		return token.serialize();
	}
}
