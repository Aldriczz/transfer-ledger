package dev.aldric.ledger.demo;

import java.util.UUID;

import dev.aldric.ledger.transfer.TransferRequest;
import dev.aldric.ledger.transfer.TransferService;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Gives the invented customers of db/demo their first money. Runs only with the "demo" profile.
 * Starting it twice, or on two instances at once, changes nothing, because the keys are fixed.
 */
@Component
@Profile("demo")
class DemoData implements ApplicationRunner {

	private static final UUID OPERATOR = UUID.fromString("00000000-0000-4000-8000-000000000001");
	private static final UUID FUNDING_ACCOUNT = UUID.fromString("00000000-0000-4000-8000-0000000000a1");
	private static final UUID SITI_ACCOUNT = UUID.fromString("00000000-0000-4000-8000-0000000000a2");
	private static final UUID BUDI_ACCOUNT = UUID.fromString("00000000-0000-4000-8000-0000000000a3");

	private final TransferService transfers;

	DemoData(TransferService transfers) {
		this.transfers = transfers;
	}

	@Override
	public void run(ApplicationArguments args) {
		transfers.transfer(OPERATOR, "demo-opening-siti",
				new TransferRequest(FUNDING_ACCOUNT, SITI_ACCOUNT, 500_000L, "Opening balance"));
		transfers.transfer(OPERATOR, "demo-opening-budi",
				new TransferRequest(FUNDING_ACCOUNT, BUDI_ACCOUNT, 200_000L, "Opening balance"));
	}
}
