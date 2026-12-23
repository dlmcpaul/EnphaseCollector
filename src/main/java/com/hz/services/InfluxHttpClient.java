package com.hz.services;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hz.configuration.EnphaseCollectorProperties;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The parts of the InfluxDB HTTP API the migration needs.  InfluxQL queries and line protocol writes
 * work the same on 1.8 and on 2.x.  No error message contains the password or token.
 */
class InfluxHttpClient {

	static final String DATABASE = "solardb";
	static final String RETENTION_POLICY = "autogen";
	static final String VALUES = "values";         // the rows of a series in an answer
	static final String TARGET_LABEL = "InfluxDB 2.x";   // how error messages name the 2.x server
	private static final int ERROR_LENGTH = 500;
	private static final int DEFAULT_PORT = 8086;

	private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
	private final String label;
	private final String url;
	private final String authorization;
	private final String secret;
	private final OkHttpClient client;

	private InfluxHttpClient(String label, String url, String authorization, String secret, Duration connectTimeout, Duration callTimeout) {
		this.label = label;
		this.url = url;
		this.authorization = authorization;
		this.secret = secret;
		this.client = new OkHttpClient.Builder()
				.connectTimeout(connectTimeout)
				.readTimeout(callTimeout)
				.writeTimeout(callTimeout)
				.callTimeout(callTimeout)
				.build();
	}

	// The old 1.8 server
	static InfluxHttpClient source(EnphaseCollectorProperties properties, InfluxMigrationSettings settings, Duration timeout) {
		EnphaseCollectorProperties.ProtectedHTTPResource source = properties.getInfluxdbMigrationSource();
		String password = source.isPasswordEmpty() ? "" : source.getPassword();
		String authorization = source.isUserEmpty() ? null : Credentials.basic(source.getUser(), password);
		return new InfluxHttpClient("Old server", "http://" + source.getHost() + ":" + sourcePort(source), authorization, source.getPassword(), settings.getConnectTimeout(), timeout);
	}

	// The 2.x server
	static InfluxHttpClient target(EnphaseCollectorProperties properties, InfluxMigrationSettings settings, Duration timeout) {
		EnphaseCollectorProperties.InfluxResource target = properties.getInfluxdbResource();
		return new InfluxHttpClient(TARGET_LABEL, target.getUrl(), "Token " + target.getToken(), target.getToken(), settings.getConnectTimeout(), timeout);
	}

	static int sourcePort(EnphaseCollectorProperties.ProtectedHTTPResource source) {
		return source.getPort() > 0 ? source.getPort() : DEFAULT_PORT;
	}

	// An InfluxQL identifier
	static String identifier(String name) {
		return '"' + name.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
	}

	// A measurement name in line protocol.  A backslash is literal there, so only the separators are escaped.
	static String escapeMeasurement(String name) {
		return name.replace(",", "\\,").replace(" ", "\\ ");
	}

	static String line(String measurement, BigDecimal value, long epochMillis) {
		return escapeMeasurement(measurement) + " value=" + value + " " + epochMillis;
	}

	static String from(String measurement) {
		return identifier(RETENTION_POLICY) + "." + identifier(measurement);
	}

