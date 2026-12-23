package com.hz;

import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxDBConfig;
import com.hz.configuration.InfluxDBSetup;
import com.hz.metrics.Metric;
import com.hz.models.events.MetricCollectionEvent;
import com.hz.services.InfluxService;
import org.influxdb.InfluxDB;
import org.influxdb.InfluxDBFactory;
import org.influxdb.dto.Query;
import org.influxdb.dto.QueryResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.InfluxDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// Acceptance test A7: a 1.8 server with a token configured still gets its database
@Testcontainers
class InfluxDBTokenOnV1Test {

	@Container
	private static final InfluxDBContainer<?> influx = new InfluxDBContainer<>(DockerImageName.parse("influxdb:1.8"))
			.withAuthEnabled(false);

	@BeforeEach
	void emptyServer() {
		try (InfluxDB admin = InfluxDBFactory.connect("http://" + influx.getHost() + ":" + influx.getFirstMappedPort())) {
			admin.query(new Query("DROP DATABASE solardb"));
		}
	}

	@Test
	void a7TokenOnVersion1CreatesTheDatabase() {
		EnphaseCollectorProperties.InfluxResource resource = new EnphaseCollectorProperties.InfluxResource();
		resource.setHost(influx.getHost());
		resource.setPort(influx.getFirstMappedPort());
		resource.setToken("made-up-token");
		EnphaseCollectorProperties properties = new EnphaseCollectorProperties();
		properties.setInfluxdbResource(resource);

		resource.setRetentionDays(30);
		InfluxDBSetup setup = new InfluxDBSetup(properties);

		try (InfluxDB database = new InfluxDBConfig(properties).destinationInfluxDB(setup)) {
			InfluxService service = new InfluxService(database, setup);
			service.metricListener(new MetricCollectionEvent(this, LocalDateTime.now(), List.of(new Metric(Metric.METRIC_PRODUCTION_CURRENT, BigDecimal.valueOf(12.5)))));
			database.flush();

			assertThat(rows(database, "SHOW DATABASES")).extracting(row -> row.getFirst()).contains("solardb");
			assertThat(rows(database, "SHOW RETENTION POLICIES ON solardb"))
					.filteredOn(row -> "autogen".equals(row.getFirst()))
					.singleElement().extracting(row -> row.get(1)).isEqualTo("720h0m0s");
			assertThat(rows(database, "SELECT value FROM \"" + Metric.METRIC_PRODUCTION_CURRENT + "\""))
					.singleElement().extracting(row -> row.get(1)).isEqualTo(12.5);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void newDatabaseKeepsEverythingAndAnExistingOneItsLimit(boolean withToken) {
		EnphaseCollectorProperties.InfluxResource resource = new EnphaseCollectorProperties.InfluxResource();
		resource.setHost(influx.getHost());
		resource.setPort(influx.getFirstMappedPort());
		if (withToken) {
			resource.setToken("made-up-token");
		}
		EnphaseCollectorProperties properties = new EnphaseCollectorProperties();
		properties.setInfluxdbResource(resource);

		assertThat(retentionAfterStart(properties, "DROP DATABASE solardb")).isEqualTo("0s");
		assertThat(retentionAfterStart(properties, "ALTER RETENTION POLICY autogen ON solardb DURATION 365d")).isEqualTo("8760h0m0s");
	}

	private static Object retentionAfterStart(EnphaseCollectorProperties properties, String before) {
		try (InfluxDB admin = InfluxDBFactory.connect(properties.getInfluxdbResource().getUrl())) {
			admin.query(new Query(before));
		}
		InfluxDBSetup setup = new InfluxDBSetup(properties);
		try (InfluxDB database = new InfluxDBConfig(properties).destinationInfluxDB(setup)) {
			new InfluxService(database, setup).metricListener(new MetricCollectionEvent(new Object(), LocalDateTime.now(), List.of(new Metric(Metric.METRIC_PRODUCTION_CURRENT, BigDecimal.valueOf(7.5)))));
			database.flush();
			assertThat(rows(database, "SELECT value FROM \"" + Metric.METRIC_PRODUCTION_CURRENT + "\"")).isNotEmpty();
			return rows(database, "SHOW RETENTION POLICIES ON solardb").getFirst().get(1);
		}
	}

	private static List<List<Object>> rows(InfluxDB database, String query) {
		QueryResult.Result result = database.query(new Query(query, "solardb")).getResults().getFirst();
		assertThat(result.getError()).isNull();
		return result.getSeries().getFirst().getValues();
	}
}
