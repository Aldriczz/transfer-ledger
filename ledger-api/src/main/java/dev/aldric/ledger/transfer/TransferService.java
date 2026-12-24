package dev.aldric.ledger.transfer;

import java.util.Set;
import java.util.UUID;

import dev.aldric.common.ApiException;
import dev.aldric.ledger.transfer.Ledger.Movement;
import dev.aldric.ledger.transfer.Ledger.Result;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Payments between customers, and refunds of them. */
@Service
public class TransferService {

	private final JdbcClient db;
	private final Ledger ledger;

	TransferService(JdbcClient db, Ledger ledger) {
		this.db = db;
		this.ledger = ledger;
	}

	/** Everything in here is one database transaction. An exception rolls all of it back. */
	@Transactional
	public Result transfer(UUID caller, String idempotencyKey, TransferRequest request) {
		if (Set.of(Ledger.IN_TRANSIT, Ledger.PAID_OUT, Ledger.MISSING).contains(request.toAccountId())) {
			// Money in these accounts must always belong to a payout.
			throw new ApiException(HttpStatus.NOT_FOUND, "account_not_found",
					"There is no account " + request.toAccountId() + ".");
		}
		return ledger.move(new Movement(Transfer.Kind.TRANSFER, caller, idempotencyKey, request.fromAccountId(),
				request.toAccountId(), request.amount(), request.description(), null), () -> {
				});
	}

	/** A new transfer in the other direction. The payment itself never changes. */
	@Transactional
	public Result refund(UUID caller, String idempotencyKey, UUID paymentId, RefundRequest request) {
		Transfer payment = ledger.find(paymentId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
				"transfer_not_found", "There is no transfer " + paymentId + "."));

		return ledger.move(new Movement(Transfer.Kind.REFUND, caller, idempotencyKey, payment.toAccountId(),
				payment.fromAccountId(), request.amount(), request.description(), paymentId), () -> {
					if (payment.kind() != Transfer.Kind.TRANSFER || payment.status() != Transfer.Status.COMPLETED) {
						throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "not_refundable",
								"Only a completed payment can be refunded.");
					}
					// Every refund of this payment locks the same two accounts. A second one waited for that lock,
					// so this sum includes the first.
					long left = payment.amount() - refunded(paymentId);
					if (request.amount() > left) {
						throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "refund_exceeds_payment",
								"Only " + left + " rupiah of this payment can still be refunded.");
					}
				});
	}

	private long refunded(UUID paymentId) {
		return db.sql("SELECT coalesce(sum(amount), 0) FROM transfers WHERE refund_of = :id AND status = 'COMPLETED'")
				.param("id", paymentId)
				.query(Long.class)
				.single();
	}
}
