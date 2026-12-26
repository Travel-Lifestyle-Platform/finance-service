package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The optional plan: income (encrypted, ADR-024), recurring costs (base plan + one month different) and the rough
 * forecast built from them and the real spending. Recurring costs become expenses on their due day and ask "Paid?".
 */
@Service
class Plan {

	record Income(BigDecimal base, Map<String, BigDecimal> months) {
	}

	record Recurring(UUID id, String name, Category category, BigDecimal amount, String currency, int dayOfMonth,
			Map<String, MonthChange> months) {
	}

	record MonthChange(BigDecimal amount, boolean skipped) {
	}

	/** No category: every recurring cost is a fixed cost. */
	record NewRecurring(String name, BigDecimal amount, String currency, Integer dayOfMonth) {
	}

	/** All in EUR. {@code left} is null without income; {@code rough} = fewer than 3 full months of real spending. */
	record Forecast(BigDecimal income, BigDecimal recurring, BigDecimal variable, BigDecimal left, boolean rough, int months) {
	}

	private static final Pattern RECURRING_REF = Pattern.compile("recurring:([0-9a-f-]{36}):(\\d{4}-\\d{2})");

	private final JdbcClient db;

	private final Expenses expenses;

	private final Rates rates;

	private final IncomeCipher cipher;

	private final Clock clock;

	Plan(JdbcClient db, Expenses expenses, Rates rates, IncomeCipher cipher, Clock clock) {
		this.db = db;
		this.expenses = expenses;
		this.rates = rates;
		this.cipher = cipher;
		this.clock = clock;
	}

	// --- income -------------------------------------------------------------------------------------------------

	Income income(UUID identityId) {
		Map<String, BigDecimal> all = new TreeMap<>();
		db.sql("SELECT month, ciphertext, key_id FROM finance.income WHERE identity_id = ?").param(identityId)
			.query((rs, n) -> Map.entry(rs.getString(1), new IncomeCipher.Sealed(rs.getBytes(2), rs.getString(3)))).list()
			.forEach(e -> all.put(e.getKey(), new BigDecimal(cipher.open(identityId, "income:" + e.getKey(), e.getValue()))));
		BigDecimal base = all.remove("base");
		return new Income(base, all);
	}

	/** {@code month} "base" or "YYYY-MM"; amount null removes it. */
	@Transactional
	void setIncome(UUID identityId, String month, BigDecimal amount) {
		if (!month.equals("base")) {
			validMonth(month);
		}
		if (amount == null) {
			db.sql("DELETE FROM finance.income WHERE identity_id = ? AND month = ?").params(identityId, month).update();
			return;
		}
		IncomeCipher.Sealed sealed = cipher.seal(identityId, "income:" + month, ExpenseService.validAmount(amount).toPlainString());
		db.sql("""
				INSERT INTO finance.income (identity_id, month, ciphertext, key_id) VALUES (?, ?, ?, ?)
				ON CONFLICT (identity_id, month) DO UPDATE SET ciphertext = excluded.ciphertext, key_id = excluded.key_id
				""").params(identityId, month, sealed.ciphertext(), sealed.keyId()).update();
	}

	// --- recurring costs ----------------------------------------------------------------------------------------

	List<Recurring> recurring(UUID identityId) {
		Map<UUID, Map<String, MonthChange>> changes = new TreeMap<>();
		db.sql("""
				SELECT m.recurring_id, m.month, m.amount, m.skipped FROM finance.recurring_month m
				JOIN finance.recurring r USING (recurring_id) WHERE r.identity_id = ?
				""").param(identityId)
			.query((rs, n) -> {
				changes.computeIfAbsent(rs.getObject(1, UUID.class), k -> new TreeMap<>())
					.put(rs.getString(2), new MonthChange(rs.getBigDecimal(3), rs.getBoolean(4)));
				return null;
			}).list();
		return db.sql("SELECT recurring_id, name, category, amount, currency, day_of_month FROM finance.recurring WHERE identity_id = ? ORDER BY day_of_month, name")
			.param(identityId)
			.query((rs, n) -> new Recurring(rs.getObject(1, UUID.class), rs.getString(2), Category.valueOf(rs.getString(3)),
				rs.getBigDecimal(4), rs.getString(5), rs.getInt(6), changes.getOrDefault(rs.getObject(1, UUID.class), Map.of())))
			.list();
	}

