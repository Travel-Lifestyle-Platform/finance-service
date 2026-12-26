package dev.lifestyle.finance;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * ECB reference rates, one table a day, kept in {@code finance.rate}. Expenses use the stored table, so entering an
 * expense never waits for the ECB and works when it is down; on weekends the last working day's rate applies.
 */
@Component
class Rates {

	/** Units of currency per 1 EUR, and the ECB date it is from. */
	record Rate(BigDecimal rate, LocalDate date) {
	}

	private static final Logger log = LoggerFactory.getLogger(Rates.class);

	// The lev's conversion rate is fixed by law since the euro came (2026-01-01); old habits ("5 лв") still work.
	private static final BigDecimal BGN = new BigDecimal("1.95583");

	private final JdbcClient db;

	private final RestClient http;

	Rates(JdbcClient db, @Value("${finance.rates-url}") String url) {
		this.db = db;
		this.http = RestClient.create(url);
	}

	@EventListener(ApplicationReadyEvent.class)
	void fillWhenEmpty() {
		if (db.sql("SELECT count(*) FROM finance.rate").query(Long.class).single() == 0) {
			refresh();
		}
	}

	@Scheduled(cron = "${finance.rates-cron}", zone = "Europe/Berlin")
	void refresh() {
		try {
			save(parse(http.get().retrieve().body(byte[].class)));
		}
		catch (Exception e) {
			// The last table stays in use; the next scheduled run tries again.
			log.warn("ECB rates not updated: {}", e.toString());
		}
	}

	/** EUR is 1; an unknown currency is a bad request. */
	Rate rate(String currency) {
		if (currency.equals("EUR")) {
			return new Rate(BigDecimal.ONE, latestDate().orElse(LocalDate.now()));
		}
		Optional<Rate> stored = db.sql("SELECT rate, rate_date FROM finance.rate WHERE currency = ?").param(currency)
			.query((rs, n) -> new Rate(rs.getBigDecimal(1), rs.getObject(2, LocalDate.class))).optional();
		if (stored.isPresent()) {
			return stored.get();
		}
		if (currency.equals("BGN")) {
			return new Rate(BGN, latestDate().orElse(LocalDate.now()));
		}
		throw new IllegalArgumentException("Currency " + currency + " has no exchange rate.");
	}

	Set<String> currencies() {
		Set<String> all = new TreeSet<>(db.sql("SELECT currency FROM finance.rate").query(String.class).list());
		all.add("EUR");
		all.add("BGN");
		return all;
	}

	static BigDecimal toEur(BigDecimal amount, BigDecimal rate) {
		return amount == null ? null : amount.divide(rate, 2, RoundingMode.HALF_EVEN);
	}

	private Optional<LocalDate> latestDate() {
		return db.sql("SELECT max(rate_date) FROM finance.rate").query(LocalDate.class).optional();
	}

	/** {@code <Cube time="2026-12-24"><Cube currency="USD" rate="1.0695"/>…} — DTDs and external entities refused. */
	static Map<String, Rate> parse(byte[] xml) throws Exception {
		DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		factory.setNamespaceAware(false);
		NodeList cubes = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml)).getElementsByTagName("Cube");
		Map<String, Rate> rates = new LinkedHashMap<>();
		LocalDate date = null;
		for (int i = 0; i < cubes.getLength(); i++) {
			Element cube = (Element) cubes.item(i);
			if (cube.hasAttribute("time")) {
				date = LocalDate.parse(cube.getAttribute("time"));
			}
			else if (cube.hasAttribute("currency") && date != null) {
				rates.put(cube.getAttribute("currency"), new Rate(new BigDecimal(cube.getAttribute("rate")), date));
			}
		}
		if (rates.isEmpty()) {
			throw new IllegalStateException("no rates in the ECB answer");
		}
		return rates;
	}

	void save(Map<String, Rate> rates) {
		rates.forEach((currency, rate) -> db.sql("""
				INSERT INTO finance.rate (currency, rate, rate_date) VALUES (?, ?, ?)
				ON CONFLICT (currency) DO UPDATE SET rate = excluded.rate, rate_date = excluded.rate_date
				""").params(currency, rate.rate(), rate.date()).update());
		log.info("ECB rates of {} stored ({} currencies)", rates.values().iterator().next().date(), rates.size());
	}

}
