package dev.aldric.bank;

import org.springframework.stereotype.Component;

@Component
class Faults {

	private volatile Fault current = Fault.NONE;

	Fault current() {
		return current;
	}

	void set(Fault fault) {
		current = fault;
	}
}
