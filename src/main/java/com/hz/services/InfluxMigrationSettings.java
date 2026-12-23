package com.hz.services;

import lombok.Data;

import java.time.Clock;
import java.time.Duration;

// Timing and sizes of the InfluxDB migration, changed only by tests
@Data
public class InfluxMigrationSettings {
	private Clock clock = Clock.systemUTC();
	private int queueCapacity;                              // readings, 0 means derive from the refresh interval
	private Duration connectTimeout = Duration.ofSeconds(5);
	private Duration mirrorTimeout = Duration.ofSeconds(10);
	private Duration copyTimeout = Duration.ofSeconds(60);
	private Duration retryBackoff = Duration.ofSeconds(1);  // doubles with every retry
	private Duration mirrorMaxBackoff = Duration.ofSeconds(30);
	private Duration rollbackRefresh = Duration.ofMinutes(1);
	private Duration drainWait = Duration.ofSeconds(2);     // how long the rollback check and shutdown wait for the queue to empty
}
