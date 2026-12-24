package dev.aldric.bank;

/** How the bank behaves at the moment. */
enum Fault {
	NONE,
	/** Answers after 1.5 seconds. */
	SLOW,
	/** Refuses every new payment. */
	REJECT,
	/** Pays, and then says nothing until the caller has given up. */
	SILENT_AFTER_PAYING,
	/** Says nothing and pays nothing. For the caller this looks the same as the one above. */
	SILENT_WITHOUT_PAYING,
	/** Every request fails, also a question about a status. */
	OFFLINE,
	/** Answers correctly, but the money leaves twice. Only the statement shows it. */
	PAYS_TWICE
}
