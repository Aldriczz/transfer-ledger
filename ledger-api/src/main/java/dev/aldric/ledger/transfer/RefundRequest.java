package dev.aldric.ledger.transfer;

import dev.aldric.common.PlainText;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RefundRequest(
		@Schema(description = "Whole rupiah. Less than the payment for a partial refund") @NotNull @Min(1) @Max(1_000_000_000) Long amount,
		@Size(max = 200) @Pattern(regexp = PlainText.FORMAT, message = PlainText.MESSAGE) String description) {

	public RefundRequest {
		description = description == null ? "Refund" : description;
	}
}