	@Transactional
	UUID addRecurring(UUID identityId, NewRecurring r) {
		String currency = currency(r.currency());
		return db.sql("""
				INSERT INTO finance.recurring (identity_id, name, category, amount, currency, day_of_month)
				VALUES (?, ?, ?, ?, ?, ?) RETURNING recurring_id
				""").params(identityId, name(r.name()), Category.FIXED.name(), amount(r.amount()), currency, day(r.dayOfMonth()))
			.query(UUID.class).single();
	}

	@Transactional
	void changeRecurring(UUID identityId, UUID id, NewRecurring r) {
		int changed = db.sql("""
				UPDATE finance.recurring SET name = ?, amount = ?, currency = ?, day_of_month = ?
				WHERE identity_id = ? AND recurring_id = ?
				""").params(name(r.name()), amount(r.amount()), currency(r.currency()), day(r.dayOfMonth()), identityId, id)
			.update();
		if (changed == 0) {
			throw new Errors.NotFound();
		}
	}

	/** Expenses already created stay (they are history); only the plan goes. */
	@Transactional
	void deleteRecurring(UUID identityId, UUID id) {
		if (db.sql("DELETE FROM finance.recurring WHERE identity_id = ? AND recurring_id = ?").params(identityId, id).update() == 0) {
			throw new Errors.NotFound();
		}
	}

	/** One month different: another amount, skipped, or back to the plan (amount null and not skipped). */
	@Transactional
	void setMonth(UUID identityId, UUID id, String month, BigDecimal amount, boolean skipped) {
		validMonth(month);
		owned(identityId, id);
		if (amount == null && !skipped) {
			db.sql("DELETE FROM finance.recurring_month WHERE recurring_id = ? AND month = ?").params(id, month).update();
			return;
		}
		db.sql("""
				INSERT INTO finance.recurring_month (recurring_id, month, amount, skipped) VALUES (?, ?, ?, ?)
				ON CONFLICT (recurring_id, month) DO UPDATE SET amount = excluded.amount, skipped = excluded.skipped
				""").params(id, month, ExpenseService.validAmount(amount), skipped).update();
	}

	/**
	 * Costs due by today in the current month become expenses waiting for "Paid?". Runs on every read, so nothing waits
	 * for a scheduler; {@code source_ref} makes it happen once per cost and month.
	 */
	@Transactional
	void materialize(UUID identityId) {
		LocalDate today = LocalDate.now(clock);
		YearMonth month = YearMonth.from(today);
		ZoneId zone = clock.getZone();
		for (Recurring r : recurring(identityId)) {
			MonthChange change = r.months().get(month.toString());
			LocalDate due = month.atDay(Math.min(r.dayOfMonth(), month.lengthOfMonth()));
			if (due.isAfter(today) || (change != null && change.skipped())) {
				continue;
			}
			BigDecimal amount = change != null && change.amount() != null ? change.amount() : r.amount();
			expenses.insert(new Expenses.New(identityId, due.atTime(LocalTime.NOON).atZone(zone).toInstant(), r.category(), r.name(),
				amount, r.currency(), rates.rate(r.currency()), "UNCONFIRMED", "RECURRING", "recurring:" + r.id() + ":" + month));
		}
	}

