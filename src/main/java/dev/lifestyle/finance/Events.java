package dev.lifestyle.finance;

import java.util.UUID;

import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Events this service consumes (ADR-023). Queues, bindings and dead-lettering come from the broker definitions in
 * platform-infrastructure; a message that keeps failing goes to the DLQ after the queue's delivery limit.
 */
@Component
class Events {

	static final String PURCHASES = "finance.purchase-recorded";

	static final String DELETIONS = "finance.identity-deleted";

	private final Receipts receipts;

	private final Expenses expenses;

	private final JsonMapper json;

	Events(Receipts receipts, Expenses expenses, JsonMapper json) {
		this.receipts = receipts;
		this.expenses = expenses;
		this.json = json;
	}

	@RabbitListener(queues = PURCHASES)
	void purchase(byte[] body) {
		JsonNode event = json.readTree(body);
		receipts.recordPurchase(identity(event), json.treeToValue(event.required("data"), Receipts.Purchase.class));
	}

	/** "Delete with data" (identity-service). Deleting twice is harmless. */
	@RabbitListener(queues = DELETIONS)
	@Transactional
	void deleted(byte[] body) {
		expenses.deleteAll(identity(json.readTree(body)));
	}

	private static UUID identity(JsonNode event) {
		return UUID.fromString(event.required("identityId").asString());
	}

}
