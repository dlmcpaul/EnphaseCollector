package com.hz.controllers;

import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxMigrationEnabled;
import com.hz.services.InfluxMigrationService;
import com.hz.services.InfluxMirrorService;
import com.hz.services.InfluxRollbackService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.BooleanSupplier;

import static com.hz.configuration.Profiles.INFLUXDB;

/**
 * The migration from InfluxDB 1.8 to 2.x.  The POSTs need the header, which a form on another site cannot send.
 */
@RestController
@RequestMapping("/influx-migration")
@Profile(INFLUXDB)
@Conditional(InfluxMigrationEnabled.class)
@RequiredArgsConstructor
public class InfluxMigrationController {

	public static final String HEADER = "X-Solar-Migration";

	private final EnphaseCollectorProperties properties;
	private final InfluxMigrationService migration;
	private final InfluxMirrorService mirror;
	private final InfluxRollbackService rollback;

	public record Source(String host, int port) {
	}

	public record Target(String host, int port, String org) {
	}

	public record Status(Source source, Target target, InfluxMigrationService.Run run, InfluxMigrationService.Check check,
			InfluxMirrorService.Status mirror, InfluxRollbackService.Status rollback) {
	}

	@GetMapping(value = "/status", produces = "application/json; charset=UTF-8")
	public Status status() {
		EnphaseCollectorProperties.ProtectedHTTPResource source = properties.getInfluxdbMigrationSource();
		EnphaseCollectorProperties.InfluxResource target = properties.getInfluxdbResource();
		return new Status(
				new Source(source.getHost(), source.getPort() > 0 ? source.getPort() : 8086),
				new Target(target.getHost(), target.getPort(), target.getOrg()),
				migration.run(), migration.checkResult(), mirror.status(), rollback.status());
	}

	@PostMapping(value = "/check", produces = "application/json; charset=UTF-8")
	public ResponseEntity<Status> check(@RequestHeader(value = HEADER, required = false) String header) {
		return submit(header, migration::check);
	}

	@PostMapping(value = "/start", produces = "application/json; charset=UTF-8")
	public ResponseEntity<Status> start(@RequestHeader(value = HEADER, required = false) String header) {
		return submit(header, migration::start);
	}

	@PostMapping(value = "/repair", produces = "application/json; charset=UTF-8")
	public ResponseEntity<Status> repair(@RequestHeader(value = HEADER, required = false) String header) {
		return submit(header, migration::repair);
	}

	// 202 when accepted, 409 while another operation runs
	private ResponseEntity<Status> submit(String header, BooleanSupplier operation) {
		if (header == null) {
			return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
		}
		HttpStatus result = operation.getAsBoolean() ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT;
		return ResponseEntity.status(result).body(status());
	}
}