	/** Deleting a recurring cost's expense = "not this month". */
	void skipIfRecurring(UUID identityId, String sourceRef) {
		Matcher m = sourceRef == null ? null : RECURRING_REF.matcher(sourceRef);
		if (m != null && m.matches() && exists(identityId, UUID.fromString(m.group(1)))) {
			setMonth(identityId, UUID.fromString(m.group(1)), m.group(2), null, true);
		}
	}

	// --- forecast -----------------------------------------------------------------------------------------------

	Forecast forecast(UUID identityId) {
		YearMonth month = YearMonth.now(clock);
		Income income = income(identityId);
		BigDecimal monthIncome = income.months().getOrDefault(month.toString(), income.base());
		BigDecimal recurring = BigDecimal.ZERO;
		for (Recurring r : recurring(identityId)) {
			MonthChange change = r.months().get(month.toString());
			if (change != null && change.skipped()) {
				continue;
			}
			BigDecimal amount = change != null && change.amount() != null ? change.amount() : r.amount();
			recurring = recurring.add(Rates.toEur(amount, rates.rate(r.currency()).rate()));
		}
		// Variable spending: everything except recurring costs, averaged over the last full months that have any.
		ZoneId zone = clock.getZone();
		BigDecimal total = BigDecimal.ZERO;
		int months = 0;
		for (int back = 1; back <= 3; back++) {
			YearMonth m = month.minusMonths(back);
			BigDecimal spent = variable(identityId, m.atDay(1).atStartOfDay(zone).toInstant(), m.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant());
			if (spent != null) {
				total = total.add(spent);
				months++;
			}
		}
		BigDecimal variable;
		if (months > 0) {
			variable = total.divide(BigDecimal.valueOf(months), 2, RoundingMode.HALF_EVEN);
		}
		else {
			// No history yet: this month so far, a lower bound that gets better as real data comes in.
			BigDecimal soFar = variable(identityId, month.atDay(1).atStartOfDay(zone).toInstant(), clock.instant());
			variable = soFar == null ? BigDecimal.ZERO : soFar;
		}
		BigDecimal left = monthIncome == null ? null : monthIncome.subtract(recurring).subtract(variable);
		return new Forecast(monthIncome, recurring, variable, left, months < 3, months);
	}

	private BigDecimal variable(UUID identityId, Instant from, Instant to) {
		return db.sql("""
				SELECT sum(amount_eur) FROM finance.expense
				WHERE identity_id = ? AND source <> 'RECURRING' AND spent_at >= ? AND spent_at < ? AND amount_eur IS NOT NULL
				""").params(identityId, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to)).query(BigDecimal.class).optional()
			.orElse(null);
	}

	private boolean exists(UUID identityId, UUID id) {
		return db.sql("SELECT count(*) FROM finance.recurring WHERE identity_id = ? AND recurring_id = ?").params(identityId, id)
			.query(Long.class).single() > 0;
	}

	private void owned(UUID identityId, UUID id) {
		if (!exists(identityId, id)) {
			throw new Errors.NotFound();
		}
	}

	private String currency(String currency) {
		String code = currency == null ? "EUR" : currency.toUpperCase();
		rates.rate(code);
		return code;
	}

	private static void validMonth(String month) {
		if (!month.matches("\\d{4}-(0[1-9]|1[0-2])")) {
			throw new IllegalArgumentException("A month looks like 2026-12.");
		}
	}

	private static String name(String name) {
		String n = name == null ? "" : name.trim();
		if (n.isEmpty() || n.length() > 100) {
			throw new IllegalArgumentException("A recurring cost needs a name (1 to 100 characters).");
		}
		return n;
	}

	private static BigDecimal amount(BigDecimal amount) {
		if (amount == null) {
			throw new IllegalArgumentException("A recurring cost needs an amount.");
		}
		return ExpenseService.validAmount(amount);
	}

	private static int day(Integer day) {
		if (day == null || day < 1 || day > 31) {
			throw new IllegalArgumentException("The day of the month is 1 to 31.");
		}
		return day;
	}

}
