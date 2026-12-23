package com.hz;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hz.configuration.EnphaseCollectorProperties;
import okhttp3.Credentials;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.testcontainers.containers.InfluxDBContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

// One 1.8 and one container per 2.x version, shared by the migration tests and removed when the JVM ends
final class InfluxServers {

	static final String V207 = "influxdb:2.0.7";
	static final String V210 = "influxdb:2.10";
	static final String ORG = "hzindustries";
	static final String TOKEN = "made-up-migration-token-0123456789";
	static final String USER = "made-up-admin";
	static final String PASSWORD = "made-up-password-9876";

	private static final Map<String, InfluxDBContainer<?>> CONTAINERS = new ConcurrentHashMap<>();
	private static final OkHttpClient HTTP = new OkHttpClient();
	private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

	private InfluxServers() {
	}

	static InfluxDBContainer<?> v18() {
		return CONTAINERS.computeIfAbsent("influxdb:1.8", image -> {
			InfluxDBContainer<?> container = new InfluxDBContainer<>(DockerImageName.parse(image)).withAdmin(USER).withAdminPassword(PASSWORD);
			container.start();
			return container;
		});
	}

	static InfluxDBContainer<?> v2(String version) {
		return CONTAINERS.computeIfAbsent(version, image -> {
			InfluxDBContainer<?> container = new InfluxDBContainer<>(DockerImageName.parse(image)).withOrganization(ORG).withAdminToken(TOKEN);
			container.start();
			return container;
		});
	}

	static EnphaseCollectorProperties properties(int sourcePort, int targetPort) {
		EnphaseCollectorProperties.ProtectedHTTPResource source = new EnphaseCollectorProperties.ProtectedHTTPResource();
		source.setHost("127.0.0.1");
		source.setPort(sourcePort);
		source.setUser(USER);
		source.setPassword(PASSWORD);
		EnphaseCollectorProperties.InfluxResource target = new EnphaseCollectorProperties.InfluxResource();
		target.setHost("127.0.0.1");
		target.setPort(targetPort);
		target.setToken(TOKEN);
		EnphaseCollectorProperties properties = new EnphaseCollectorProperties();
		properties.setInfluxdbResource(target);
		properties.setInfluxdbMigrationSource(source);
		properties.setRefreshSeconds(15);
		return properties;
	}

	// The settings of the application before the switch
	static EnphaseCollectorProperties oldProperties(int sourcePort) {
		EnphaseCollectorProperties.InfluxResource resource = new EnphaseCollectorProperties.InfluxResource();
		resource.setHost("127.0.0.1");
		resource.setPort(sourcePort);
		resource.setUser(USER);
		resource.setPassword(PASSWORD);
		EnphaseCollectorProperties properties = new EnphaseCollectorProperties();
		properties.setInfluxdbResource(resource);
		return properties;
	}

	// Leaves solardb as the application creates it
	static void emptySource() {
		command("DROP DATABASE solardb");
		command("CREATE DATABASE solardb WITH DURATION 365d");
	}

	static void command(String influxQL) {
		call(request(v18(), "query").post(new FormBody.Builder().add("db", "solardb").add("q", influxQL).build()));
	}

	static void write18(String... lines) {
		write(v18(), "autogen", lines);
	}

	static void write(InfluxDBContainer<?> server, String retentionPolicy, String... lines) {
		call(request(server, "write?db=solardb&precision=ms&rp=" + retentionPolicy)
				.post(RequestBody.create(String.join("\n", lines), MediaType.get("text/plain"))));
	}

	// Removes all buckets and mappings
	static void emptyTarget(String version) {
		InfluxDBContainer<?> server = v2(version);
		String orgId = orgId(server);
		for (JsonNode mapping : call(request(server, "api/v2/dbrps?orgID=" + orgId)).path("content")) {
			if (!mapping.path("virtual").asBoolean()) {
				call(request(server, "api/v2/dbrps/" + mapping.path("id").asText() + "?orgID=" + orgId).delete());
			}
		}
		for (JsonNode bucket : call(request(server, "api/v2/buckets?limit=100&orgID=" + orgId)).path("buckets")) {
			if ("user".equals(bucket.path("type").asText())) {
				call(request(server, "api/v2/buckets/" + bucket.path("id").asText()).delete());
			}
		}
	}

	static String createTargetBucket(String version, String name, long retentionSeconds) {
		InfluxDBContainer<?> server = v2(version);
		String orgId = orgId(server);
		List<Object> rules = retentionSeconds > 0 ? List.of(Map.of("type", "expire", "everySeconds", retentionSeconds)) : List.of();
		String bucket = call(request(server, "api/v2/buckets").post(json(Map.of("orgID", orgId, "name", name, "retentionRules", rules)))).path("id").asText();
		call(request(server, "api/v2/dbrps").post(json(Map.of("orgID", orgId, "bucketID", bucket, "database", "solardb", "retention_policy", "autogen", "default", true))));
		return bucket;
	}

