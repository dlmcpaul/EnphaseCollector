package com.hz;

import com.hz.InfluxServers.Proxy;
import com.hz.configuration.TestEnphaseSystemInfoConfig;
import com.hz.controllers.InfluxMigrationController;
import com.hz.metrics.Metric;
import com.hz.models.events.MetricCollectionEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// B7 and B11 in the running application with the migration configured
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"testing", "influxdb"})
@Import(TestEnphaseSystemInfoConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class InfluxMigrationEndpointTest {

	private static Proxy targetProxy;

	@Autowired
	private MockMvc mvc;

	@Autowired
	private ApplicationEventPublisher publisher;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		InfluxServers.emptySource();
		InfluxServers.emptyTarget(InfluxServers.V210);
		targetProxy = new Proxy(InfluxServers.v2(InfluxServers.V210));
		registry.add("envoy.influxdbResource.host", () -> "127.0.0.1");
		registry.add("envoy.influxdbResource.port", () -> targetProxy.port);
		registry.add("envoy.influxdbResource.token", () -> InfluxServers.TOKEN);
		registry.add("envoy.influxdbMigrationSource.host", () -> "127.0.0.1");
		registry.add("envoy.influxdbMigrationSource.port", () -> InfluxServers.v18().getFirstMappedPort());
		registry.add("envoy.influxdbMigrationSource.user", () -> InfluxServers.USER);
		registry.add("envoy.influxdbMigrationSource.password", () -> InfluxServers.PASSWORD);
	}

	@Test
	void migrationInTheApplication(CapturedOutput output) throws Exception {
		// 2.x blackholed from the start: its output waits, the old server still gets the reading at once
		targetProxy.mode(Proxy.Mode.BLACKHOLE);
		Thread collection = Thread.ofVirtual().start(() -> publisher.publishEvent(new MetricCollectionEvent(this, LocalDateTime.now(),
				List.of(new Metric(Metric.METRIC_PRODUCTION_CURRENT, BigDecimal.TEN)))));
		await(() -> InfluxServers.points(InfluxServers.v18()).containsKey(Metric.METRIC_PRODUCTION_CURRENT), Duration.ofSeconds(5));
		targetProxy.mode(Proxy.Mode.PASS);
		collection.join();

		for (String operation : List.of("check", "start", "repair")) {
			mvc.perform(post("/influx-migration/" + operation)).andExpect(status().isForbidden());
		}
		mvc.perform(get("/influx-migration/status")).andExpect(status().isOk())
				.andExpect(jsonPath("$.run.state").value("IDLE"));

		mvc.perform(post("/influx-migration/start").header(InfluxMigrationController.HEADER, "1")).andExpect(status().isAccepted());
		await(() -> body().contains("\"state\":\"DONE\""), Duration.ofSeconds(20));
		await(() -> body().contains("\"status\":\"READY\""), Duration.ofSeconds(10));

		assertThat(body()).contains("\"startedAt\":\"").doesNotContain(InfluxServers.PASSWORD, InfluxServers.TOKEN, InfluxServers.USER);
		assertThat(output).doesNotContain(InfluxServers.PASSWORD, InfluxServers.TOKEN);
	}

	private String body() {
		try {
			return mvc.perform(get("/influx-migration/status")).andReturn().getResponse().getContentAsString();
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static void await(BooleanSupplier condition, Duration limit) throws InterruptedException {
		long deadline = System.nanoTime() + limit.toNanos();
		while (!condition.getAsBoolean()) {
			assertThat(System.nanoTime()).as("timed out").isLessThan(deadline);
			Thread.sleep(50);
		}
	}
}
