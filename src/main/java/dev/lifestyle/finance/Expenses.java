package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** finance.expense and its lines. Every statement is scoped by {@code identity_id}. */
@Repository
class Expenses {

	record Line(int position, String name, String productKey, BigDecimal amount, Instant boughtAt) {
	}

	record Expense(UUID id, Instant spentAt, Category category, String note, BigDecimal amount, String currency,
			BigDecimal amountEur, BigDecimal rate, LocalDate rateDate, String status, String source, List<Line> lines) {

		/** How many amounts are still unknown: the expense itself (no lines) or each line without a price. */
		int missing() {
			if (lines.isEmpty()) {
				return amount == null ? 1 : 0;
			}
			return (int) lines.stream().filter(l -> l.amount() == null).count();
		}

	}

	/** What is written; {@code sourceRef} makes a repeated request or event a no-op. */
	record New(UUID identityId, Instant spentAt, Category category, String note, BigDecimal amount, String currency,
			Rates.Rate rate, String status, String source, String sourceRef) {
	}

	private static final String COLUMNS = "expense_id, spent_at, category, note, amount, currency, amount_eur, rate, rate_date, status, source";

	private final JdbcClient db;

	Expenses(JdbcClient db) {
		this.db = db;
	}

	/** Empty when {@code sourceRef} already exists. */
	Optional<UUID> insert(New e) {
		return db.sql("""
				INSERT INTO finance.expense (identity_id, spent_at, category, note, amount, currency, amount_eur, rate, rate_date, status, source, source_ref)
				VALUES (:identity, :spentAt, :category, :note, :amount, :currency, :eur, :rate, :rateDate, :status, :source, :ref)
				ON CONFLICT (source_ref) DO NOTHING RETURNING expense_id
				""")
			.param("identity", e.identityId()).param("spentAt", java.sql.Timestamp.from(e.spentAt()))
			.param("category", e.category().name()).param("note", e.note()).param("amount", e.amount())
			.param("currency", e.currency()).param("eur", Rates.toEur(e.amount(), e.rate().rate()))
			.param("rate", e.rate().rate()).param("rateDate", e.rate().date()).param("status", e.status())
			.param("source", e.source()).param("ref", e.sourceRef())
			.query(UUID.class).optional();
	}

	void addLine(UUID expenseId, Line line, UUID purchaseId) {
		db.sql("""
				INSERT INTO finance.expense_line (expense_id, position, name, product_key, amount, bought_at, purchase_id)
				VALUES (?, ?, ?, ?, ?, ?, ?)
				""").params(expenseId, line.position(), line.name(), line.productKey(), line.amount(),
				line.boughtAt() == null ? null : java.sql.Timestamp.from(line.boughtAt()), purchaseId).update();
	}

	boolean hasPurchase(UUID purchaseId) {
		return db.sql("SELECT count(*) FROM finance.expense_line WHERE purchase_id = ?").param(purchaseId).query(Long.class).single() > 0;
	}

	Optional<Expense> find(UUID identityId, UUID id) {
		return db.sql("SELECT " + COLUMNS + " FROM finance.expense WHERE identity_id = ? AND expense_id = ?")
			.params(identityId, id).query(this::row).optional().map(e -> withLines(List.of(e)).getFirst());
	}

	/** Only this person's: a receipt id someone else used looks like an unknown one. */
	Optional<Expense> bySourceRef(UUID identityId, String sourceRef) {
		return db.sql("SELECT expense_id FROM finance.expense WHERE identity_id = ? AND source_ref = ?").params(identityId, sourceRef)
			.query(UUID.class).optional().flatMap(id -> find(identityId, id));
	}

