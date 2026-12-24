package dev.aldric.bank;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class PaymentController {

	private static final Logger log = LoggerFactory.getLogger(PaymentController.class);

	record Order(@NotBlank String bankCode, @NotBlank String accountNumber, @Min(1) long amount) {
	}

	record Payment(String key, Status status, String reason, Order order) {
	}

	enum Status {
		PAID, REJECTED
	}

	record Summary(long payments, long total) {
	}

	/** One payment that left the account. The numbers have no gaps. */
	record StatementLine(long number, String key, long amount, Instant bookedAt) {
	}

	/** {@code last} is the number of the newest line, also when it is not on this page. */
	record StatementPage(long last, List<StatementLine> lines) {
	}

	private static final int PAGE = 500;


	// shortcut: forgets everything on a restart and never deletes, give it a database if it must outlive the demo.
	private final Map<String, Payment> payments = new ConcurrentHashMap<>();
	private final List<StatementLine> statement = new ArrayList<>();
	private final Faults faults;
	private final Duration silence;

	PaymentController(Faults faults, @Value("${bank.silence}") Duration silence) {
		this.faults = faults;
		this.silence = silence;
	}

	/** The promise that callers rely on: one key is decided once. Later requests with it get the same decision. */
	@PostMapping("/payments")
	Payment pay(@RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Order order) throws InterruptedException {
		Fault fault = faults.current();
		refuseWhenOffline(fault);
		if (fault == Fault.SLOW) {
			Thread.sleep(1_500);
		}
		if (fault == Fault.SILENT_WITHOUT_PAYING) {
			Thread.sleep(silence);
			throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
		}

		Payment decision = decide(key, order, fault);
		Payment earlier = payments.putIfAbsent(key, decision);
		if (earlier != null) {
			if (!earlier.order().equals(order)) {
				throw new ResponseStatusException(HttpStatus.CONFLICT, "this key belongs to another payment");
			}
			return earlier;
		}
		if (decision.status() == Status.PAID) {
			book(key, order.amount());
			if (fault == Fault.PAYS_TWICE) {
				book(key, order.amount());
			}
		}
		log.atInfo().addKeyValue("transferId", key).addKeyValue("status", decision.status()).log("payment decided");
		if (fault == Fault.SILENT_AFTER_PAYING) {
			Thread.sleep(silence);
		}
		return decision;
	}

	@GetMapping("/payments/{key}")
	Payment status(@PathVariable String key) throws InterruptedException {
		refuseWhenOffline(faults.current());
		if (faults.current() == Fault.SLOW) {
			Thread.sleep(1_500);
		}
		Payment payment = payments.get(key);
		if (payment == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		}
		return payment;
	}

	private void book(String key, long amount) {
		synchronized (statement) {
			statement.add(new StatementLine(statement.size() + 1, key, amount, Instant.now()));
		}
	}

	/** Every payment that left the account. A real bank sends a file each day, for example camt.053. */
	@GetMapping("/statement")
	StatementPage statement(@RequestParam(defaultValue = "0") @Min(0) long after) {
		refuseWhenOffline(faults.current());
		synchronized (statement) {
			int from = (int) Math.min(after, statement.size());
			return new StatementPage(statement.size(), List.copyOf(statement.subList(from, Math.min(from + PAGE, statement.size()))));
		}
	}

	/** The totals of the statement. */
	@GetMapping("/summary")
	Summary summary() {
		refuseWhenOffline(faults.current());
		synchronized (statement) {
			return new Summary(statement.size(), statement.stream().mapToLong(StatementLine::amount).sum());
		}
	}

	private static Payment decide(String key, Order order, Fault fault) {
		if (fault == Fault.REJECT) {
			return new Payment(key, Status.REJECTED, "the bank refuses payments at the moment", order);
		}
		if (order.accountNumber().startsWith("000")) {
			return new Payment(key, Status.REJECTED, "this account does not exist", order);
		}
		return new Payment(key, Status.PAID, null, order);
	}

	private static void refuseWhenOffline(Fault fault) {
		if (fault == Fault.OFFLINE) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}
}
