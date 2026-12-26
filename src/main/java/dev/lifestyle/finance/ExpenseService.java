package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ExpenseService {

	/** A new expense: {@code text} alone ("crackers 1.40 EUR"), or the fields; a given field wins over the text. */
	record Input(String text, String note, BigDecimal amount, String currency, String category, Instant spentAt) {
	}

	/** A change; null = unchanged. {@code lines}: amounts for lines of a trip or receipt. */
	record Change(String note, BigDecimal amount, String currency, String category, Instant spentAt, List<LineAmount> lines) {
	}

	record LineAmount(int position, BigDecimal amount) {
	}

	private final Expenses expenses;

	private final Rates rates;

	private final Plan plan;

	private final Clock clock;

	ExpenseService(Expenses expenses, Rates rates, Plan plan, Clock clock) {
		this.expenses = expenses;
		this.rates = rates;
		this.plan = plan;
		this.clock = clock;
	}

	@Transactional
	Expenses.Expense add(UUID identityId, Input in) {
		ExpenseText.Parsed parsed = in.text() == null || in.text().isBlank() ? null : ExpenseText.parse(in.text(), rates.currencies());
		String note = in.note() != null ? validNote(in.note()) : parsed != null ? parsed.note() : validNote("");
		BigDecimal amount = validAmount(in.amount() != null ? in.amount() : parsed != null ? parsed.amount() : null);
		String currency = in.currency() != null ? in.currency().toUpperCase() : parsed != null ? parsed.currency() : "EUR";
		Category category = in.category() != null ? category(in.category()) : guess(identityId, note);
		if (in.category() != null) {
			expenses.remember(identityId, Category.key(note), category);
		}
		Instant spentAt = in.spentAt() != null ? notInFuture(in.spentAt()) : clock.instant();
		UUID id = expenses.insert(new Expenses.New(identityId, spentAt, category, note, amount, currency, rates.rate(currency),
			"CONFIRMED", "MANUAL", null)).orElseThrow();
		return expenses.find(identityId, id).orElseThrow();
	}

	/** The month's expenses; recurring costs due by today appear first (they ask "Paid?"). */
	@Transactional
	List<Expenses.Expense> month(UUID identityId, YearMonth month) {
		plan.materialize(identityId);
		ZoneId zone = clock.getZone();
		return expenses.between(identityId, month.atDay(1).atStartOfDay(zone).toInstant(),
			month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant());
	}

	@Transactional
	Expenses.Expense change(UUID identityId, UUID id, Change c) {
		Expenses.Expense e = expenses.find(identityId, id).orElseThrow(Errors.NotFound::new);
		if (c.lines() != null && !c.lines().isEmpty()) {
			for (LineAmount line : c.lines()) {
				if (e.lines().stream().noneMatch(l -> l.position() == line.position())) {
					throw new IllegalArgumentException("No such line.");
				}
				expenses.setLineAmount(id, line.position(), validAmount(line.amount()));
			}
			expenses.sumLines(id);
			e = expenses.find(identityId, id).orElseThrow();
		}
		String note = c.note() != null ? validNote(c.note()) : e.note();
		Category category = c.category() != null ? category(c.category()) : e.category();
		if (c.category() != null) {
			expenses.remember(identityId, Category.key(note), category);
		}
		String currency = c.currency() != null ? c.currency().toUpperCase() : e.currency();
		// Snapshot: the rate of the day it was entered stays, unless the currency changes.
		Rates.Rate rate = currency.equals(e.currency()) ? new Rates.Rate(e.rate(), e.rateDate()) : rates.rate(currency);
		BigDecimal amount = c.amount() != null && e.lines().isEmpty() ? validAmount(c.amount()) : e.amount();
		Instant spentAt = c.spentAt() != null ? notInFuture(c.spentAt()) : e.spentAt();
		expenses.update(identityId, id, spentAt, category, note, amount, currency, rate, e.status());
		return expenses.find(identityId, id).orElseThrow();
	}

	/** "Paid?" → yes, and an estimate becomes real; an amount given here replaces the estimate. */
	@Transactional
	Expenses.Expense confirm(UUID identityId, UUID id, BigDecimal amount) {
		Expenses.Expense e = expenses.find(identityId, id).orElseThrow(Errors.NotFound::new);
		BigDecimal value = amount != null ? validAmount(amount) : e.amount();
		if (value == null) {
			throw new IllegalArgumentException("Enter the amount first.");
		}
		expenses.update(identityId, id, e.spentAt(), e.category(), e.note(), value, e.currency(), new Rates.Rate(e.rate(), e.rateDate()),
			"CONFIRMED");
		return expenses.find(identityId, id).orElseThrow();
	}

	/** Deleting a recurring cost's expense skips that month, so it is not created again. */
	@Transactional
	void delete(UUID identityId, UUID id) {
		expenses.sourceRef(identityId, id).ifPresent(ref -> plan.skipIfRecurring(identityId, ref));
		if (!expenses.delete(identityId, id)) {
			throw new Errors.NotFound();
		}
	}

	Category guess(UUID identityId, String note) {
		return expenses.choice(identityId, Category.key(note)).orElseGet(() -> Category.guess(note));
	}

	private Instant notInFuture(Instant at) {
		if (at.isAfter(clock.instant().plusSeconds(86_400))) {
			throw new IllegalArgumentException("An expense cannot be in the future.");
		}
		return at;
	}

	static Category category(String name) {
		return Category.parse(name).orElseThrow(() -> new IllegalArgumentException("Unknown category."));
	}

	static String validNote(String note) {
		String n = note == null ? "" : note.trim();
		if (n.isEmpty() || n.length() > 200) {
			throw new IllegalArgumentException("Write what it was (1 to 200 characters).");
		}
		return n;
	}

	static BigDecimal validAmount(BigDecimal amount) {
		if (amount == null) {
			return null;
		}
		if (amount.signum() < 0 || amount.stripTrailingZeros().scale() > 2 || amount.compareTo(new BigDecimal("999999999999")) > 0) {
			throw new IllegalArgumentException("An amount is a positive number with up to two decimals.");
		}
		return amount;
	}

}
