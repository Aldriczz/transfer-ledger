package dev.aldric.ledger.payout;

import java.util.List;
import java.util.concurrent.Semaphore;

import dev.aldric.ledger.payout.BankClient.Answer;
import dev.aldric.ledger.payout.BankClient.Outcome;
import dev.aldric.ledger.payout.PayoutService.Claim;
import dev.aldric.ledger.tracing.StoredTrace;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Brings open payouts to an end: claim, ask or pay the bank, book the answer. */
@Component
public class PayoutWorker {

	private static final Logger log = LoggerFactory.getLogger(PayoutWorker.class);
	private static final int SLOTS = 20;

	private final PayoutService payouts;
	private final BankClient bank;
	private final StoredTrace trace;
	private final MeterRegistry metrics;
	private final Semaphore freeSlots = new Semaphore(SLOTS);

	PayoutWorker(PayoutService payouts, BankClient bank, StuckPayouts stuck, StoredTrace trace, MeterRegistry metrics) {
		this.payouts = payouts;
		this.bank = bank;
		this.trace = trace;
		this.metrics = metrics;
		Gauge.builder("ledger.payouts.stuck", stuck, StuckPayouts::count)
				.description("Payouts without a final result for too long")
				.register(metrics);
		Gauge.builder("ledger.payouts.need.person", stuck, StuckPayouts::countNeedPerson)
				.description("Payouts that another attempt will probably not finish")
				.register(metrics);
	}

	/**
	 * Starts an attempt for every payout that is due. At most 20 run at once, and each has its own (virtual)
	 * thread. A payout is only claimed when a slot is free, so one slow answer does not hold up the others.
	 *
	 * @return how many attempts were started. They can still be running, see finishRunning.
	 */
	@Scheduled(initialDelayString = "${ledger.payouts.poll-delay}", fixedDelayString = "${ledger.payouts.poll-delay}")
	public int run() {
		int started = 0;
		while (true) {
			try {
				freeSlots.acquire();
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return started;
			}
			int slots = 1 + freeSlots.drainPermits();
			List<Claim> claims = List.of();
			try {
				claims = payouts.claim(slots);
			}
			finally {
				freeSlots.release(slots - claims.size());
			}
			if (claims.isEmpty()) {
				return started;
			}
			claims.forEach(claim -> Thread.startVirtualThread(() -> {
				try {
					trace.continueFrom(claim.traceparent(), "payout attempt", () -> process(claim));
				}
				finally {
					freeSlots.release();
				}
			}));
			started += claims.size();
		}
	}

	/** Waits for the attempts in progress, also before the program ends. Each is limited by the timeouts for the bank. */
	@PreDestroy
	public void finishRunning() {
		freeSlots.acquireUninterruptibly(SLOTS);
		freeSlots.release(SLOTS);
	}

	/** There is no transaction here. A bank that hangs must not hold a lock or a database connection. */
	private void process(Claim claim) {
		try {
			Answer answer = claim.maybeSent() ? bank.status(claim.id(), claim.amount())
					: new Answer(Outcome.UNKNOWN_KEY, null);
			// A bank that has forgotten an old key would pay a second time, and people who are deciding must not be
			// surprised by a new payment. Then the bank is only asked, not told to pay.
			if (answer.outcome() == Outcome.UNKNOWN_KEY && !claim.keyTooOld() && !claim.inHumanHands()) {
				// An earlier request can still be on its way, so this must be the same key again.
				answer = bank.pay(claim.id(), claim.bankCode(), claim.accountNumber(), claim.amount());
			}
			switch (answer.outcome()) {
				case PAID, REJECTED -> payouts.finish(claim.id(), answer.outcome() == Outcome.PAID, answer.reason());
				case UNKNOWN_KEY -> payouts.tryLater(claim.id(), claim.attempt(), answer.reason()
						+ (claim.keyTooOld() ? ", and it is too old to send again" : ", and people are deciding about it"), true);
				case REFUSED -> payouts.tryLater(claim.id(), claim.attempt(), answer.reason(), true);
				case NO_CLEAR_ANSWER -> payouts.tryLater(claim.id(), claim.attempt(), answer.reason(), false);
			}
			metrics.counter("ledger.payouts.attempts", "outcome", answer.outcome().name().toLowerCase()).increment();
			log.atInfo().addKeyValue("transferId", claim.id()).addKeyValue("outcome", answer.outcome())
					.addKeyValue("reason", answer.reason()).log("payout attempt");
		}
		catch (RuntimeException e) {
			// The claim runs out, and the next attempt asks the bank what happened.
			log.atError().setCause(e).addKeyValue("transferId", claim.id()).log("payout attempt broke off");
		}
	}
}
