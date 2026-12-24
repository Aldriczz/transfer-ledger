package dev.aldric.ledger.tracing;

import java.util.HashMap;
import java.util.Map;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.stereotype.Component;

/**
 * Carries a trace through a database row. A trace normally follows a thread or a network call, and work
 * that waits in a table has neither. The row keeps the "traceparent" that HTTP would send as a header.
 */
@Component
public class StoredTrace {

	private static final String TRACEPARENT = "traceparent";

	private final Tracer tracer;
	private final Propagator propagator;

	StoredTrace(Tracer tracer, Propagator propagator) {
		this.tracer = tracer;
		this.propagator = propagator;
	}

	/** The value to save, or null when no trace is running. */
	public String current() {
		TraceContext context = tracer.currentTraceContext().context();
		if (context == null) {
			return null;
		}
		Map<String, String> headers = new HashMap<>();
		propagator.inject(context, headers, Map::put);
		return headers.get(TRACEPARENT);
	}

	/** Runs the work as the next step of the saved trace. Without a saved trace it starts a new one. */
	public void continueFrom(String traceparent, String name, Runnable work) {
		Map<String, String> headers = traceparent == null ? Map.of() : Map.of(TRACEPARENT, traceparent);
		Span span = propagator.extract(headers, Map::get).name(name).start();
		try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
			work.run();
		}
		catch (RuntimeException e) {
			span.error(e);
			throw e;
		}
		finally {
			span.end();
		}
	}
}