	List<Expense> between(UUID identityId, Instant from, Instant to) {
		return withLines(db.sql("SELECT " + COLUMNS + " FROM finance.expense WHERE identity_id = ? AND spent_at >= ? AND spent_at < ? ORDER BY spent_at DESC, expense_id DESC")
			.params(identityId, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to)).query(this::row).list());
	}

	/** The open shopping trip: an estimated Shopping expense whose last tick is at most an hour before {@code at}. */
	Optional<UUID> openTrip(UUID identityId, Instant at) {
		return db.sql("""
				SELECT e.expense_id FROM finance.expense e JOIN finance.expense_line l USING (expense_id)
				WHERE e.identity_id = ? AND e.source = 'SHOPPING' AND e.status = 'ESTIMATED'
				GROUP BY e.expense_id HAVING max(l.bought_at) BETWEEN ? AND ?
				ORDER BY max(l.bought_at) DESC LIMIT 1
				""").params(identityId, java.sql.Timestamp.from(at.minusSeconds(3600)), java.sql.Timestamp.from(at.plusSeconds(3600)))
			.query(UUID.class).optional();
	}

	/** Estimated Shopping expenses with a tick within an hour of {@code at} (the ones a receipt replaces). */
	List<UUID> tripsAround(UUID identityId, Instant at) {
		return db.sql("""
				SELECT DISTINCT e.expense_id FROM finance.expense e JOIN finance.expense_line l USING (expense_id)
				WHERE e.identity_id = ? AND e.source = 'SHOPPING' AND e.status = 'ESTIMATED' AND l.bought_at BETWEEN ? AND ?
				""").params(identityId, java.sql.Timestamp.from(at.minusSeconds(3600)), java.sql.Timestamp.from(at.plusSeconds(3600)))
			.query(UUID.class).list();
	}

	int nextPosition(UUID expenseId) {
		return db.sql("SELECT coalesce(max(position), 0) + 1 FROM finance.expense_line WHERE expense_id = ?").param(expenseId)
			.query(Integer.class).single();
	}

	void setLineAmount(UUID expenseId, int position, BigDecimal amount) {
		db.sql("UPDATE finance.expense_line SET amount = ? WHERE expense_id = ? AND position = ?").params(amount, expenseId, position).update();
	}

	/** A trip's amount is the sum of the lines whose price is known (NULL while none is). */
	void sumLines(UUID expenseId) {
		db.sql("""
				UPDATE finance.expense e SET amount = s.total, amount_eur = round(s.total / e.rate, 2)
				FROM (SELECT sum(amount) AS total FROM finance.expense_line WHERE expense_id = :id) s WHERE e.expense_id = :id
				""").param("id", expenseId).update();
	}

	void update(UUID identityId, UUID id, Instant spentAt, Category category, String note, BigDecimal amount, String currency,
			Rates.Rate rate, String status) {
		db.sql("""
				UPDATE finance.expense SET spent_at = ?, category = ?, note = ?, amount = ?, currency = ?, amount_eur = ?, rate = ?, rate_date = ?, status = ?
				WHERE identity_id = ? AND expense_id = ?
				""").params(java.sql.Timestamp.from(spentAt), category.name(), note, amount, currency, Rates.toEur(amount, rate.rate()),
				rate.rate(), rate.date(), status, identityId, id).update();
	}

	boolean delete(UUID identityId, UUID id) {
		return db.sql("DELETE FROM finance.expense WHERE identity_id = ? AND expense_id = ?").params(identityId, id).update() > 0;
	}

	Optional<String> sourceRef(UUID identityId, UUID id) {
		return db.sql("SELECT source_ref FROM finance.expense WHERE identity_id = ? AND expense_id = ?").params(identityId, id)
			.query(String.class).optional();
	}

	Optional<Category> choice(UUID identityId, String noteKey) {
		return db.sql("SELECT category FROM finance.category_choice WHERE identity_id = ? AND note_key = ?").params(identityId, noteKey)
			.query(String.class).optional().flatMap(Category::parse);
	}

	void remember(UUID identityId, String noteKey, Category category) {
		db.sql("""
				INSERT INTO finance.category_choice (identity_id, note_key, category) VALUES (?, ?, ?)
				ON CONFLICT (identity_id, note_key) DO UPDATE SET category = excluded.category
				""").params(identityId, noteKey, category.name()).update();
	}

	Optional<BigDecimal> budget(UUID identityId) {
		return db.sql("SELECT monthly_eur FROM finance.budget WHERE identity_id = ?").param(identityId).query(BigDecimal.class).optional();
	}

	void setBudget(UUID identityId, BigDecimal monthlyEur) {
		db.sql("""
				INSERT INTO finance.budget (identity_id, monthly_eur) VALUES (?, ?)
				ON CONFLICT (identity_id) DO UPDATE SET monthly_eur = excluded.monthly_eur
				""").params(identityId, monthlyEur).update();
	}

	/** "Delete with data": everything of this person in finance. */
	void deleteAll(UUID identityId) {
		for (String table : List.of("expense", "category_choice", "budget", "income", "recurring", "nudge_sent")) {
			db.sql("DELETE FROM finance." + table + " WHERE identity_id = ?").param(identityId).update();
		}
	}

	private Expense row(ResultSet rs, int n) throws SQLException {
		return new Expense(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(), Category.valueOf(rs.getString(3)),
			rs.getString(4), rs.getBigDecimal(5), rs.getString(6), rs.getBigDecimal(7), rs.getBigDecimal(8),
			rs.getObject(9, LocalDate.class), rs.getString(10), rs.getString(11), List.of());
	}

	private List<Expense> withLines(List<Expense> expenses) {
		if (expenses.isEmpty()) {
			return expenses;
		}
		Map<UUID, List<Line>> lines = db.sql("""
				SELECT expense_id, position, name, product_key, amount, bought_at FROM finance.expense_line
				WHERE expense_id = ANY (?) ORDER BY expense_id, position
				""").param(expenses.stream().map(Expense::id).toArray(UUID[]::new))
			.query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), new Line(rs.getInt(2), rs.getString(3), rs.getString(4),
				rs.getBigDecimal(5), rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant())))
			.list().stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
		return expenses.stream().map(e -> new Expense(e.id(), e.spentAt(), e.category(), e.note(), e.amount(), e.currency(),
			e.amountEur(), e.rate(), e.rateDate(), e.status(), e.source(), lines.getOrDefault(e.id(), List.of()))).toList();
	}

}
