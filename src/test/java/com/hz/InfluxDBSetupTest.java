package com.hz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxDBConfig;
import com.hz.configuration.InfluxDBSetup;
import com.hz.metrics.Metric;
import com.hz.models.events.MetricCollectionEvent;
import com.hz.services.InfluxService;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.influxdb.InfluxDB;
import org.influxdb.dto.Query;
import org.influxdb.dto.QueryResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.containers.InfluxDBContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

// Acceptance tests A1 to A6 for the InfluxDB 2.x setup. Each test starts from an emptied server.
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class InfluxDBSetupTest {

	private static final String V207 = "influxdb:2.0.7";
	private static final String V210 = "influxdb:2.10";
	private static final String ORG = "hzindustries";
	private static final String ADMIN_TOKEN = "made-up-admin-token-0123456789";
	private static final String MEASUREMENT = Metric.METRIC_PRODUCTION_CURRENT;

	private static final Map<String, InfluxDBContainer<?>> CONTAINERS = new HashMap<>();
	private static final OkHttpClient HTTP = new OkHttpClient();
	private static final ObjectMapper JSON = new ObjectMapper();

	private final List<InfluxDB> opened = new ArrayList<>();

	@AfterEach
	void closeClients() {
		opened.forEach(InfluxDB::close);
	}

	@AfterAll
	static void stopContainers() {
		CONTAINERS.values().forEach(InfluxDBContainer::stop);
		CONTAINERS.clear();
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a1EmptyServerStoresTheMetric(String image) throws IOException {
		Server server = emptyServer(image);
		App app = app(server.properties(ADMIN_TOKEN));

		app.collect(123.5);

		assertThat(server.values()).containsExactly(123.5);
		assertThat(server.retentionSeconds("solardb")).isZero();
		assertThat(server.retentionSeconds("collectorStats")).isEqualTo(Duration.ofHours(24).toSeconds());
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a1RetentionDaysLimitTheHistory(String image) throws IOException {
		Server server = emptyServer(image);
		EnphaseCollectorProperties properties = server.properties(ADMIN_TOKEN);
		properties.getInfluxdbResource().setRetentionDays(30);

		app(properties).collect(1.5);

		assertThat(server.values()).containsExactly(1.5);
		assertThat(server.retentionSeconds("solardb")).isEqualTo(Duration.ofDays(30).toSeconds());
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a2SetupTwiceCreatesNothingTwice(String image, CapturedOutput output) throws IOException {
		Server server = emptyServer(image);

		assertThat(new InfluxDBSetup(server.properties(ADMIN_TOKEN)).ensureReady()).isTrue();
		String first = server.snapshot();
		assertThat(new InfluxDBSetup(server.properties(ADMIN_TOKEN)).ensureReady()).isTrue();

		assertThat(first).contains("solardb", "collectorStats");
		assertThat(server.snapshot()).isEqualTo(first);
		assertThat(output).doesNotContain(" WARN ", " ERROR ");
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a3PreparedUpgradeBucketWithMappingIsUsedAsIs(String image) throws IOException {
		Server server = emptyServer(image);
		String bucket = server.createBucket("solardb/autogen");
		server.createMapping(bucket);
		server.createBucket("collectorStats");
		String before = server.snapshot();

		app(server.properties(ADMIN_TOKEN)).collect(42.25);

		assertThat(server.values()).containsExactly(42.25);
		assertThat(server.snapshot()).isEqualTo(before);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a3PreparedUpgradeBucketWithoutDefaultMappingIsUsed(String image) throws IOException {
		Server server = emptyServer(image);
		String bucket = server.createBucket("solardb/autogen");

		app(server.properties(ADMIN_TOKEN)).collect(17.75);

		assertThat(server.values()).containsExactly(17.75);
		assertThat(server.userBuckets()).containsExactlyInAnyOrder("solardb/autogen", "collectorStats");
		assertThat(server.defaultMappingBucket()).isEqualTo(bucket);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a4WriteOnlyTokenOnPreparedServerWrites(String image) throws IOException {
		Server server = emptyServer(image);
		String bucket = server.createBucket("solardb/autogen");
		server.createMapping(bucket);
		String writeOnly = server.writeOnlyToken(bucket);

		app(server.properties(writeOnly)).collect(64.5);

		assertThat(server.values()).containsExactly(64.5);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a5RejectedWriteIsLoggedWithoutTheToken(String image, CapturedOutput output) throws IOException {
		Server server = emptyServer(image);
		String writeOnly = server.writeOnlyToken(server.createBucket("unrelated"));
		App app = app(server.properties(writeOnly));

		app.collect(5.5);
		awaitOutput(output, "InfluxDB rejected write");
		app.collect(6.5);
		// A second log entry would follow within this time
		await().during(Duration.ofMillis(1500)).until(() -> output.getAll().contains("InfluxDB rejected write"));

		assertThat(output.getAll().lines().filter(l -> l.contains("InfluxDB rejected write")))
				.singleElement().asString().contains("ERROR", "404");
		assertThat(output).doesNotContain(writeOnly, ADMIN_TOKEN);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a6ServerUnavailableAtFirstEventIsSetUpLater(String image) throws IOException {
		Server server = emptyServer(image);
		try (LateProxy proxy = new LateProxy(server.container)) {
			EnphaseCollectorProperties properties = server.properties(ADMIN_TOKEN);
			properties.getInfluxdbResource().setPort(proxy.port);
			App app = app(properties);

			assertThatCode(() -> app.collect(1.25)).doesNotThrowAnyException();
			proxy.start();
			app.collect(2.25);

			assertThat(server.values()).containsExactly(2.25);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a6OrganisationCreatedLaterIsSetUpWithoutARestart(String image) throws IOException {
		Server server = emptyServer(image);
		EnphaseCollectorProperties properties = server.properties(ADMIN_TOKEN);
		MutableClock clock = new MutableClock();
		App app = app(properties, new InfluxDBSetup(properties, clock));

		server.renameOrganisation("not-yet-there");
		app.collect(1.25);
		server.renameOrganisation(ORG);
		clock.advance(Duration.ofMinutes(5));
		app.collect(2.25);

		assertThat(server.values()).contains(2.25);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a6DeletedBucketIsCreatedAgain(String image) throws IOException {
		Server server = emptyServer(image);
		App app = app(server.properties(ADMIN_TOKEN));
		app.collect(1.25);

		server.deleteBucket("solardb");
		app.collect(2.25);
		app.collect(3.25);

		assertThat(server.values()).contains(3.25);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void a1ConfiguredOrganisationIsUsed(String image) throws IOException {
		Server server = emptyServer(image);
		EnphaseCollectorProperties properties = server.properties(ADMIN_TOKEN);
		properties.getInfluxdbResource().setOrg("made-up-org");
		server.renameOrganisation("made-up-org");
		try {
			app(properties).collect(9.5);

			assertThat(server.values()).containsExactly(9.5);
		} finally {
			server.renameOrganisation(ORG);
		}
	}

	private static void awaitOutput(CapturedOutput output, String text) {
		await().until(() -> output.getAll().contains(text));
	}

	private App app(EnphaseCollectorProperties properties) {
		return app(properties, new InfluxDBSetup(properties));
	}

	private App app(EnphaseCollectorProperties properties, InfluxDBSetup setup) {
		InfluxDB database = new InfluxDBConfig(properties).destinationInfluxDB(setup);
		opened.add(database);
		return new App(database, new InfluxService(database, setup));
	}

	private record App(InfluxDB database, InfluxService service) {
		void collect(double value) {
			service.metricListener(new MetricCollectionEvent(this, LocalDateTime.now(), List.of(new Metric(MEASUREMENT, BigDecimal.valueOf(value)))));
			database.flush();
		}
	}

	private Server emptyServer(String image) throws IOException {
		InfluxDBContainer<?> container = CONTAINERS.computeIfAbsent(image, i -> {
			InfluxDBContainer<?> c = new InfluxDBContainer<>(DockerImageName.parse(i))
					.withOrganization(ORG)
					.withAdminToken(ADMIN_TOKEN);
			c.start();
			return c;
		});
		Server server = new Server(container);
		server.empty();
		return server;
	}

	// Admin access to a container, used to prepare it and to read back what the app did
	private final class Server {
		private final InfluxDBContainer<?> container;
		private final String url;
		private final String orgId;

		Server(InfluxDBContainer<?> container) throws IOException {
			this.container = container;
			this.url = "http://" + container.getHost() + ":" + container.getFirstMappedPort();
			this.orgId = call("GET", "/api/v2/orgs?org=" + ORG, null).path("orgs").path(0).path("id").asText();
		}

		EnphaseCollectorProperties properties(String token) {
			EnphaseCollectorProperties.InfluxResource resource = new EnphaseCollectorProperties.InfluxResource();
			resource.setHost(container.getHost());
			resource.setPort(container.getFirstMappedPort());
			resource.setToken(token);
			EnphaseCollectorProperties properties = new EnphaseCollectorProperties();
			properties.setInfluxdbResource(resource);
			return properties;
		}

		void empty() throws IOException {
			for (JsonNode mapping : mappings()) {
				if (!mapping.path("virtual").asBoolean()) {
					call("DELETE", "/api/v2/dbrps/" + mapping.path("id").asText() + "?orgID=" + orgId, null);
				}
			}
			for (JsonNode bucket : buckets()) {
				call("DELETE", "/api/v2/buckets/" + bucket.path("id").asText(), null);
			}
		}

		List<JsonNode> buckets() throws IOException {
			List<JsonNode> result = new ArrayList<>();
			call("GET", "/api/v2/buckets?limit=100&orgID=" + orgId, null).path("buckets").forEach(b -> {
				if ("user".equals(b.path("type").asText())) {
					result.add(b);
				}
			});
			return result;
		}

		List<JsonNode> mappings() throws IOException {
			List<JsonNode> result = new ArrayList<>();
			call("GET", "/api/v2/dbrps?orgID=" + orgId, null).path("content").forEach(result::add);
			return result;
		}

		List<String> userBuckets() throws IOException {
			return buckets().stream().map(b -> b.path("name").asText()).toList();
		}

		String snapshot() throws IOException {
			TreeSet<String> lines = new TreeSet<>();
			buckets().forEach(b -> lines.add("bucket " + b.path("name").asText() + " " + b.path("id").asText() + " " + b.path("retentionRules")));
			mappings().forEach(m -> lines.add("mapping " + m.path("database").asText() + "/" + m.path("retention_policy").asText() + " default=" + m.path("default").asBoolean() + " " + m.path("bucketID").asText()));
			return String.join("\n", lines);
		}

		long retentionSeconds(String name) throws IOException {
			return buckets().stream().filter(b -> name.equals(b.path("name").asText())).findFirst().orElseThrow()
					.path("retentionRules").path(0).path("everySeconds").asLong(0);
		}

		String defaultMappingBucket() throws IOException {
			return mappings().stream()
					.filter(m -> "solardb".equals(m.path("database").asText()) && m.path("default").asBoolean())
					.findFirst().orElseThrow().path("bucketID").asText();
		}

		String createBucket(String name) throws IOException {
			return call("POST", "/api/v2/buckets", Map.of("orgID", orgId, "name", name, "retentionRules", List.of())).path("id").asText();
		}

		void createMapping(String bucketId) throws IOException {
			call("POST", "/api/v2/dbrps", Map.of("orgID", orgId, "bucketID", bucketId, "database", "solardb", "retention_policy", "autogen", "default", true));
		}

		void renameOrganisation(String name) throws IOException {
			call("PATCH", "/api/v2/orgs/" + orgId, Map.of("name", name));
		}

		void deleteBucket(String name) throws IOException {
			String id = buckets().stream().filter(b -> name.equals(b.path("name").asText())).findFirst().orElseThrow().path("id").asText();
			call("DELETE", "/api/v2/buckets/" + id, null);
		}

		String writeOnlyToken(String bucketId) throws IOException {
			Map<String, Object> permission = Map.of("action", "write", "resource", Map.of("type", "buckets", "id", bucketId, "orgID", orgId));
			return call("POST", "/api/v2/authorizations", Map.of("orgID", orgId, "permissions", List.of(permission))).path("token").asText();
		}

		// Reads through InfluxQL, the way the app's consumers do
		List<Double> values() {
			EnphaseCollectorProperties properties = properties(ADMIN_TOKEN);
			InfluxDB database = new InfluxDBConfig(properties).destinationInfluxDB(new InfluxDBSetup(properties));
			opened.add(database);
			QueryResult result = database.query(new Query("SELECT value FROM \"" + MEASUREMENT + "\"", "solardb"));
			QueryResult.Result first = result.getResults().getFirst();
			assertThat(first.getError()).isNull();
			if (first.getSeries() == null) {
				return List.of();
			}
			return first.getSeries().getFirst().getValues().stream().map(row -> ((Number) row.get(1)).doubleValue()).toList();
		}

		private JsonNode call(String method, String path, Object body) throws IOException {
			Request request = new Request.Builder()
					.url(HttpUrl.get(url + path))
					.header("Authorization", "Token " + ADMIN_TOKEN)
					.method(method, body == null ? null : RequestBody.create(JSON.writeValueAsBytes(body), MediaType.get("application/json")))
					.build();
			try (Response response = HTTP.newCall(request).execute()) {
				String text = response.body().string();
				assertThat(response.isSuccessful()).as("%s %s %s %s", method, path, response.code(), text).isTrue();
				return JSON.readTree(text);
			}
		}
	}

	// Forwards a local port to the container, but only once started
	private static final class LateProxy implements AutoCloseable {
		private final InfluxDBContainer<?> target;
		private final int port;
		private ServerSocket server;

		LateProxy(InfluxDBContainer<?> target) throws IOException {
			this.target = target;
			try (ServerSocket probe = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
				this.port = probe.getLocalPort();
			}
		}

		void start() throws IOException {
			server = new ServerSocket(port, 50, InetAddress.getByName(target.getHost()));
			Thread.ofVirtual().start(() -> {
				while (!server.isClosed()) {
					try {
						Socket in = server.accept();
						Socket out = new Socket(target.getHost(), target.getFirstMappedPort());
						pipe(in, out);
						pipe(out, in);
					} catch (IOException e) {
						return;
					}
				}
			});
		}

		private void pipe(Socket from, Socket to) {
			Thread.ofVirtual().start(() -> {
				try (InputStream input = from.getInputStream(); OutputStream output = to.getOutputStream()) {
					input.transferTo(output);
				} catch (IOException e) {
					// either side closed the connection
				}
			});
		}

		@Override
		public void close() throws IOException {
			if (server != null) {
				server.close();
			}
		}
	}
}
