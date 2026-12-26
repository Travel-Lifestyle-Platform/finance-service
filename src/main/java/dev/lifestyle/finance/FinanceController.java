package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class FinanceController {

	record Amount(BigDecimal amount) {
	}

	record Budget(BigDecimal monthlyEur) {
	}

	record MonthAmount(String month, BigDecimal amount, Boolean skipped) {
	}

	private final ExpenseService expenses;

	private final Expenses store;

	private final Plan plan;

	private final MonthView view;

	private final Rates rates;

	private final People people;

	private final Clock clock;

	FinanceController(ExpenseService expenses, Expenses store, Plan plan, MonthView view, Rates rates, People people, Clock clock) {
		this.expenses = expenses;
		this.store = store;
		this.plan = plan;
		this.view = view;
		this.rates = rates;
		this.people = people;
		this.clock = clock;
	}

	@GetMapping("/expenses")
	List<Expenses.Expense> list(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String month) {
		return expenses.month(people.identityId(jwt), month(month));
	}

	@PostMapping("/expenses")
	Expenses.Expense add(@AuthenticationPrincipal Jwt jwt, @RequestBody ExpenseService.Input in) {
		return expenses.add(people.identityId(jwt), in);
	}

	@PatchMapping("/expenses/{id}")
	Expenses.Expense change(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody ExpenseService.Change change) {
		return expenses.change(people.identityId(jwt), id, change);
	}

	@PostMapping("/expenses/{id}/confirm")
	Expenses.Expense confirm(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody(required = false) Amount body) {
		return expenses.confirm(people.identityId(jwt), id, body == null ? null : body.amount());
	}

	@DeleteMapping("/expenses/{id}")
	ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
		expenses.delete(people.identityId(jwt), id);
		return ResponseEntity.noContent().build();
	}

	/** The category the app would pick for a text, before saving (quick-add shows it). */
	@GetMapping("/categories/guess")
	Map<String, Category> guess(@AuthenticationPrincipal Jwt jwt, @RequestParam String text) {
		String note = ExpenseText.parse(text, rates.currencies()).note();
		return Map.of("category", expenses.guess(people.identityId(jwt), note));
	}

	@GetMapping("/month")
	MonthView.Month month(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String month) {
		UUID identityId = people.identityId(jwt);
		YearMonth m = month(month);
		List<Expenses.Expense> list = expenses.month(identityId, m);
		Plan.Forecast forecast = m.equals(YearMonth.now(clock)) ? plan.forecast(identityId) : null;
		return view.of(m, list, store.budget(identityId).orElse(null), forecast);
	}

	/**
	 * Only the derived "left per month" (ADR-010): what Travel may know. Income and costs never leave Finance.
	 * {@code left} is null when the person has no income set.
	 */
	@GetMapping("/available")
	Map<String, Object> available(@AuthenticationPrincipal Jwt jwt) {
		Plan.Forecast f = plan.forecast(people.identityId(jwt));
		Map<String, Object> answer = new java.util.HashMap<>();
		answer.put("leftPerMonth", f.left());
		answer.put("rough", f.rough());
		return answer;
	}

	@PutMapping("/budget")
	ResponseEntity<Void> budget(@AuthenticationPrincipal Jwt jwt, @RequestBody Budget budget) {
		if (budget.monthlyEur() == null) {
			throw new IllegalArgumentException("Enter the monthly budget.");
		}
		store.setBudget(people.identityId(jwt), ExpenseService.validAmount(budget.monthlyEur()));
		return ResponseEntity.noContent().build();
	}

	/** Today's table, for picking a currency and previewing the EUR amount. */
	@GetMapping("/rates")
	Map<String, Object> rates() {
		return Map.of("currencies", rates.currencies(), "rates", rates.currencies().stream()
			.collect(java.util.stream.Collectors.toMap(c -> c, c -> rates.rate(c).rate())));
	}

	// --- plan: income (only ever shown to its owner) and recurring costs ----------------------------------------

	@GetMapping("/income")
	Plan.Income income(@AuthenticationPrincipal Jwt jwt) {
		return plan.income(people.identityId(jwt));
	}

	/** {"month": "base" | "YYYY-MM", "amount": 2000 | null} */
	@PutMapping("/income")
	ResponseEntity<Void> setIncome(@AuthenticationPrincipal Jwt jwt, @RequestBody MonthAmount body) {
		plan.setIncome(people.identityId(jwt), body.month() == null ? "base" : body.month(), body.amount());
		return ResponseEntity.noContent().build();
	}

	@GetMapping("/recurring")
	List<Plan.Recurring> recurring(@AuthenticationPrincipal Jwt jwt) {
		return plan.recurring(people.identityId(jwt));
	}

	@PostMapping("/recurring")
	Map<String, UUID> addRecurring(@AuthenticationPrincipal Jwt jwt, @RequestBody Plan.NewRecurring body) {
		return Map.of("id", plan.addRecurring(people.identityId(jwt), body));
	}

	@PutMapping("/recurring/{id}")
	ResponseEntity<Void> changeRecurring(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Plan.NewRecurring body) {
		plan.changeRecurring(people.identityId(jwt), id, body);
		return ResponseEntity.noContent().build();
	}

	@DeleteMapping("/recurring/{id}")
	ResponseEntity<Void> deleteRecurring(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
		plan.deleteRecurring(people.identityId(jwt), id);
		return ResponseEntity.noContent().build();
	}

	/** {"month": "YYYY-MM", "amount": 250 | null, "skipped": false} — null amount and not skipped = back to the plan. */
	@PutMapping("/recurring/{id}/month")
	ResponseEntity<Void> setMonth(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody MonthAmount body) {
		if (body.month() == null) {
			throw new IllegalArgumentException("Which month?");
		}
		plan.setMonth(people.identityId(jwt), id, body.month(), body.amount(), Boolean.TRUE.equals(body.skipped()));
		return ResponseEntity.noContent().build();
	}

	private YearMonth month(String month) {
		if (month == null || month.isBlank()) {
			return YearMonth.now(clock);
		}
		try {
			return YearMonth.parse(month);
		}
		catch (DateTimeParseException e) {
			throw new IllegalArgumentException("A month looks like 2026-12.");
		}
	}

}
