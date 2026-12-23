package com.hz;

import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxDBConfig;
import com.hz.configuration.InfluxDBSetup;
import com.hz.metrics.Metric;
import com.hz.models.events.MetricCollectionEvent;
import com.hz.services.InfluxService;
import com.sun.net.httpserver.HttpServer;
import org.influxdb.InfluxDB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// Server answers that a real container cannot be made to give on demand
@ExtendWith(OutputCaptureExtension.class)
class InfluxDBSetupStubTest {

	private static final String TOKEN = "made-up-stub-token-abcdefghijklmnopqrstuvwxyz";

	private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
	private final MutableClock clock = new MutableClock();
	private HttpServer server;

	private String version = "v2.7.0";
	private String organisations = "{\"orgs\":[{\"id\":\"1\",\"name\":\"hzindustries\"}]}";
	private int queryStatus = 200;
	private int writeStatus = 204;
	private String writeBody = "";
	private String failingPath;
	private int failingStatus;

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			String path = exchange.getRequestURI().getPath();
			requests.add(path);
			exchange.getRequestBody().readAllBytes();
			int status = 200;
			String body = "{}";
			if (path.equals(failingPath)) {
				status = failingStatus;
				failingPath = null;
			} else if (path.equals("/ping")) {
				status = 204;
				exchange.getResponseHeaders().add("X-Influxdb-Version", version);
			} else if (path.equals("/api/v2/orgs")) {
				body = organisations;
			} else if (path.equals("/api/v2/dbrps")) {
				body = "{\"content\":[{\"default\":true}]}";
			} else if (path.equals("/api/v2/buckets")) {
				body = "{\"buckets\":[{\"id\":\"2\",\"name\":\"collectorStats\"}]}";
			} else if (path.equals("/query")) {
				status = queryStatus;
			} else if (path.equals("/write")) {
				status = writeStatus;
				body = writeBody;
			}
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
			if (status != 204) {
				exchange.getResponseBody().write(bytes);
			}
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
	}

	@Test
	void rejectedSetupIsRetriedEveryFiveMinutesAndWarnsOnce(CapturedOutput output) {
		organisations = "{\"orgs\":[]}";
		InfluxDBSetup setup = setup();

		assertThat(setup.ensureReady()).isTrue();
		clock.advance(Duration.ofMinutes(5).minusSeconds(1));
		assertThat(setup.ensureReady()).isTrue();
		assertThat(count("/api/v2/orgs")).isEqualTo(1);
		clock.advance(Duration.ofSeconds(1));
		assertThat(setup.ensureReady()).isTrue();
		clock.advance(Duration.ofMinutes(5));
		assertThat(setup.ensureReady()).isTrue();

		assertThat(count("/api/v2/orgs")).isEqualTo(3);
		assertThat(output.getAll().lines().filter(l -> l.contains(" WARN "))).hasSize(1);
	}

	@ParameterizedTest
	@CsvSource({"/ping,503", "/ping,429", "/api/v2/orgs,503", "/api/v2/orgs,429"})
	void temporaryFailureIsRetriedAtTheNextCollection(String path, int status) {
		failingPath = path;
		failingStatus = status;
		InfluxDBSetup setup = setup();

		assertThat(setup.ensureReady()).isFalse();
		assertThat(setup.ensureReady()).isTrue();

		assertThat(count("/api/v2/dbrps")).isEqualTo(1);
	}

	@Test
	void missingWriteTargetDoesNotRunSetupAtEveryCollection() {
		writeStatus = 404;
		InfluxDBSetup setup = setup();
		try (InfluxDB database = database(setup)) {
			InfluxService service = new InfluxService(database, setup);
			for (int i = 0; i < 5; i++) {
				collect(service, database);
			}
			assertThat(count("/ping")).isEqualTo(2);

			clock.advance(Duration.ofMinutes(5));
			collect(service, database);
			collect(service, database);
			assertThat(count("/ping")).isEqualTo(3);
		}
	}

	@ParameterizedTest
	@CsvSource({"401", "403"})
	void refusedDatabaseOnVersion1GivesVersion1Advice(String status, CapturedOutput output) {
		version = "1.8.10";
		queryStatus = Integer.parseInt(status);

		assertThat(setup().ensureReady()).isTrue();

		assertThat(output.getAll().lines().filter(l -> l.contains(" WARN ")))
				.singleElement().asString()
				.contains("1.x", "solardb", status)
				.doesNotContain("organisation", "bucket", "DBRP");
	}

	@Test
	void rejectedWriteMessageIsRedactedAndCleaned(CapturedOutput output) {
		writeStatus = 400;
		writeBody = "x".repeat(990) + TOKEN + "\r\n\u001b[31m" + "y".repeat(2000);
		InfluxDBSetup setup = setup();
		try (InfluxDB database = database(setup)) {
			collect(new InfluxService(database, setup), database);
		}

		String line = output.getAll().lines().filter(l -> l.contains("InfluxDB rejected write")).findFirst().orElseThrow();
		String message = line.substring(line.indexOf("status 400: ") + "status 400: ".length());
		assertThat(message).hasSize(1000).endsWith("***   [31m").doesNotContain("\u001b");
		assertThat(output).doesNotContain(TOKEN.substring(0, 7));
	}

	private EnphaseCollectorProperties properties() {
		EnphaseCollectorProperties.InfluxResource resource = new EnphaseCollectorProperties.InfluxResource();
		resource.setHost(server.getAddress().getHostString());
		resource.setPort(server.getAddress().getPort());
		resource.setToken(TOKEN);
		EnphaseCollectorProperties properties = new EnphaseCollectorProperties();
		properties.setInfluxdbResource(resource);
		return properties;
	}

	private InfluxDBSetup setup() {
		return new InfluxDBSetup(properties(), clock);
	}

	private InfluxDB database(InfluxDBSetup setup) {
		return new InfluxDBConfig(properties()).destinationInfluxDB(setup);
	}

	private void collect(InfluxService service, InfluxDB database) {
		service.metricListener(new MetricCollectionEvent(this, LocalDateTime.now(), List.of(new Metric(Metric.METRIC_PRODUCTION_CURRENT, BigDecimal.ONE))));
		database.flush();
	}

	private long count(String path) {
		synchronized (requests) {
			return requests.stream().filter(path::equals).count();
		}
	}
}
