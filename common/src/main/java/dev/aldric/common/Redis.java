package dev.aldric.common;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * The memory that all instances share. The services work without it, so a failure is an answer here and
 * not an exception. After a failure this instance does not ask for five seconds. Otherwise every request
 * would wait for the timeout.
 */
@Component
public class Redis {

	private static final Logger log = LoggerFactory.getLogger(Redis.class);
	private static final long PAUSE = Duration.ofSeconds(5).toNanos();

	private final StringRedisTemplate redis;
	/** On the clock of System.nanoTime. 0 means that Redis answered the last time. */
	private final AtomicLong pausedUntil = new AtomicLong();

	public Redis(StringRedisTemplate redis, MeterRegistry metrics) {
		this.redis = redis;
		Gauge.builder("redis.up", () -> pausedUntil.get() == 0 ? 1 : 0)
				.description("0 while limits are counted per instance and ended tokens are not known")
				.register(metrics);
	}

	/** @return empty when Redis is away. The caller decides what to do then. */
	public <T> Optional<T> ask(Function<StringRedisTemplate, T> question) {
		long until = pausedUntil.get();
		// When the pause is over, compareAndSet lets one request try. The others do not wait with it.
		if (until != 0 && (System.nanoTime() - until < 0 || !pausedUntil.compareAndSet(until, pauseFromNow()))) {
			return Optional.empty();
		}
		try {
			T answer = question.apply(redis);
			if (pausedUntil.getAndSet(0) != 0) {
				log.info("Redis answers again");
			}
			return Optional.of(answer);
		}
		catch (DataAccessException e) {
			if (pausedUntil.getAndSet(pauseFromNow()) == 0) {
				log.warn("Redis does not answer. Until it does, each instance counts the limits alone, logout is not "
						+ "possible, and tokens that were ended early are accepted until their time is over. Reason: {}",
						NestedExceptionUtils.getMostSpecificCause(e).toString());
			}
			return Optional.empty();
		}
	}

	private static long pauseFromNow() {
		long until = System.nanoTime() + PAUSE;
		return until == 0 ? 1 : until;
	}

	/** So that the log says at the start, and not at the first login, whether Redis is there. */
	@EventListener(ApplicationReadyEvent.class)
	void askOnce() {
		ask(r -> r.execute((RedisCallback<String>) RedisConnection::ping))
				.ifPresent(pong -> log.info("Redis answers"));
	}
}