	// Everything in solardb/autogen, as measurement to time to value
	static Map<String, Map<Long, BigDecimal>> points(InfluxDBContainer<?> server) {
		HttpUrl url = url(server, "query").newBuilder()
				.addQueryParameter("db", "solardb")
				.addQueryParameter("epoch", "ms")
				.addQueryParameter("q", "SELECT \"value\" FROM \"autogen\"./.*/")
				.build();
		Map<String, Map<Long, BigDecimal>> result = new TreeMap<>();
		JsonNode statement = call(request(server, url)).path("results").path(0);
		assertThat(statement.path("error").asText()).isEmpty();
		for (JsonNode series : statement.path("series")) {
			Map<Long, BigDecimal> values = result.computeIfAbsent(series.path("name").asText(), n -> new TreeMap<>());
			series.path("values").forEach(row -> values.put(row.path(0).asLong(), row.path(1).decimalValue().stripTrailingZeros()));
		}
		return result;
	}

	static String catalogue() {
		return call(request(v18(), "query?q=SHOW+DATABASES")).toString()
				+ call(request(v18(), "query?db=solardb&q=SHOW+RETENTION+POLICIES")).toString()
				+ call(request(v18(), "query?db=solardb&q=SHOW+MEASUREMENTS")).toString();
	}

	private static String orgId(InfluxDBContainer<?> server) {
		return call(request(server, "api/v2/orgs?org=" + ORG)).path("orgs").path(0).path("id").asText();
	}

	private static HttpUrl url(InfluxDBContainer<?> server, String path) {
		return HttpUrl.get("http://" + server.getHost() + ":" + server.getFirstMappedPort() + "/" + path);
	}

	private static Request.Builder request(InfluxDBContainer<?> server, String path) {
		return request(server, url(server, path));
	}

	private static Request.Builder request(InfluxDBContainer<?> server, HttpUrl url) {
		return new Request.Builder().url(url).header("Authorization", server == CONTAINERS.get("influxdb:1.8") ? Credentials.basic(USER, PASSWORD) : "Token " + TOKEN);
	}

	private static RequestBody json(Object body) {
		try {
			return RequestBody.create(JSON.writeValueAsBytes(body), MediaType.get("application/json"));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static JsonNode call(Request.Builder request) {
		try (Response response = HTTP.newCall(request.build()).execute()) {
			String text = response.body().string();
			assertThat(response.isSuccessful()).as("%s %s", response.code(), text).isTrue();
			return JSON.readTree(text);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	// A local port in front of a server, which can be cut off or made to swallow everything
	static final class Proxy implements AutoCloseable {

		enum Mode { PASS, DOWN, BLACKHOLE }

		final int port;
		private final ServerSocket server;
		private final List<Socket> sockets = new CopyOnWriteArrayList<>();
		private volatile Mode mode = Mode.PASS;
		private volatile Runnable beforeWrite = () -> {
		};

		Proxy(InfluxDBContainer<?> target) {
			try {
				server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			port = server.getLocalPort();
			Thread.ofVirtual().start(() -> {
				while (!server.isClosed()) {
					try {
						Socket in = server.accept();
						sockets.add(in);
						if (mode == Mode.DOWN) {
							in.close();
						} else if (mode == Mode.PASS) {
							Socket out = new Socket(target.getHost(), target.getFirstMappedPort());
							sockets.add(out);
							pipe(in, out, true);
							pipe(out, in, false);
						}
					} catch (IOException e) {
						return;
					}
				}
			});
		}

		void beforeWrite(Runnable hook) {
			beforeWrite = hook;
		}

		// Also drops the open connections
		void mode(Mode next) {
			mode = next;
			List<Socket> open = new ArrayList<>(sockets);
			sockets.removeAll(open);
			open.forEach(Proxy::closeQuietly);
		}

		private void pipe(Socket from, Socket to, boolean fromClient) {
			Thread.ofVirtual().start(() -> {
				byte[] buffer = new byte[64 * 1024];
				try (InputStream input = from.getInputStream(); OutputStream output = to.getOutputStream()) {
					for (int read = input.read(buffer); read >= 0; read = input.read(buffer)) {
						if (fromClient && new String(buffer, 0, Math.min(read, 16), StandardCharsets.US_ASCII).startsWith("POST /write")) {
							beforeWrite.run();
						}
						output.write(buffer, 0, read);
						output.flush();
					}
				} catch (IOException e) {
					// either side closed the connection
				}
			});
		}

		private static void closeQuietly(Socket socket) {
			try {
				socket.close();
			} catch (IOException e) {
				// already gone
			}
		}

		@Override
		public void close() throws IOException {
			server.close();
			mode(Mode.DOWN);
		}
	}
}
