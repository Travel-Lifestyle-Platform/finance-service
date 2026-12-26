package dev.lifestyle.finance;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.IsoFields;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finance's own nudges (ADR-022), sent as {@code nudge.ready} through the outbox; Notifications decides when and how
 * they reach the person. They suggest, never act.
 */
@Component
class Nudges {

	record Due(UUID identityId, UUID expenseId, String note, BigDecimal amount, String currency) {
	}

	private final JdbcClient db;

	private final Plan plan;

	private final Outbox outbox;

	private final Clock clock;

	private final TransactionTemplate tx;

	Nudges(JdbcClient db, Plan plan, Outbox outbox, Clock clock, TransactionTemplate tx) {
		this.db = db;
		this.plan = plan;
		this.outbox = outbox;
		this.clock = clock;
		this.tx = tx;
	}

	/** Every morning: costs due today become expenses (if nobody opened Finance yet) and ask "Paid?". */
	@Scheduled(cron = "${finance.nudge-paid-cron:0 0 9 * * *}", zone = "Europe/Sofia")
	void paid() {
		for (UUID identityId : db.sql("SELECT DISTINCT identity_id FROM finance.recurring").query(UUID.class).list()) {
			plan.materialize(identityId);
		}
		for (Due due : db.sql("""
				SELECT identity_id, expense_id, note, amount, currency FROM finance.expense
				WHERE source = 'RECURRING' AND status = 'UNCONFIRMED' AND spent_at < ?
				""").param(java.sql.Timestamp.from(clock.instant().plusSeconds(1)))
			.query((rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
				rs.getBigDecimal(4), rs.getString(5))).list()) {
			send(due.identityId(), "paid", due.expenseId().toString(), "Is " + due.note() + " paid? (" + money(due) + ")",
				Instant.now(clock).plusSeconds(3 * 86_400));
		}
	}

	/** Mondays: "N expenses have no amount yet", once a week and only when there are some. */
	@Scheduled(cron = "${finance.nudge-missing-cron:0 0 9 * * MON}", zone = "Europe/Sofia")
	void missing() {
		LocalDate today = LocalDate.now(clock);
		String week = today.get(IsoFields.WEEK_BASED_YEAR) + "-W" + today.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
		List<Map.Entry<UUID, Long>> counts = db.sql("""
				SELECT e.identity_id, count(*) FROM finance.expense e
				WHERE (e.amount IS NULL AND NOT EXISTS (SELECT 1 FROM finance.expense_line l WHERE l.expense_id = e.expense_id))
				   OR EXISTS (SELECT 1 FROM finance.expense_line l WHERE l.expense_id = e.expense_id AND l.amount IS NULL)
				GROUP BY e.identity_id
				""").query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getLong(2))).list();
		for (var c : counts) {
			send(c.getKey(), "missing", week, c.getValue() == 1 ? "1 expense has no amount yet" : c.getValue() + " expenses have no amount yet",
				Instant.now(clock).plusSeconds(7 * 86_400));
		}
	}

	/** Once per kind and period; the marker and the event are written in one transaction. */
	void send(UUID identityId, String kind, String period, String text, Instant expiresAt) {
		tx.executeWithoutResult(status -> {
			int fresh = db.sql("INSERT INTO finance.nudge_sent (identity_id, kind, period) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
				.params(identityId, kind, period).update();
			if (fresh == 1) {
				outbox.add("nudge.ready", 1, identityId, Map.of("recipient", identityId, "text", text, "topic", "FINANCE",
					"expiresAt", expiresAt, "url", "/finance"));
			}
		});
	}

	private static String money(Due due) {
		return due.amount() == null ? "amount?" : due.amount().toPlainString() + " " + due.currency();
	}

}
