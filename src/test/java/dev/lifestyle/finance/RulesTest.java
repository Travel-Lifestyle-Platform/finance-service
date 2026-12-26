package dev.lifestyle.finance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** Pure rules: no Spring, no database. */
class RulesTest {

	private static final Set<String> CURRENCIES = Set.of("EUR", "USD", "JPY", "GBP", "BGN");

	private static ExpenseText.Parsed parse(String text) {
		return ExpenseText.parse(text, CURRENCIES);
	}

	@Test
	void readsOneLineExpenses() {
		assertEquals(new ExpenseText.Parsed("crackers", new BigDecimal("1.40"), "EUR"), parse("crackers 1.40 EUR"));
		assertEquals(new ExpenseText.Parsed("club", new BigDecimal("200"), "EUR"), parse("club 200"));
		assertEquals(new ExpenseText.Parsed("кафе", new BigDecimal("2.50"), "EUR"), parse("кафе 2,50€"));
		assertEquals(new ExpenseText.Parsed("ramen", new BigDecimal("400"), "JPY"), parse("ramen ¥400"));
		assertEquals(new ExpenseText.Parsed("ramen", new BigDecimal("400"), "JPY"), parse("400 jpy ramen"));
		assertEquals(new ExpenseText.Parsed("такси", new BigDecimal("12"), "BGN"), parse("такси 12 лв"));
		// "bus" is not a currency; a percentage or a size is not the amount.
		assertEquals(new ExpenseText.Parsed("2 bus", new BigDecimal("3"), "EUR"), parse("2 bus 3"));
		assertEquals(new ExpenseText.Parsed("мляко 3,5% 1л", new BigDecimal("2.19"), "EUR"), parse("мляко 3,5% 1л 2.19"));
		assertEquals(new ExpenseText.Parsed("lunch", null, "EUR"), parse("lunch"));
	}

	@Test
	void refusesWhatCannotBeAnExpense() {
		assertThrows(IllegalArgumentException.class, () -> parse("12.50"));
		assertThrows(IllegalArgumentException.class, () -> parse("hotel 300 CHF"));
		assertThrows(IllegalArgumentException.class, () -> parse("   "));
	}

	@Test
	void guessesCategoriesFromWords() {
		assertEquals(Category.GROCERIES, Category.guess("Яйца"));
		assertEquals(Category.GROCERIES, Category.guess("крекери"));
		assertEquals(Category.EATING_OUT, Category.guess("обяд с колеги"));
		assertEquals(Category.GOING_OUT, Category.guess("club"));
		assertEquals(Category.TRANSPORT, Category.guess("лизинг кола"));
		assertEquals(Category.HEALTH, Category.guess("аптека"));
		assertEquals(Category.OTHER, Category.guess("xyz"));
		assertEquals("крекери с мед", Category.key("  Крекери   с мед "));
	}

	@Test
	void readsTheEcbTable() throws Exception {
		String xml = """
				<?xml version="1.0" encoding="UTF-8"?>
				<gesmes:Envelope xmlns:gesmes="http://www.gesmes.org/xml/2002-08-01" xmlns="http://www.ecb.int/vocabulary/2002-08-01/eurofxref">
				<Cube><Cube time='2026-12-24'><Cube currency='USD' rate='1.0695'/><Cube currency='JPY' rate='173.21'/></Cube></Cube>
				</gesmes:Envelope>""";
		var rates = Rates.parse(xml.getBytes(StandardCharsets.UTF_8));
		assertEquals(new Rates.Rate(new BigDecimal("173.21"), LocalDate.parse("2026-12-24")), rates.get("JPY"));
		assertEquals(2, rates.size());
		assertEquals(new BigDecimal("2.31"), Rates.toEur(new BigDecimal("400"), new BigDecimal("173.21")));
		// A DOCTYPE (entity tricks) is refused outright.
		assertThrows(Exception.class, () -> Rates.parse("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><Cube>&e;</Cube>".getBytes()));
	}

	@Test
	void incomeDecryptsOnlyForItsOwnerAndField() {
		String key = Base64.getEncoder().encodeToString(new byte[32]);
		IncomeCipher cipher = new IncomeCipher("k1:" + key);
		UUID alice = UUID.randomUUID();
		IncomeCipher.Sealed sealed = cipher.seal(alice, "income:base", "2500.00");
		assertEquals("2500.00", cipher.open(alice, "income:base", sealed));
		assertNotEquals("2500.00", new String(sealed.ciphertext(), StandardCharsets.ISO_8859_1));
		assertThrows(IllegalStateException.class, () -> cipher.open(UUID.randomUUID(), "income:base", sealed));
		assertThrows(IllegalStateException.class, () -> cipher.open(alice, "income:2026-12", sealed));
		byte[] tampered = sealed.ciphertext().clone();
		tampered[tampered.length - 1] ^= 1;
		assertThrows(IllegalStateException.class, () -> cipher.open(alice, "income:base", new IncomeCipher.Sealed(tampered, "k1")));
		// A rotated key still opens old values; new values use the newest key.
		IncomeCipher rotated = new IncomeCipher("k1:" + key + ",k2:" + Base64.getEncoder().encodeToString(new byte[32]).replace('A', 'B'));
		assertEquals("2500.00", rotated.open(alice, "income:base", sealed));
		assertEquals("k2", rotated.seal(alice, "income:base", "1").keyId());
		assertThrows(IllegalStateException.class, () -> new IncomeCipher("").seal(alice, "income:base", "1"));
	}

	@Test
	void drawsTheCurveToToday() {
		ZoneId zone = ZoneId.of("Europe/Sofia");
		Clock clock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), zone);
		Expenses.Expense day2 = expense("2026-12-02T10:00:00Z", "10.00", "CONFIRMED", List.of());
		Expenses.Expense day5 = expense("2026-12-05T10:00:00Z", "5.50", "ESTIMATED",
			List.of(new Expenses.Line(1, "milk", "milk", new BigDecimal("5.50"), null), new Expenses.Line(2, "eggs", "eggs", null, null)));
		Expenses.Expense unknown = expense("2026-12-06T10:00:00Z", null, "CONFIRMED", List.of());
		MonthView.Month month = new MonthView(clock).of(YearMonth.of(2026, 12), List.of(day2, day5, unknown), new BigDecimal("600"), null);
		assertEquals(10, month.curve().size());
		assertEquals(0, BigDecimal.ZERO.compareTo(month.curve().get(0).spent()));
		assertEquals(new BigDecimal("15.50"), month.curve().get(9).spent());
		assertEquals(new BigDecimal("5.50"), month.estimated());
		assertEquals(2, month.missing());
		assertEquals(31, month.days());
		assertNull(month.byCategory().get(Category.TRAVEL));
		// A month still to come has no curve.
		assertEquals(0, new MonthView(clock).of(YearMonth.of(2027, 1), List.of(), null, null).curve().size());
	}

	private static Expenses.Expense expense(String at, String eur, String status, List<Expenses.Line> lines) {
		BigDecimal amount = eur == null ? null : new BigDecimal(eur);
		return new Expenses.Expense(UUID.randomUUID(), Instant.parse(at), Category.GROCERIES, "x", amount, "EUR", amount,
			BigDecimal.ONE, LocalDate.parse("2026-12-01"), status, "MANUAL", lines);
	}

}
