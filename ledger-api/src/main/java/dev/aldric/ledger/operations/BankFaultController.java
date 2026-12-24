package dev.aldric.ledger.operations;

import java.util.Map;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Breaks the simulated bank on purpose. Exists only with the "demo" profile, like its counterpart in the bank. */
@RestController
@Profile("demo")
@RequestMapping("/operations/bank/fault")
class BankFaultController {

	record Setting(@NotNull @Pattern(regexp = "NONE|SLOW|REJECT|SILENT_AFTER_PAYING|SILENT_WITHOUT_PAYING|OFFLINE|PAYS_TWICE") String fault) {
	}

	private final BankConsole bank;

	BankFaultController(BankConsole bank) {
		this.bank = bank;
	}

	@GetMapping
	@Operation(summary = "Demo only: how the simulated bank behaves at the moment")
	Map<?, ?> read() {
		return bank.fault();
	}

	@PutMapping
	@Operation(summary = "Demo only: make the simulated bank fail")
	Map<?, ?> change(@Valid @RequestBody Setting setting) {
		return bank.setFault(setting.fault());
	}
}
