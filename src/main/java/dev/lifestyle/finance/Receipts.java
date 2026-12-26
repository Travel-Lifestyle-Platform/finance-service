package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shopping trips and receipts. Ticks from Shopping become one estimated expense per trip (ticks within an hour); a
 * receipt confirmed on the phone (the photo never leaves it, ADR-009/020) replaces the trips around its time and tells
 * Shopping the real prices.
 */
@RestController
class Receipts {

	/** {@code receiptId} comes from the phone, so sending the same receipt twice records it once. */
	record Receipt(UUID receiptId, String store, Instant purchasedAt, String currency, BigDecimal total, String category,
			List<ReceiptLine> lines) {
	}

	record ReceiptLine(String name, BigDecimal amount, String productKey) {
	}

	record Match(String name, String productKey, BigDecimal estimate) {
	}

	/** {@code shopping.purchase.recorded.v1} data (ADR-023). */
	record Purchase(UUID purchaseId, String productName, String productKey, Instant boughtAt, Estimate estimate) {
	}

	record Estimate(BigDecimal amount, String currency) {
	}

	private final Expenses expenses;

	private final Rates rates;

	private final Outbox outbox;

	private final People people;

	private final Clock clock;

	Receipts(Expenses expenses, Rates rates, Outbox outbox, People people, Clock clock) {
		this.expenses = expenses;
		this.rates = rates;
		this.outbox = outbox;
		this.people = people;
		this.clock = clock;
	}

	/** A tick in the store: joins the open trip or starts one. A repeated event changes nothing. */
	@Transactional
	void recordPurchase(UUID identityId, Purchase p) {
		if (p.purchaseId() == null || p.boughtAt() == null || p.productName() == null || expenses.hasPurchase(p.purchaseId())) {
			return;
		}
		Rates.Rate eur = rates.rate("EUR");
		UUID trip = expenses.openTrip(identityId, p.boughtAt()).orElseGet(() -> expenses.insert(new Expenses.New(identityId,
			p.boughtAt(), Category.GROCERIES, "Groceries (estimated)", null, "EUR", eur, "ESTIMATED", "SHOPPING",
			"trip:" + p.purchaseId())).orElseThrow());
		BigDecimal amount = null;
		if (p.estimate() != null && p.estimate().amount() != null) {
			String currency = p.estimate().currency() == null ? "EUR" : p.estimate().currency();
			amount = Rates.toEur(p.estimate().amount(), rates.rate(currency).rate());
		}
		String name = p.productName().length() > 100 ? p.productName().substring(0, 100) : p.productName();
		expenses.addLine(trip, new Expenses.Line(expenses.nextPosition(trip), name, p.productKey(), amount, p.boughtAt()), p.purchaseId());
		expenses.sumLines(trip);
	}

	/** What was ticked around a receipt's time: the confirm screen offers these as matches for its lines. */
	@GetMapping("/receipts/matches")
	List<Match> matches(@AuthenticationPrincipal Jwt jwt, @RequestParam Instant at) {
		UUID identityId = people.identityId(jwt);
		List<Match> matches = new ArrayList<>();
		for (UUID trip : expenses.tripsAround(identityId, at)) {
			expenses.find(identityId, trip).ifPresent(e -> e.lines().forEach(l -> matches.add(new Match(l.name(), l.productKey(), l.amount()))));
		}
		return matches;
	}

	@PostMapping("/receipts")
	@Transactional
	Expenses.Expense confirm(@AuthenticationPrincipal Jwt jwt, @RequestBody Receipt r) {
		UUID identityId = people.identityId(jwt);
		if (r.receiptId() == null || r.purchasedAt() == null || r.lines() == null || r.lines().isEmpty() || r.lines().size() > 200) {
			throw new IllegalArgumentException("A receipt needs an id, a time and 1 to 200 lines.");
		}
		if (r.purchasedAt().isAfter(clock.instant().plusSeconds(86_400))) {
			throw new IllegalArgumentException("A receipt cannot be in the future.");
		}
		String currency = r.currency() == null ? "EUR" : r.currency().toUpperCase();
		BigDecimal sum = BigDecimal.ZERO;
		for (ReceiptLine line : r.lines()) {
			if (line.name() == null || line.name().isBlank() || line.name().length() > 100 || line.amount() == null) {
				throw new IllegalArgumentException("Every line needs a name (up to 100 characters) and an amount.");
			}
			// Discounts are lines with a negative amount ("ОТСТЪПКИ 1.52-"); they lower the total.
			sum = sum.add(line.amount());
		}
		BigDecimal total = ExpenseService.validAmount(r.total() != null ? r.total() : sum.max(BigDecimal.ZERO));
		String store = r.store() == null || r.store().isBlank() ? "Receipt" : r.store().trim();
		Category category = r.category() == null ? Category.GROCERIES : ExpenseService.category(r.category());
		var id = expenses.insert(new Expenses.New(identityId, r.purchasedAt(), category, ExpenseService.validNote(store), total,
			currency, rates.rate(currency), "CONFIRMED", "RECEIPT", "receipt:" + r.receiptId()));
		if (id.isEmpty()) {
			// Sent before: the same answer, no second expense, no second event.
			return expenses.bySourceRef(identityId, "receipt:" + r.receiptId()).orElseThrow(Errors.NotFound::new);
		}
		int position = 1;
		List<Map<String, Object>> priced = new ArrayList<>();
		for (ReceiptLine line : r.lines()) {
			// Lines keep the sign; a negative line (discount) is stored as part of the note, the expense total is what counts.
			BigDecimal amount = line.amount().signum() < 0 ? null : line.amount();
			String name = line.amount().signum() < 0 ? line.name().trim() + " (" + line.amount().toPlainString() + ")" : line.name().trim();
			expenses.addLine(id.get(), new Expenses.Line(position++, name.length() > 100 ? name.substring(0, 100) : name, line.productKey(),
				amount == null ? BigDecimal.ZERO : amount, r.purchasedAt()), null);
			if (line.productKey() != null && amount != null) {
				priced.add(Map.of("productKey", line.productKey(), "name", line.name().trim(), "amount", amount));
			}
		}
		for (UUID trip : expenses.tripsAround(identityId, r.purchasedAt())) {
			expenses.delete(identityId, trip);
		}
		outbox.add("receipt.confirmed", 1, identityId, Map.of("receiptId", r.receiptId(), "store", store,
			"purchasedAt", r.purchasedAt(), "currency", currency, "lines", priced));
		return expenses.find(identityId, id.get()).orElseThrow();
	}

}
