package com.hz.configuration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.log4j.Log4j2;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.hz.configuration.InfluxDBConfig.SOLAR_DATABASE_NAME;
import static com.hz.configuration.InfluxDBConfig.SOLAR_METRICS_DATABASE_NAME;
import static com.hz.configuration.Profiles.INFLUXDB;

/**
 * Prepares a server accessed with a token.  InfluxDB 2.x needs buckets and a DBRP mapping
 * before it accepts the 1.x style writes and queries this application uses.
 * Does nothing when no token is configured.
 */
@Component
@Profile(INFLUXDB)
@Log4j2
public class InfluxDBSetup {

	private static final String RETENTION_POLICY = "autogen";
	private static final String UPGRADED_BUCKET_NAME = SOLAR_DATABASE_NAME + "/" + RETENTION_POLICY;
	private static final String ORG_ID = "orgID";
	private static final int SECONDS_PER_DAY = 86400;
	private static final int KEEP_EVERYTHING = 0;
	private static final Duration REJECTED_RETRY_INTERVAL = Duration.ofMinutes(5);

	private final EnphaseCollectorProperties.InfluxResource influx;
	private final OkHttpClient client = new OkHttpClient();
	private final ObjectMapper mapper = new ObjectMapper();
	private final Clock clock;
	private final AtomicBoolean writeTargetMissing = new AtomicBoolean();
	private boolean ready;
	private Instant nextRejectedRetry = Instant.MIN;
	private Instant nextRepair = Instant.MIN;
	private String lastRejection;

	@Autowired
	public InfluxDBSetup(EnphaseCollectorProperties config) {
		this(config, Clock.systemUTC());
	}

	public InfluxDBSetup(EnphaseCollectorProperties config, Clock clock) {
		this.influx = config.getInfluxdbResource();
		this.clock = clock;
	}

	// A write was answered with 404, so a bucket, mapping or database may have gone since setup
	void writeTargetMissing() {
		writeTargetMissing.set(true);
	}

	// Never throws.  False means the server could not be reached, so try again later.
	public synchronized boolean ensureReady() {
		if (!influx.isTokenSet()) {
			return true;
		}
		Instant now = clock.instant();
		// Limited, as setup cannot fix every 404
		if (writeTargetMissing.getAndSet(false) && ready && !now.isBefore(nextRepair)) {
			ready = false;
			nextRepair = now.plus(REJECTED_RETRY_INTERVAL);
		}
		if (ready || now.isBefore(nextRejectedRetry)) {
			return true;
		}
		try {
			setup();
			ready = true;
			lastRejection = null;
		} catch (RejectedException e) {
			if (e.isTemporary()) {
				log.warn("InfluxDB setup failed, will retry: {}", e.getMessage());
				return false;
			}
			nextRejectedRetry = now.plus(REJECTED_RETRY_INTERVAL);
			warnRejected(e);
		} catch (Exception e) {
			log.warn("InfluxDB setup failed, will retry: {}", e.getMessage());
			return false;
		}
		return true;
	}

	private void warnRejected(RejectedException e) {
		String advice = e.advice != null ? e.advice
				: "Check that organisation '%s' exists and prepare bucket '%s', a default DBRP mapping %s/%s to it and bucket '%s', or use a token allowed to create them"
				.formatted(influx.getOrg(), SOLAR_DATABASE_NAME, SOLAR_DATABASE_NAME, RETENTION_POLICY, SOLAR_METRICS_DATABASE_NAME);
		String warning = "InfluxDB setup not possible (%s). Writing anyway.  %s".formatted(e.getMessage(), advice);
		if (!warning.equals(lastRejection)) {
			log.warn(warning);
			lastRejection = warning;
		}
	}

	private void setup() throws IOException {
		if (serverVersion().startsWith("1.")) {
			createDatabase();
			return;
		}

		String orgId = findOrganisation();
		ensureSolarMapping(orgId);
		if (findBucket(orgId, SOLAR_METRICS_DATABASE_NAME) == null) {
			createBucket(orgId, SOLAR_METRICS_DATABASE_NAME, SECONDS_PER_DAY);
		}
	}

	private String serverVersion() throws IOException {
		try (Response response = client.newCall(new Request.Builder().url(url("ping").build()).build()).execute()) {
			if (!response.isSuccessful()) {
				throw new RejectedException(response.code(), "ping returned " + response.code());
			}
			String version = response.header("X-Influxdb-Version", "");
			return version.startsWith("v") ? version.substring(1) : version;
		}
	}

