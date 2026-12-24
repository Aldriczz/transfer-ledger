package dev.aldric.ledger.payout;

import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record PayoutRequest(
		@NotNull UUID fromAccountId,
		@Schema(example = "BCA") @NotNull @Pattern(regexp = "[A-Z]{2,10}", message = "must be 2 to 10 capital letters") String bankCode,
		@Schema(example = "1234567890") @NotNull @Pattern(regexp = "[0-9]{8,20}", message = "must be 8 to 20 digits") String accountNumber,
		@Schema(description = "Whole rupiah") @NotNull @Min(1) @Max(1_000_000_000) Long amount) {
}
