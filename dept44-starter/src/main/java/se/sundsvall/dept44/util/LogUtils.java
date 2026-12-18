package se.sundsvall.dept44.util;

import java.util.Optional;

public final class LogUtils {

	private LogUtils() {}

	/**
	 * Sanitizes a string to make it safe for logging by removing or replacing potentially harmful characters.
	 * The purpose is to prevent Log injection: https://owasp.org/www-community/attacks/Log_Injection
	 *
	 * <p>
	 * This method performs the following transformations on the input string:
	 * <ul>
	 * <li>Replaces newline ({@code \n}), carriage return ({@code \r}), next line (U+0085), line separator (U+2028) and
	 * paragraph separator (U+2029) characters with spaces.</li>
	 * <li>Removes all Unicode control characters (category Cc) and format characters (category Cf), such as
	 * bidirectional overrides and zero-width characters. Letters outside ASCII, such as å, ä and ö, are kept.</li>
	 * <li>Removes percent signs ({@code %}) and backslashes ({@code \}) to prevent log injection or formatting issues.</li>
	 * </ul>
	 * 
	 * If the input is {@code null}, the method returns {@code null}.
	 *
	 * <p>
	 * <strong>Note:</strong> this method does <em>not</em> mask personal data (PII) - it only guards against log
	 * injection. To mask Swedish personal identity numbers, UUIDs/{@code partyId} and e-mail addresses, use
	 * {@link se.sundsvall.dept44.util.PiiMasker#maskPii(String)}.
	 *
	 * @param  input the string to sanitize
	 * @return       a sanitized version of the input string suitable for logging, or {@code null} if the input was
	 *               {@code null}
	 * @see          se.sundsvall.dept44.util.PiiMasker#maskPii(String)
	 */
	public static String sanitizeForLogging(String input) {
		return Optional.ofNullable(input)
			.map(string -> string
				// Replace all line breaks with spaces.
				.replaceAll("[\\r\\n\\u0085\\u2028\\u2029]", " ")
				// Remove all Unicode control and format characters.
				.replaceAll("[\\p{Cc}\\p{Cf}]", "")
				// Escape or remove other potentially harmful characters.
				.replaceAll("[%\\\\]", ""))
			.orElse(null);
	}
}
