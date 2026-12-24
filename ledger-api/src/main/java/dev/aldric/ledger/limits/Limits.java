package dev.aldric.ledger.limits;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import dev.aldric.common.Redis;
import dev.aldric.common.TooManyRequestsException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Counts requests per minute. All instances share the count in Redis. While Redis is away each instance
 * counts alone, so a limit becomes weaker and never disappears.
 */
// shortcut: a fixed minute, so twice the limit fits around its end. Use a sliding window if that ever matters.
@Component
public class Limits {

	private static final Duration MINUTE = Duration.ofMinutes(1);

	/** One step for Redis. With two commands, a crash in between would leave a count that never ends. */
	@SuppressWarnings("rawtypes")
	private static final RedisScript<List> COUNT = RedisScript.of("""
			local count = redis.call('INCR', KEYS[1])
			if count == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
			return {count, redis.call('PTTL', KEYS[1])}""", List.class);

	private record Count(long requests, Instant ends) {
	}

	private final Redis redis;
	private final InstantSource clock;
	private final int signInsPerUsername;
	private final int signInsPerAddress;
	private final int changesPerCustomer;
	private final Map<String, Count> own = new ConcurrentHashMap<>();

	@Autowired
	Limits(Redis redis, @Value("${limits.sign-ins-per-username}") int signInsPerUsername,
			@Value("${limits.sign-ins-per-address}") int signInsPerAddress,
			@Value("${limits.changes-per-customer}") int changesPerCustomer) {
		this(redis, InstantSource.system(), signInsPerUsername, signInsPerAddress, changesPerCustomer);
	}

	Limits(Redis redis, InstantSource clock, int signInsPerUsername, int signInsPerAddress, int changesPerCustomer) {
		this.redis = redis;
		this.clock = clock;
		this.signInsPerUsername = signInsPerUsername;
		this.signInsPerAddress = signInsPerAddress;
		this.changesPerCustomer = changesPerCustomer;
	}

	/** Also counts names that do not exist, so that the answer does not tell which ones do. */
	public void countSignIn(String address, String username) {
		// The address first: somebody who tries many names is stopped before he fills the memory with them.
		count("sign-in-address:" + address, signInsPerAddress, "too_many_attempts", "Too many attempts from this address.");
		count("sign-in-user:" + username, signInsPerUsername, "too_many_attempts", "Too many attempts for this username.");
	}

	/** After a correct password. The count of the address stays, or an attacker could reset it with a login of his own. */
	public void forgetSignIns(String username) {
		String key = "limit:sign-in-user:" + username;
		own.remove(key);
		redis.ask(r -> r.delete(key));
	}

	void countChange(String customer) {
		count("change:" + customer, changesPerCustomer, "too_many_requests", "Too many requests.");
	}

	private void count(String what, int allowed, String code, String message) {
		String key = "limit:" + what;
		Count count = redis.ask(r -> r.execute(COUNT, List.of(key), String.valueOf(MINUTE.toMillis())))
				.map(answer -> new Count((Long) answer.get(0), clock.instant().plusMillis((Long) answer.get(1))))
				.orElseGet(() -> countAlone(key));
		if (count.requests() > allowed) {
			throw new TooManyRequestsException(code, message + " Wait a moment and try again.",
					Duration.between(clock.instant(), count.ends()));
		}
	}

	private Count countAlone(String key) {
		Instant now = clock.instant();
		return own.compute(key, (k, old) -> old == null || !old.ends().isAfter(now)
				? new Count(1, now.plus(MINUTE)) : new Count(old.requests() + 1, old.ends()));
	}

	/** Counts that are over would otherwise stay in memory. Redis deletes its own. */
	@Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
	void deleteOld() {
		Instant now = clock.instant();
		own.values().removeIf(count -> !count.ends().isAfter(now));
	}
}
