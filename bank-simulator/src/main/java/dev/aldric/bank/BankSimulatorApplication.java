package dev.aldric.bank;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Stands for a bank outside our control. It can be slow, refuse, or go silent after it has already paid. */
@SpringBootApplication
public class BankSimulatorApplication {

	public static void main(String[] args) {
		SpringApplication.run(BankSimulatorApplication.class, args);
	}
}
