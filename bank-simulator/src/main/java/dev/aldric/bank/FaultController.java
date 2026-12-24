package dev.aldric.bank;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Lets a demo break the bank. No real bank has this, so it exists only with the "demo" profile. */
@RestController
@Profile("demo")
@RequestMapping("/fault")
class FaultController {

	record Setting(@NotNull Fault fault) {
	}

	private final Faults faults;

	FaultController(Faults faults) {
		this.faults = faults;
	}

	@GetMapping
	Setting read() {
		return new Setting(faults.current());
	}

	@PutMapping
	Setting change(@Valid @RequestBody Setting setting) {
		faults.set(setting.fault());
		return setting;
	}
}
