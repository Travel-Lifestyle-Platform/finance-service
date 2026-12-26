package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

/** One month at a glance: spending curve against the budget line, totals by category, and what still needs an answer. */
@Component
class MonthView {

	record Point(int day, BigDecimal spent) {
	}

	record Prompt(UUID id, String note, BigDecimal amount, String currency) {
	}

	/** Amounts in EUR. {@code curve} runs to today in the current month; {@code missing} counts unknown amounts this month. */
	record Month(String month, int days, BigDecimal budget, BigDecimal spent, BigDecimal estimated,
			Map<Category, BigDecimal> byCategory, List<Point> curve, int missing, List<Prompt> paid, Plan.Forecast forecast) {
	}

	private final Clock clock;

	MonthView(Clock clock) {
		this.clock = clock;
	}

	Month of(YearMonth month, List<Expenses.Expense> expenses, BigDecimal budget, Plan.Forecast forecast) {
		LocalDate today = LocalDate.now(clock);
		int lastDay = month.equals(YearMonth.from(today)) ? today.getDayOfMonth()
				: month.isAfter(YearMonth.from(today)) ? 0 : month.lengthOfMonth();
		BigDecimal[] perDay = new BigDecimal[month.lengthOfMonth() + 1];
		Map<Category, BigDecimal> byCategory = new EnumMap<>(Category.class);
		BigDecimal spent = BigDecimal.ZERO;
		BigDecimal estimated = BigDecimal.ZERO;
		int missing = 0;
		List<Prompt> paid = new ArrayList<>();
		for (Expenses.Expense e : expenses) {
			missing += e.missing();
			if (e.status().equals("UNCONFIRMED")) {
				paid.add(new Prompt(e.id(), e.note(), e.amount(), e.currency()));
			}
			if (e.amountEur() == null) {
				continue;
			}
			int day = LocalDate.ofInstant(e.spentAt(), clock.getZone()).getDayOfMonth();
			perDay[day] = perDay[day] == null ? e.amountEur() : perDay[day].add(e.amountEur());
			byCategory.merge(e.category(), e.amountEur(), BigDecimal::add);
			spent = spent.add(e.amountEur());
			if (e.status().equals("ESTIMATED")) {
				estimated = estimated.add(e.amountEur());
			}
		}
		List<Point> curve = new ArrayList<>();
		BigDecimal running = BigDecimal.ZERO;
		for (int day = 1; day <= lastDay; day++) {
			if (perDay[day] != null) {
				running = running.add(perDay[day]);
			}
			curve.add(new Point(day, running));
		}
		return new Month(month.toString(), month.lengthOfMonth(), budget, spent, estimated, byCategory, curve, missing, paid, forecast);
	}

}
