package dev.aldric.ledger.reconciliation;

import java.time.Duration;
import java.time.Instant;

import dev.aldric.ledger.reconciliation.ReconciliationController.Report;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the full check again and again, so that an alert does not have to wait for a person to press a button. */
@Component
class BooksMonitor {

	private static final Logger log = LoggerFactory.getLogger(BooksMonitor.class);

	private final ReconciliationController reconciliation;
	private volatile double balanced = Double.NaN;
	private volatile double missing = Double.NaN;
	/** Starts with the process, so a check that never works also gets old. */
	private volatile Instant checkedAt = Instant.now();

	BooksMonitor(ReconciliationController reconciliation, MeterRegistry metrics) {
		this.reconciliation = reconciliation;
		Gauge.builder("ledger.books.balanced", this, monitor -> monitor.balanced)
				.description("1 when postings, balances, payouts and refunds match each other, 0 when not")
				.register(metrics);
		Gauge.builder("ledger.money.missing", this, monitor -> monitor.missing)
				.description("Rupiah that customers have twice, because the bank paid after people had given the money back")
				.register(metrics);
		Gauge.builder("ledger.books.check.age", this, monitor -> Duration.between(monitor.checkedAt, Instant.now()).toSeconds())
				.description("Time since the last full check")
				.baseUnit("seconds")
				.register(metrics);
	}

	/** When the database is away, the error is logged by the scheduler, and the age of the check grows. */
	@Scheduled(initialDelayString = "${ledger.books-check.every}", fixedDelayString = "${ledger.books-check.every}")
	void check() {
		Report report = reconciliation.check();
		balanced = report.balanced() ? 1 : 0;
		missing = report.missing();
		checkedAt = Instant.now();
		if (!report.balanced()) {
			log.error("the books do not balance: {}", report);
		}
	}
}