	private void createDatabase() throws IOException {
		int days = retentionDays();
		String query = "CREATE DATABASE \"%s\"%s".formatted(SOLAR_DATABASE_NAME, days > 0 ? " WITH DURATION " + days + "d" : "");
		try {
			send(request(url("query").build()).post(new FormBody.Builder().add("q", query).build()).build());
		} catch (RejectedException e) {
			if (e.status == 401 || e.status == 403) {
				throw new RejectedException(e.status, e.getMessage(),
						"This is InfluxDB 1.x: create database '%s' on the server, or use a token allowed to create it".formatted(SOLAR_DATABASE_NAME));
			}
			throw e;
		}
	}

	private String findOrganisation() throws IOException {
		JsonNode orgs = send(request(url("api/v2/orgs").addQueryParameter("org", influx.getOrg()).build()).build()).path("orgs");
		for (JsonNode org : orgs) {
			if (influx.getOrg().equals(org.path("name").asText())) {
				return org.path("id").asText();
			}
		}
		throw new RejectedException(404, "organisation not found");
	}

	// Writes and InfluxQL queries reach whichever bucket the default mapping of the database points to.
	// The server removes a mapping together with its bucket, and keeps one explicit mapping as default.
	private void ensureSolarMapping(String orgId) throws IOException {
		JsonNode mappings = send(request(url("api/v2/dbrps").addQueryParameter(ORG_ID, orgId).addQueryParameter("db", SOLAR_DATABASE_NAME).build()).build())
				.path("content");
		for (JsonNode mapping : mappings) {
			if (mapping.path("default").asBoolean()) {
				return;
			}
		}
		String bucketId = findBucket(orgId, UPGRADED_BUCKET_NAME);
		if (bucketId == null) {
			bucketId = findBucket(orgId, SOLAR_DATABASE_NAME);
		}
		if (bucketId == null) {
			bucketId = createBucket(orgId, SOLAR_DATABASE_NAME, (long) retentionDays() * SECONDS_PER_DAY);
		}
		send(request(url("api/v2/dbrps").build()).post(json(Map.of(
				ORG_ID, orgId,
				"bucketID", bucketId,
				"database", SOLAR_DATABASE_NAME,
				"retention_policy", RETENTION_POLICY,
				"default", true))).build());
		log.info("Created InfluxDB mapping for database {}", SOLAR_DATABASE_NAME);
	}

	private String findBucket(String orgId, String name) throws IOException {
		try {
			JsonNode buckets = send(request(url("api/v2/buckets").addQueryParameter(ORG_ID, orgId).addQueryParameter("name", name).build()).build()).path("buckets");
			for (JsonNode bucket : buckets) {
				if (name.equals(bucket.path("name").asText())) {
					return bucket.path("id").asText();
				}
			}
			return null;
		} catch (RejectedException e) {
			if (e.status == 404) {
				return null;
			}
			throw e;
		}
	}

	// A retention of 0 seconds keeps data forever
	private String createBucket(String orgId, String name, long retentionSeconds) throws IOException {
		List<Object> rules = retentionSeconds > 0 ? List.of(Map.of("type", "expire", "everySeconds", retentionSeconds)) : List.of();
		String id = send(request(url("api/v2/buckets").build()).post(json(Map.of(ORG_ID, orgId, "name", name, "retentionRules", rules))).build())
				.path("id").asText();
		log.info("Created InfluxDB bucket {}", name);
		return id;
	}

	private int retentionDays() {
		return influx.getRetentionDays() == null ? KEEP_EVERYTHING : influx.getRetentionDays();
	}

	private HttpUrl.Builder url(String path) {
		return HttpUrl.get(influx.getUrl()).newBuilder().addPathSegments(path);
	}

	private Request.Builder request(HttpUrl url) {
		return new Request.Builder().url(url).header("Authorization", "Token " + influx.getToken());
	}

	private RequestBody json(Object body) throws IOException {
		return RequestBody.create(mapper.writeValueAsBytes(body), MediaType.get("application/json"));
	}

	private JsonNode send(Request request) throws IOException {
		try (Response response = client.newCall(request).execute()) {
			String body = response.body() == null ? "" : response.body().string();
			if (!response.isSuccessful()) {
				throw new RejectedException(response.code(), request.method() + " " + request.url().encodedPath() + " returned " + response.code());
			}
			return mapper.readTree(body);
		}
	}

	private static class RejectedException extends IOException {
		private final int status;
		private final String advice;

		RejectedException(int status, String message) {
			this(status, message, null);
		}

		RejectedException(int status, String message, String advice) {
			super(message);
			this.status = status;
			this.advice = advice;
		}

		boolean isTemporary() {
			return status >= 500 || status == 429;
		}
	}
}
