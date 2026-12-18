package se.sundsvall.dept44.util;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

class LogUtilsTest {

	private static final char ESCAPE = 0x1B;
	private static final char ACKNOWLEDGE = 0x6;
	private static final char BACKSPACE = 0x8;
	private static final char DELETE = 0x7F;
	private static final char NEXT_LINE = 0x85;
	private static final char CONTROL_SEQUENCE_INTRODUCER = 0x9B;
	private static final char NO_BREAK_SPACE = 0xA0;
	private static final char COMBINING_RING_ABOVE = 0x30A;
	private static final char ZERO_WIDTH_SPACE = 0x200B;
	private static final char LINE_SEPARATOR = 0x2028;
	private static final char PARAGRAPH_SEPARATOR = 0x2029;
	private static final char RIGHT_TO_LEFT_OVERRIDE = 0x202E;
	private static final char BYTE_ORDER_MARK = 0xFEFF;

	@ParameterizedTest
	@MethodSource("sanitizeForLoggingArguments")
	void sanitizeForLogging(final String stringToSanitize, final String sanitizedString) {
		assertThat(LogUtils.sanitizeForLogging(stringToSanitize)).isEqualTo(sanitizedString);
	}

	private static Stream<Arguments> sanitizeForLoggingArguments() {
		return Stream.of(
			Arguments.of(null, null),
			Arguments.of("The \n\n\n string", "The     string"),
			Arguments.of("The \r\r\r string", "The     string"),
			Arguments.of("The \r\n\r\n\r\n string", "The        string"),
			Arguments.of("The string" + BACKSPACE, "The string"),
			Arguments.of("The string" + ACKNOWLEDGE, "The string"),
			Arguments.of("The string" + ESCAPE, "The string"),
			Arguments.of("The %string%", "The string"),
			Arguments.of("The \bstring\\", "The string"),
			// Unicode line breaks are replaced with spaces
			Arguments.of("The" + NEXT_LINE + "string", "The string"),
			Arguments.of("The" + LINE_SEPARATOR + "string", "The string"),
			Arguments.of("The" + PARAGRAPH_SEPARATOR + "string", "The string"),
			// Control and format characters are removed
			Arguments.of("The\tstring", "Thestring"),
			Arguments.of("The string" + DELETE, "The string"),
			Arguments.of("The " + CONTROL_SEQUENCE_INTRODUCER + "31mstring", "The 31mstring"),
			Arguments.of("The " + RIGHT_TO_LEFT_OVERRIDE + "string", "The string"),
			Arguments.of("The " + ZERO_WIDTH_SPACE + "string", "The string"),
			Arguments.of(BYTE_ORDER_MARK + "The string", "The string"),
			// Printable characters outside ASCII are kept
			Arguments.of("ÅsaÖdman", "ÅsaÖdman"),
			Arguments.of("A" + COMBINING_RING_ABOVE + "saÖdman", "A" + COMBINING_RING_ABOVE + "saÖdman"),
			Arguments.of("Č Đ Ŋ Š Ŧ Ž", "Č Đ Ŋ Š Ŧ Ž"),
			Arguments.of("Müller José", "Müller José"),
			Arguments.of("Дмитрий محمد", "Дмитрий محمد"),
			Arguments.of("The 👍 string", "The 👍 string"),
			Arguments.of("The" + NO_BREAK_SPACE + "string", "The" + NO_BREAK_SPACE + "string"));
	}
}
