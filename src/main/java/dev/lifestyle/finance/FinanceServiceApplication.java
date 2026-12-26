package dev.lifestyle.finance;

import java.time.Clock;
import java.time.ZoneId;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class FinanceServiceApplication {

	public static void main(String[] args) {
		SpringApplication.run(FinanceServiceApplication.class, args);
	}

	// Months and due days follow the person's calendar, not UTC.
	@Bean
	Clock clock(@Value("${finance.zone}") String zone) {
		return Clock.system(ZoneId.of(zone));
	}

}