	String serverVersion() throws IOException {
		try (Response response = client.newCall(request(url("ping").build()).build()).execute()) {
			if (!response.isSuccessful()) {
				throw failure(response.code(), "ping returned " + response.code());
			}
			String version = response.header("X-Influxdb-Version", "");
			return version.startsWith("v") ? version.substring(1) : version;
		} catch (InfluxException e) {
			throw e;
		} catch (IOException e) {
			throw failure(0, "no valid answer, " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	// Returns the series of the single statement, times in epoch milliseconds
	JsonNode query(String influxQL) throws IOException {
		HttpUrl queryUrl = url("query")
				.addQueryParameter("db", DATABASE)
				.addQueryParameter("epoch", "ms")
				.addQueryParameter("q", influxQL)
				.build();
		JsonNode result = send(request(queryUrl).build()).path("results").path(0);
		if (result.hasNonNull("error")) {
			throw failure(400, result.path("error").asText());
		}
		return result.path("series");
	}

	// How long solardb keeps data, zero meaning forever, or null without the retention policy
	Duration retention() throws IOException {
		for (JsonNode row : query("SHOW RETENTION POLICIES ON " + identifier(DATABASE)).path(0).path(VALUES)) {
			if (RETENTION_POLICY.equals(row.path(0).asText())) {
				return Duration.parse("PT" + row.path(1).asText());
			}
		}
		return null;
	}

	// Every measurement, with the reason why it is not what this application writes, or an empty text
	Map<String, String> measurements() throws IOException {
		Set<String> tagged = new HashSet<>();
		query("SHOW TAG KEYS").forEach(series -> tagged.add(series.path("name").asText()));
		Set<String> floatsOnly = new HashSet<>();
		query("SHOW FIELD KEYS").forEach(series -> {
			JsonNode fields = series.path(VALUES);
			if (fields.size() == 1 && "value".equals(fields.path(0).path(0).asText()) && "float".equals(fields.path(0).path(1).asText())) {
				floatsOnly.add(series.path("name").asText());
			}
		});
		Map<String, String> result = new LinkedHashMap<>();
		for (JsonNode row : query("SHOW MEASUREMENTS").path(0).path(VALUES)) {
			String name = row.path(0).asText();
			String reason = "";
			if (name.chars().anyMatch(Character::isISOControl)) {
				reason = "name contains control characters";
			} else if (name.startsWith("#") || name.endsWith("\\") || name.contains("\\,") || name.contains("\\ ")) {
				reason = "name cannot be written in line protocol";
			} else if (tagged.contains(name)) {
				reason = "has tags";
			} else if (!floatsOnly.contains(name)) {
				reason = "has fields other than a float named value";
			}
			result.put(name, reason);
		}
		return result;
	}

	// Lines carry millisecond timestamps
	void write(String lines) throws IOException {
		HttpUrl writeUrl = url("write")
				.addQueryParameter("db", DATABASE)
				.addQueryParameter("rp", RETENTION_POLICY)
				.addQueryParameter("precision", "ms")
				.build();
		send(request(writeUrl).post(RequestBody.create(lines, MediaType.get("text/plain; charset=utf-8"))).build());
	}

	// The 2.x management API
	JsonNode api(String path, String... parameters) throws IOException {
		HttpUrl.Builder apiUrl = url(path);
		for (int i = 0; i < parameters.length; i += 2) {
			apiUrl.addQueryParameter(parameters[i], parameters[i + 1]);
		}
		return send(request(apiUrl.build()).build());
	}

	private HttpUrl.Builder url(String path) {
		return HttpUrl.get(url).newBuilder().addPathSegments(path);
	}

	private Request.Builder request(HttpUrl requestUrl) {
		Request.Builder request = new Request.Builder().url(requestUrl);
		if (authorization != null) {
			request.header("Authorization", authorization);
		}
		return request;
	}

	private JsonNode send(Request request) throws IOException {
		try (Response response = client.newCall(request).execute()) {
			String body = response.body() == null ? "" : response.body().string();
			if (!response.isSuccessful()) {
				throw failure(response.code(), request.method() + " " + request.url().encodedPath() + " returned " + response.code() + " " + body);
			}
			return mapper.readTree(body);
		} catch (InfluxException e) {
			throw e;
		} catch (IOException e) {
			throw failure(0, "no valid answer, " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	private InfluxException failure(int status, String message) {
		String text = label + ": " + message;
		if (secret != null && !secret.isEmpty()) {
			text = text.replace(secret, "***");
		}
		text = text.replaceAll("\\p{Cc}", " ").strip();
		return new InfluxException(status, text.substring(0, Math.min(text.length(), ERROR_LENGTH)));
	}

	static class InfluxException extends IOException {
		final int status;    // 0 when the server did not answer

		InfluxException(int status, String message) {
			super(message);
			this.status = status;
		}
	}
}
