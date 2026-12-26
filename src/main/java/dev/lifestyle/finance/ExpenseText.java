package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads one line like "crackers 1.40 EUR", "club 200", "ramen ¥400" or "кафе 2,50€": the last number is the amount, a
 * currency code or sign next to it is the currency (EUR when none), the rest is the note. No number = amount unknown.
 */
final class ExpenseText {

	record Parsed(String note, BigDecimal amount, String currency) {
	}

	private static final Map<String, String> SIGNS = Map.of("€", "EUR", "$", "USD", "£", "GBP", "¥", "JPY", "евро", "EUR",
		"eur", "EUR", "лв", "BGN", "лв.", "BGN");

	// [sign] number [sign/code]; the number has up to two decimals with "." or ",". Not part of a longer word ("4,5%" or "1,2л").
	private static final Pattern AMOUNT = Pattern.compile(
		"(?<![\\p{L}\\p{N}.,])([€$£¥])?\\s?(\\d{1,9}(?:[.,]\\d{1,2})?)(?:\\s?([€$£¥]|[A-Za-z]{3}\\b|евро|лв\\.?))?(?![\\p{L}\\p{N}%])");

	private ExpenseText() {
	}

	/** {@code currencies}: the codes that can be used (ECB table + EUR); a three-letter word not in it stays in the note. */
	static Parsed parse(String text, Set<String> currencies) {
		String line = text == null ? "" : text.trim().replaceAll("\\s+", " ");
		Matcher m = AMOUNT.matcher(line);
		Matcher last = null;
		int start = 0;
		int end = 0;
		String sign = null;
		String number = null;
		String after = null;
		while (m.find()) {
			String code = m.group(3);
			// "2 bus" must not read "bus" as a currency: an unknown code counts only in capitals ("300 CHF" → no rate).
			if (code != null && code.matches("[A-Za-z]{3}") && !code.equals(code.toUpperCase(Locale.ROOT))
					&& !SIGNS.containsKey(code.toLowerCase(Locale.ROOT)) && !currencies.contains(code.toUpperCase(Locale.ROOT))) {
				code = null;
			}
			last = m;
			start = m.start();
			end = code == null ? m.end(2) : m.end();
			sign = m.group(1);
			number = m.group(2);
			after = code;
		}
		if (last == null) {
			return new Parsed(validNote(line), null, "EUR");
		}
		String note = (line.substring(0, start) + " " + line.substring(end)).trim().replaceAll("\\s+", " ");
		String currency = currency(sign != null ? sign : after, currencies);
		return new Parsed(validNote(note), new BigDecimal(number.replace(',', '.')), currency);
	}

	private static String currency(String token, Set<String> currencies) {
		if (token == null) {
			return "EUR";
		}
		String mapped = SIGNS.get(token.toLowerCase(Locale.ROOT));
		String code = mapped != null ? mapped : token.toUpperCase(Locale.ROOT);
		if (!code.equals("EUR") && !currencies.contains(code)) {
			throw new IllegalArgumentException("Currency " + code + " has no exchange rate.");
		}
		return code;
	}

	private static String validNote(String note) {
		if (note.isEmpty()) {
			throw new IllegalArgumentException("Write what it was, e.g. \"crackers 1.40\".");
		}
		if (note.length() > 200) {
			throw new IllegalArgumentException("A note can be up to 200 characters.");
		}
		return note;
	}

}
