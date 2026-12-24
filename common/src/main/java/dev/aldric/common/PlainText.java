package dev.aldric.common;

/** The rule for text from customers. */
public class PlainText {

	/**
	 * No control characters (Cntrl) and no halves of a character (Cs), such as \ud800 alone. PostgreSQL cannot
	 * store such a half and saves "?" instead, so a retry with the same text would look like another request.
	 */
	public static final String FORMAT = "[^\\p{Cntrl}\\p{Cs}]*";
	public static final String MESSAGE = "must not contain control characters or broken characters";

	private PlainText() {
	}
}
