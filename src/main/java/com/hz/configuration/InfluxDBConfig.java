package com.hz.configuration;

import io.micrometer.influx.InfluxConfig;
import io.micrometer.influx.InfluxMeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.influxdb.BatchOptions;
import org.influxdb.InfluxDB;
import org.influxdb.InfluxDBFactory;
import org.influxdb.dto.Query;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.hz.configuration.Profiles.INFLUXDB;

@Configuration
@RequiredArgsConstructor
@Log4j2
public class InfluxDBConfig {

	private final EnphaseCollectorProperties config;

	static final String SOLAR_DATABASE_NAME = "solardb";
	static final String SOLAR_METRICS_DATABASE_NAME = "collectorStats";
	private static final int REJECTED_WRITE_READ_LIMIT = 64 * 1024;
	private static final int REJECTED_WRITE_LOG_LENGTH = 1000;
	private static final long REJECTED_WRITE_LOG_INTERVAL = TimeUnit.MINUTES.toNanos(1);

	private final AtomicLong lastRejectedWriteLog = new AtomicLong(System.nanoTime() - REJECTED_WRITE_LOG_INTERVAL);

	@Bean
	@Profile({INFLUXDB})
	public InfluxMeterRegistry influxMeterRegistry() {

		InfluxConfig metricsConfig;

		if (config.getInfluxdbResource().isTokenSet()) {
			// Configure for V2 InfluxDB
			metricsConfig = new InfluxConfig() {
				@NotNull
				@Override
				public String uri() {
					return config.getInfluxdbResource().getUrl();
				}

				@Override
				public String token() {
					return config.getInfluxdbResource().getToken();
				}

				@Override
				public @NotNull String bucket() {
					return SOLAR_METRICS_DATABASE_NAME;
				}

				@Override
				public String org () {
					return config.getInfluxdbResource().getOrg();
				}
				@Override
				public String get(@NotNull String k) {
					return null; // accept the rest of the defaults
				}
			};
		} else {
			// Configure for V1 InfluxDB
			metricsConfig = new InfluxConfig() {

				@NotNull
				@Contract(pure = true)
				@Override
				public String db() {
					return SOLAR_METRICS_DATABASE_NAME;
				}

				@NotNull
				@Override
				public String uri() {
					return config.getInfluxdbResource().getUrl();
				}

				@Override
				public boolean autoCreateDb() {
					return true;
				}

				@Override
				public String retentionDuration() {
					return "24h";
				}

				@Override
				public String userName() {
					return config.getInfluxdbResource().getUser();
				}

				@Override
				public String password() {
					return config.getInfluxdbResource().getPassword();
				}

				@Override
				public String get(@NotNull String k) {
					return null; // accept the rest of the defaults
				}
			};
		}

		log.info("Writing micrometer metrics to influx {} database at {}", metricsConfig.apiVersion().toString(), config.getInfluxdbResource().getUrl());

		return InfluxMeterRegistry.builder(metricsConfig).build();
	}

	@Bean
	@Profile({INFLUXDB})
	public InfluxDB destinationInfluxDB(InfluxDBSetup influxDBSetup) {
		log.info("Writing solar stats to influx database at {}", config.getInfluxdbResource().getUrl());

		InfluxDB database;

		try {
			if (config.getInfluxdbResource().noAuthenticationSet()) {
				log.info("Connecting to InfluxDB without credentials");
				database = InfluxDBFactory.connect(config.getInfluxdbResource().getUrl());
			} else if (config.getInfluxdbResource().isTokenSet()) {
				log.info("Connecting to InfluxDB with token");
				OkHttpClient.Builder client = new OkHttpClient.Builder();

				client.addInterceptor(chain -> {
					Request original = chain.request();

					Request request = original.newBuilder()
							.header("Authorization", "Token " + config.getInfluxdbResource().getToken())
							.method(original.method(), original.body())
							.build();

					Response response = chain.proceed(request);
					handleRejectedWrite(response, influxDBSetup);
					return response;
				});
				database = InfluxDBFactory.connect(config.getInfluxdbResource().getUrl(), client);
			} else {
				log.info("Connecting to InfluxDB with credentials as user {}", config.getInfluxdbResource().getUser());
				database = InfluxDBFactory.connect(config.getInfluxdbResource().getUrl(), config.getInfluxdbResource().getUser(), config.getInfluxdbResource().getPassword());
			}

			// With a token InfluxDBSetup prepares the server before the first write, as it may not be reachable yet
			if (!config.getInfluxdbResource().isTokenSet()) {
				database.query(new Query("CREATE DATABASE \"%1s\" WITH DURATION 365d".formatted(SOLAR_DATABASE_NAME)));
			}
		} catch (Exception e) {
			log.error("InfluxDB Exception: {}", e.getMessage());
			throw e;
		}

		database.setDatabase(SOLAR_DATABASE_NAME);
		database.enableBatch(BatchOptions.DEFAULTS);
		database.setLogLevel(InfluxDB.LogLevel.NONE);
		return database;
	}

	// The batching client retries or drops failed writes without telling anyone
	private void handleRejectedWrite(Response response, InfluxDBSetup influxDBSetup) throws IOException {
		if (response.isSuccessful() || !response.request().url().encodedPath().endsWith("/write")) {
			return;
		}
		if (response.code() == 404) {
			influxDBSetup.writeTargetMissing();
		}
		long now = System.nanoTime();
		long last = lastRejectedWriteLog.get();
		if (now - last >= REJECTED_WRITE_LOG_INTERVAL && lastRejectedWriteLog.compareAndSet(last, now)) {
			// Redact before cutting, so that no part of the token survives the cut
			String message = response.peekBody(REJECTED_WRITE_READ_LIMIT).string()
					.replace(config.getInfluxdbResource().getToken(), "***")
					.replaceAll("\\p{Cc}", " ")
					.strip();
			log.error("InfluxDB rejected write with status {}: {}", response.code(),
					message.substring(0, Math.min(message.length(), REJECTED_WRITE_LOG_LENGTH)));
		}
	}
}
