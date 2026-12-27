package dev.lifestyle.finance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/** Real RS256 tokens, Postgres and RabbitMQ; identity-service and the ECB are stand-ins that answer like the real ones. */
@SpringBootTest(properties = { "identity.cache=PT0S", "finance.outbox-delay=PT0.2S" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class FinanceApiTest {

	static final String ISSUER = "http://auth.test/application/o/platform-web/";

	static final String AUDIENCE = "platform-web";

	static final KeyPair KEYS = keys();

	static final Set<String> BLOCKED = ConcurrentHashMap.newKeySet();

	static final String ECB = """
			<?xml version="1.0" encoding="UTF-8"?>
			<gesmes:Envelope xmlns:gesmes="http://www.gesmes.org/xml/2002-08-01" xmlns="http://www.ecb.int/vocabulary/2002-08-01/eurofxref">
			<Cube><Cube time='2026-12-24'><Cube currency='USD' rate='1.0695'/><Cube currency='JPY' rate='160'/></Cube></Cube>
			</gesmes:Envelope>""";

	@DynamicPropertySource
	static void fakes(DynamicPropertyRegistry registry) throws Exception {
		byte[] jwks = new JWKSet(new RSAKey.Builder((RSAPublicKey) KEYS.getPublic()).keyID("test").build()).toString().getBytes();
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/jwks", ex -> {
			ex.sendResponseHeaders(200, jwks.length);
			ex.getResponseBody().write(jwks);
			ex.close();
		});
		server.createContext("/ecb", ex -> {
			byte[] body = ECB.getBytes(StandardCharsets.UTF_8);
			ex.sendResponseHeaders(200, body.length);
			ex.getResponseBody().write(body);
			ex.close();
		});
		server.createContext("/me", ex -> {
			try {
				String subject = SignedJWT.parse(ex.getRequestHeaders().getFirst("Authorization").substring(7)).getJWTClaimsSet().getSubject();
				if (BLOCKED.contains(subject)) {
					ex.sendResponseHeaders(403, -1);
				}
				else {
					byte[] body = ("{\"identityId\":\"" + id(subject) + "\",\"status\":\"ACTIVE\"}").getBytes();
					ex.getResponseHeaders().add("Content-Type", "application/json");
					ex.sendResponseHeaders(200, body.length);
					ex.getResponseBody().write(body);
				}
			}
			catch (Exception e) {
				ex.sendResponseHeaders(500, -1);
			}
			ex.close();
		});
		server.start();
		String base = "http://127.0.0.1:" + server.getAddress().getPort();
		registry.add("identity.url", () -> base);
		registry.add("finance.rates-url", () -> base + "/ecb");
		registry.add("finance.income-keys", () -> "k1:" + Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes()));
		registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/jwks");
		registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
		registry.add("spring.security.oauth2.resourceserver.jwt.audiences", () -> AUDIENCE);
	}

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcClient db;

	@Autowired
	RabbitTemplate rabbit;

	@Autowired
	Clock clock;

	@Test
	void noTokenNoAccessExceptHealth() throws Exception {
		mvc.perform(get("/expenses")).andExpect(status().isUnauthorized());
		mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
	}

	@Test
	void blockedPeopleAreRefused() throws Exception {
		Person p = new Person();
		BLOCKED.add(p.subject);
		p.call(get("/expenses")).andExpect(status().isForbidden());
	}

	@Test
	void oneLineExpenseWithGuessedAndRememberedCategory() throws Exception {
		Person p = new Person();
		String crackers = p.add("{\"text\":\"крекери 1.40 EUR\"}");
		p.call(get("/expenses")).andExpect(jsonPath("$[0].note").value("крекери")).andExpect(jsonPath("$[0].amount").value(1.40))
			.andExpect(jsonPath("$[0].category").value("GROCERIES")).andExpect(jsonPath("$[0].status").value("CONFIRMED"));
		// Changing the category teaches it for the same text next time.
		p.json(patch("/expenses/" + crackers), "{\"category\":\"GOING_OUT\"}").andExpect(status().isOk());
		p.call(get("/categories/guess").param("text", "Крекери 3")).andExpect(jsonPath("$.category").value("GOING_OUT"));
		p.json(post("/expenses"), "{\"text\":\"12\"}").andExpect(status().isBadRequest());
		p.json(post("/expenses"), "{\"text\":\"hotel 300 CHF\"}").andExpect(status().isBadRequest());
	}

	@Test
	void otherPeoplesExpensesLookMissing() throws Exception {
		Person alice = new Person();
		Person bob = new Person();
		String id = alice.add("{\"text\":\"lunch 9\"}");
		bob.json(patch("/expenses/" + id), "{\"note\":\"mine\"}").andExpect(status().isNotFound());
		bob.call(delete("/expenses/" + id)).andExpect(status().isNotFound());
		bob.call(get("/expenses")).andExpect(jsonPath("$.length()").value(0));
		alice.call(get("/expenses")).andExpect(jsonPath("$[0].note").value("lunch"));
	}

	@Test
	void foreignCurrencyKeepsBothAmounts() throws Exception {
		Person p = new Person();
		String id = p.add("{\"text\":\"ramen ¥400\"}");
		p.call(get("/expenses")).andExpect(jsonPath("$[0].amount").value(400)).andExpect(jsonPath("$[0].currency").value("JPY"))
			.andExpect(jsonPath("$[0].amountEur").value(2.50)).andExpect(jsonPath("$[0].rateDate").value("2026-12-24"));
		// Same currency, another amount: the rate of the day it was entered stays.
		db.sql("UPDATE finance.rate SET rate = 200 WHERE currency = 'JPY'").update();
		p.json(patch("/expenses/" + id), "{\"amount\":800}").andExpect(jsonPath("$.amountEur").value(5.00));
		db.sql("UPDATE finance.rate SET rate = 160 WHERE currency = 'JPY'").update();
		p.call(get("/rates")).andExpect(jsonPath("$.rates.USD").value(1.0695));
	}

	@Test
	void budgetAndCurve() throws Exception {
		Person p = new Person();
		p.add("{\"text\":\"taxi 20\"}");
		p.add("{\"text\":\"coffee\"}");
		p.json(put("/budget"), "{\"monthlyEur\":600}").andExpect(status().isNoContent());
		p.call(get("/month")).andExpect(jsonPath("$.budget").value(600)).andExpect(jsonPath("$.spent").value(20))
			.andExpect(jsonPath("$.byCategory.TRANSPORT").value(20)).andExpect(jsonPath("$.missing").value(1))
			.andExpect(jsonPath("$.curve.length()").value(LocalDate.now(clock).getDayOfMonth()));
		p.call(get("/month").param("month", "nonsense")).andExpect(status().isBadRequest());
	}

	@Test
	void incomeIsStoredEncryptedAndShownOnlyToItsOwner() throws Exception {
		Person p = new Person();
		p.json(put("/income"), "{\"month\":\"base\",\"amount\":2500}").andExpect(status().isNoContent());
		String month = YearMonth.now(clock).toString();
		p.json(put("/income"), "{\"month\":\"" + month + "\",\"amount\":3000}").andExpect(status().isNoContent());
		p.call(get("/income")).andExpect(jsonPath("$.base").value(2500)).andExpect(jsonPath("$.months['" + month + "']").value(3000));
		new Person().call(get("/income")).andExpect(jsonPath("$.base").doesNotExist());
		List<byte[]> stored = db.sql("SELECT ciphertext FROM finance.income WHERE identity_id = ?").param(p.identityId).query(byte[].class).list();
		assertThat(stored).hasSize(2).allSatisfy(c -> assertThat(new String(c, StandardCharsets.ISO_8859_1)).doesNotContain("2500", "3000"));
		// Forecast: this month's income minus recurring costs minus spending (no history yet = this month so far).
		p.json(post("/recurring"), "{\"name\":\"rent\",\"amount\":800,\"dayOfMonth\":28}").andExpect(status().isOk());
		p.add("{\"text\":\"groceries 100\"}");
		p.call(get("/month")).andExpect(jsonPath("$.forecast.income").value(3000)).andExpect(jsonPath("$.forecast.recurring").value(800))
			.andExpect(jsonPath("$.forecast.left").value(2100)).andExpect(jsonPath("$.forecast.rough").value(true));
	}

	@Test
	void recurringCostAsksPaidAndCanSkipAMonth() throws Exception {
		Person p = new Person();
		String leasing = JsonPath.read(p.json(post("/recurring"), "{\"name\":\"leasing\",\"amount\":350,\"dayOfMonth\":1}")
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
		p.call(get("/recurring")).andExpect(jsonPath("$[0].category").value("FIXED"));
		String expense = JsonPath.read(p.call(get("/month")).andExpect(jsonPath("$.paid.length()").value(1))
			.andReturn().getResponse().getContentAsString(), "$.paid[0].id");
		// Seen twice, created once.
		p.call(get("/expenses")).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].status").value("UNCONFIRMED"));
		p.json(post("/expenses/" + expense + "/confirm"), "{}").andExpect(jsonPath("$.status").value("CONFIRMED"));
		p.call(get("/month")).andExpect(jsonPath("$.paid.length()").value(0));
		// "Not this month": deleting it skips the month instead of bringing it back.
		p.call(delete("/expenses/" + expense)).andExpect(status().isNoContent());
		p.call(get("/expenses")).andExpect(jsonPath("$.length()").value(0));
		p.call(get("/recurring")).andExpect(jsonPath("$[0].months['" + YearMonth.now(clock) + "'].skipped").value(true));
		new Person().call(delete("/recurring/" + leasing)).andExpect(status().isNotFound());
	}

	@Test
	void ticksBecomeOneEstimatedTripAndUnknownPricesRingTheBell() throws Exception {
		Person p = new Person();
		Instant now = Instant.now().minusSeconds(600);
		UUID milk = UUID.randomUUID();
		p.tick(milk, "Мляко", "мляко", now, "2.19");
		p.tick(milk, "Мляко", "мляко", now, "2.19"); // delivered twice
		p.tick(UUID.randomUUID(), "Яйца", "яйца", now.plusSeconds(300), null);
		p.tick(UUID.randomUUID(), "Хляб", "хляб", now.minusSeconds(7200), "1.20"); // two hours earlier: another trip
		await(() -> p.call(get("/expenses")).andReturn().getResponse().getContentAsString().contains("Яйца"));
		p.call(get("/expenses")).andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[0].status").value("ESTIMATED"))
			.andExpect(jsonPath("$[0].lines.length()").value(2)).andExpect(jsonPath("$[0].amount").value(2.19))
			.andExpect(jsonPath("$[0].lines[1].amount").doesNotExist());
		p.call(get("/month")).andExpect(jsonPath("$.missing").value(1)).andExpect(jsonPath("$.estimated").value(3.39));
		// Filling in the missing price.
		String trip = JsonPath.read(p.call(get("/expenses")).andReturn().getResponse().getContentAsString(), "$[0].id");
		p.json(patch("/expenses/" + trip), "{\"lines\":[{\"position\":2,\"amount\":3.20}]}").andExpect(jsonPath("$.amount").value(5.39));
		p.call(get("/month")).andExpect(jsonPath("$.missing").value(0));
	}

	@Test
	void receiptReplacesTheTripAndTellsShoppingThePrices() throws Exception {
		Person p = new Person();
		Instant at = Instant.now().minusSeconds(1200);
		p.tick(UUID.randomUUID(), "Мляко", "мляко", at, "2.00");
		await(() -> p.call(get("/expenses")).andReturn().getResponse().getContentAsString().contains("Мляко"));
		p.call(get("/receipts/matches").param("at", at.plusSeconds(600).toString())).andExpect(jsonPath("$[0].productKey").value("мляко"));
		while (rabbit.receive(TestcontainersConfiguration.SEEN) != null) {
			// drain events of other tests
		}
		UUID receipt = UUID.randomUUID();
		String body = "{\"receiptId\":\"" + receipt + "\",\"store\":\"Лидл\",\"purchasedAt\":\"" + at.plusSeconds(600)
				+ "\",\"lines\":[{\"name\":\"ПРЯСНО МЛЯКО 3%\",\"amount\":2.39,\"productKey\":\"мляко\"},"
				+ "{\"name\":\"ШОКО СЕЛЕКЦИЯ\",\"amount\":7.99},{\"name\":\"ОТСТЪПКА\",\"amount\":-1.00}]}";
		// The request arrives inside a trace (ADR-026): the event continues it.
		String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
		p.json(post("/receipts").header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01"), body)
			.andExpect(jsonPath("$.amount").value(9.38)).andExpect(jsonPath("$.status").value("CONFIRMED"));
		p.json(post("/receipts"), body).andExpect(status().isOk()); // sent again
		p.call(get("/expenses")).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].note").value("Лидл"));
		Message event = await(() -> rabbit.receive(TestcontainersConfiguration.SEEN));
		String json = new String(event.getBody(), StandardCharsets.UTF_8);
		assertThat((String) JsonPath.read(json, "$.type")).isEqualTo("receipt.confirmed");
		assertThat((String) JsonPath.read(json, "$.identityId")).isEqualTo(p.identityId.toString());
		assertThat((List<?>) JsonPath.read(json, "$.data.lines")).hasSize(1);
		assertThat(event.getMessageProperties().getReceivedRoutingKey()).isEqualTo("receipt.confirmed.v1");
		assertThat((String) event.getMessageProperties().getHeader("traceparent")).startsWith("00-" + traceId + "-");
		assertThat(rabbit.receive(TestcontainersConfiguration.SEEN, 1000)).isNull(); // one event, not two
	}

	@Autowired
	Nudges nudges;

	@Test
	void travelSeesOnlyWhatIsLeftAndNudgesAskOnce() throws Exception {
		Person p = new Person();
		p.call(get("/available")).andExpect(jsonPath("$.leftPerMonth").doesNotExist());
		p.json(put("/income"), "{\"month\":\"base\",\"amount\":2000}").andExpect(status().isNoContent());
		p.json(post("/recurring"), "{\"name\":\"rent " + p.subject + "\",\"amount\":500,\"dayOfMonth\":1}").andExpect(status().isOk());
		p.call(get("/available")).andExpect(jsonPath("$.leftPerMonth").value(1500)).andExpect(jsonPath("$.income").doesNotExist());
		p.add("{\"text\":\"lunch\"}"); // no amount
		while (rabbit.receive(TestcontainersConfiguration.SEEN) != null) {
			// drain events of other tests
		}
		nudges.paid();
		nudges.paid();
		nudges.missing();
		nudges.missing();
		List<String> mine = new java.util.ArrayList<>();
		for (Message m; (m = rabbit.receive(TestcontainersConfiguration.SEEN, 2000)) != null;) {
			String json = new String(m.getBody(), StandardCharsets.UTF_8);
			if (json.contains(p.identityId.toString()) && json.contains("nudge.ready")) {
				mine.add(JsonPath.read(json, "$.data.text"));
			}
		}
		assertThat(mine).containsExactlyInAnyOrder("Is rent " + p.subject + " paid? (500.00 EUR)", "1 expense has no amount yet");
	}

	@Test
	void identityDeletedRemovesEverything() throws Exception {
		Person p = new Person();
		p.add("{\"text\":\"taxi 5\"}");
		p.json(put("/income"), "{\"month\":\"base\",\"amount\":1}").andExpect(status().isNoContent());
		rabbit.send("identity", "identity.deleted.v1", json("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"identity.deleted\",\"version\":1,"
				+ "\"identityId\":\"" + p.identityId + "\",\"data\":{}}"));
		await(() -> db.sql("SELECT count(*) FROM finance.expense WHERE identity_id = ?").param(p.identityId).query(Long.class).single() == 0
				&& db.sql("SELECT count(*) FROM finance.income WHERE identity_id = ?").param(p.identityId).query(Long.class).single() == 0);
	}

	@Test
	void poisonMessageEndsInTheDeadLetterQueue() throws Exception {
		rabbit.send("shopping", "purchase.recorded.v1", json("not json"));
		Message dead = await(() -> rabbit.receive(Events.PURCHASES + ".dlq"));
		assertThat(new String(dead.getBody(), StandardCharsets.UTF_8)).isEqualTo("not json");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private class Person {

		final String subject = UUID.randomUUID().toString();

		final UUID identityId = id(subject);

		ResultActions call(MockHttpServletRequestBuilder request) throws Exception {
			return mvc.perform(request.header("Authorization", "Bearer " + token(subject)));
		}

		ResultActions json(MockHttpServletRequestBuilder request, String body) throws Exception {
			return call(request.contentType(MediaType.APPLICATION_JSON).content(body));
		}

		String add(String body) throws Exception {
			return JsonPath.read(json(post("/expenses"), body).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
		}

		void tick(UUID purchaseId, String name, String key, Instant at, String price) {
			String estimate = price == null ? "null" : "{\"amount\":" + price + ",\"currency\":\"EUR\"}";
			rabbit.send("shopping", "purchase.recorded.v1", FinanceApiTest.json("{\"eventId\":\"" + UUID.randomUUID()
					+ "\",\"type\":\"purchase.recorded\",\"version\":1,\"identityId\":\"" + identityId + "\",\"data\":{\"purchaseId\":\""
					+ purchaseId + "\",\"productName\":\"" + name + "\",\"productKey\":\"" + key + "\",\"boughtAt\":\"" + at
					+ "\",\"estimate\":" + estimate + "}}"));
		}

	}

	static Message json(String body) {
		return MessageBuilder.withBody(body.getBytes(StandardCharsets.UTF_8)).setContentType(MessageProperties.CONTENT_TYPE_JSON).build();
	}

	interface Check<T> {

		T get() throws Exception;

	}

	/** Waits up to 10 s for a non-null, non-false answer. */
	static <T> T await(Check<T> check) throws Exception {
		Instant until = Instant.now().plus(Duration.ofSeconds(10));
		while (Instant.now().isBefore(until)) {
			T value = check.get();
			if (value != null && !Boolean.FALSE.equals(value)) {
				return value;
			}
			Thread.sleep(100);
		}
		throw new AssertionError("timed out");
	}

	static UUID id(String subject) {
		return UUID.nameUUIDFromBytes(subject.getBytes());
	}

	static String token(String subject) throws Exception {
		JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).subject(subject).claim("scope", "openid profile")
			.issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(300))).build();
		SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(), claims);
		jwt.sign(new RSASSASigner((RSAPrivateKey) KEYS.getPrivate()));
		return jwt.serialize();
	}

	static KeyPair keys() {
		try {
			KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
			generator.initialize(2048);
			return generator.generateKeyPair();
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

}
