package com.hz.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxDBSetup;
import com.hz.configuration.InfluxMigrationEnabled;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.hz.configuration.Profiles.INFLUXDB;
import static com.hz.services.InfluxHttpClient.DATABASE;
import static com.hz.services.InfluxHttpClient.RETENTION_POLICY;
import static com.hz.services.InfluxHttpClient.VALUES;
import static com.hz.services.InfluxHttpClient.from;
import static com.hz.services.InfluxHttpClient.identifier;

/**
 * Copies history between the old 1.8 server and 2.x.  COPY goes to 2.x and is the migration.
 * REPAIR goes to the old server, only adding points it lacks.  One run at a time, in the background.
 */
@Service
@Profile(INFLUXDB)
@Conditional(InfluxMigrationEnabled.class)
@Log4j2
public class InfluxMigrationService implements DisposableBean {

	private static final long WINDOW_MILLIS = Duration.ofDays(1).toMillis();
	private static final int POINTS_PER_WRITE = 5000;
	private static final int RETRIES = 3;
	// Readings may carry times later than now()
	private static final String ALL_TIME = " WHERE time >= 0ms AND time <= '2200-01-01T00:00:00Z'";
	// Points this close to the end of the retention time are left out, as the server would refuse them
	private static final Duration EXPIRY_MARGIN = Duration.ofHours(1);

	public enum State { IDLE, CHECKING, READY, RUNNING, VERIFYING, DONE, FAILED }

	public enum Direction { COPY, REPAIR }

	public enum MetricState { WAITING, COPYING, VERIFIED, FAILED }

	public record NotCopied(String name, String reason) {
	}

	public record Check(boolean ok, List<String> problems, List<NotCopied> notCopied, String sourceVersion, String targetVersion,
			Integer sourceRetentionDays, Integer targetRetentionDays, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant checkedAt) {
	}

	public record MetricProgress(String name, MetricState status, long pointsDone, long pointsTotal) {
	}

	// Retention days of 0 mean keep forever
	public record Run(State state, Direction direction, String error, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant startedAt, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant finishedAt, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant lastProgressAt,
			int percent, long pointsDone, long pointsTotal, long pointsWritten, String currentMetric, int metricsDone, int metricsTotal,
			long elapsedSeconds, Long estimatedSecondsLeft, List<MetricProgress> metrics) {
	}

	private static class Item {
		private final String name;
		private long first;
		private long last;
		private long total;
		private long done;
		private long verified;
		private MetricState state = MetricState.WAITING;

		Item(String name) {
			this.name = name;
		}
	}

	private record Plan(List<String> measurements, Duration destinationRetention) {
	}

	@FunctionalInterface
	private interface Request<T> {
		T call() throws IOException;
	}

	private final InfluxDBSetup influxDBSetup;
	private final InfluxMirrorService mirror;
	private final InfluxRollbackService rollback;
	private final InfluxMigrationSettings settings;
	private final EnphaseCollectorProperties properties;
	private final InfluxHttpClient source;
	private final InfluxHttpClient target;

	// Guarded by this
	private State state = State.IDLE;
	private Direction direction;
	private String error;
	private Instant startedAt;
	private Instant finishedAt;
	private Instant copyStartedAt;
	private Instant lastProgressAt;
	private long pointsWritten;
	private List<Item> items = List.of();
	private Item current;
	private Check check;
	private Thread worker;

	@Autowired
	public InfluxMigrationService(EnphaseCollectorProperties properties, InfluxDBSetup influxDBSetup, InfluxMirrorService mirror, InfluxRollbackService rollback) {
		this(properties, influxDBSetup, mirror, rollback, new InfluxMigrationSettings());
	}

	public InfluxMigrationService(EnphaseCollectorProperties properties, InfluxDBSetup influxDBSetup, InfluxMirrorService mirror,
			InfluxRollbackService rollback, InfluxMigrationSettings settings) {
		this.properties = properties;
		this.influxDBSetup = influxDBSetup;
		this.mirror = mirror;
		this.rollback = rollback;
		this.settings = settings;
		this.source = InfluxHttpClient.source(properties, settings, settings.getCopyTimeout());
		this.target = InfluxHttpClient.target(properties, settings, settings.getCopyTimeout());
	}

	// The three operations return false when another one is still running
	public boolean check() {
		return submit(Direction.COPY, false);
	}

	public boolean start() {
		return submit(Direction.COPY, true);
	}

	public boolean repair() {
		return submit(Direction.REPAIR, true);
	}

	public synchronized Check checkResult() {
		return check;
	}

	public synchronized Run run() {
		long total = items.stream().mapToLong(i -> i.total).sum();
		long done = items.stream().mapToLong(i -> i.done).sum();
		// Copying and verifying each count for half of the work, and only a finished run is at 100
		long work = 2 * total;
		long workDone = done + items.stream().mapToLong(i -> i.verified).sum();
		int percent = total == 0 ? 0 : (int) Math.min(99, workDone * 100 / work);
		if (state == State.DONE) {
			percent = 100;
		}
		Instant end = finishedAt != null ? finishedAt : settings.getClock().instant();
		long elapsed = startedAt == null ? 0 : Duration.between(startedAt, end).toSeconds();
		Long left = null;
		if ((state == State.RUNNING || state == State.VERIFYING) && workDone > 0) {
			left = Math.max(1, Duration.between(copyStartedAt, end).toMillis() * (work - workDone) / workDone / 1000);
		}
		return new Run(state, direction, error, startedAt, finishedAt, lastProgressAt, percent, done, total, pointsWritten,
				current == null ? null : current.name,
				(int) items.stream().filter(i -> i.state == MetricState.VERIFIED).count(), items.size(), elapsed, left,
				items.stream().map(i -> new MetricProgress(i.name, i.state, i.done, i.total)).toList());
	}

	@Override
	public synchronized void destroy() {
		if (worker != null) {
			worker.interrupt();
		}
	}

	private synchronized boolean submit(Direction requested, boolean copy) {
		if (worker != null && worker.isAlive()) {
			return false;
		}
		state = State.CHECKING;
		direction = requested;
		error = null;
		startedAt = settings.getClock().instant();
		finishedAt = null;
		lastProgressAt = startedAt;
		pointsWritten = 0;
		items = List.of();
		current = null;
		check = null;
		worker = Thread.ofPlatform().daemon().name("influx-migration").unstarted(() -> execute(requested, copy));
		worker.start();
		return true;
	}

	private void execute(Direction requested, boolean copy) {
		try {
			Plan plan = runCheck(requested);
			if (plan == null) {
				return;
			}
			if (!copy) {
				finish(State.READY, null);
				return;
			}
			transfer(requested, plan);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			log.error("InfluxDB {} failed: {}", requested, e.getMessage());
			synchronized (this) {
				if (current != null) {
					current.state = MetricState.FAILED;
				}
			}
			finish(State.FAILED, e.getMessage());
		}
	}

	private synchronized void finish(State result, String message) {
		state = result;
		error = message;
		finishedAt = settings.getClock().instant();
		current = null;
	}

	// Returns null when a problem blocks the run
	private Plan runCheck(Direction requested) throws IOException, InterruptedException {
		List<String> problems = new ArrayList<>();
		List<NotCopied> notCopied = new ArrayList<>();
		String sourceVersion = retry(source::serverVersion);
		String targetVersion = retry(target::serverVersion);
		checkServers(sourceVersion, targetVersion, problems);

		Duration sourceRetention = null;
		Duration targetRetention = null;
		if (problems.isEmpty()) {
			influxDBSetup.ensureReady();
			sourceRetention = retry(source::retention);
			JsonNode bucket = targetBucket();
			if (bucket != null) {
				targetRetention = Duration.ofSeconds(bucket.path("retentionRules").path(0).path("everySeconds").asLong(0));
			}
			checkRetention(requested, sourceRetention, bucket, targetRetention, problems);
		}
		List<String> measurements = List.of();
		if (problems.isEmpty()) {
			measurements = readableMeasurements(requested == Direction.COPY ? source : target, notCopied);
			otherRetentionPolicies(notCopied);
		}
		Check result = new Check(problems.isEmpty(), List.copyOf(problems), List.copyOf(notCopied), sourceVersion, targetVersion,
				days(sourceRetention), days(targetRetention), settings.getClock().instant());
		synchronized (this) {
			check = result;
		}
		if (!result.ok()) {
			finish(State.FAILED, String.join(" ", problems));
			return null;
		}
		return new Plan(measurements, requested == Direction.COPY ? targetRetention : sourceRetention);
	}

	private void checkServers(String sourceVersion, String targetVersion, List<String> problems) throws IOException, InterruptedException {
		if (!sourceVersion.startsWith("1.")) {
			problems.add("The old server must be InfluxDB 1.x, but it reports version '%s'. Check envoy.influxdbMigrationSource.".formatted(sourceVersion));
		}
		if (targetVersion.startsWith("1.")) {
			problems.add("The new server must be InfluxDB 2.x, but it reports version '%s'. Check envoy.influxdbResource.".formatted(targetVersion));
		}
		if (sameServer()) {
			problems.add("The old server and InfluxDB 2.x are the same server.");
		}
		if (problems.isEmpty() && !hasDatabase(source)) {
			problems.add("The old server has no database %s. This is the wrong server, or the user may not read it.".formatted(DATABASE));
		}
	}

	private void checkRetention(Direction requested, Duration sourceRetention, JsonNode bucket, Duration targetRetention, List<String> problems) {
		if (sourceRetention == null) {
			problems.add("The old server has no retention policy %s in database %s.".formatted(RETENTION_POLICY, DATABASE));
		}
		if (bucket == null) {
			problems.add("InfluxDB 2.x has no DBRP mapping %s/%s to a bucket. Check the organisation and token, then see the log."
					.formatted(DATABASE, RETENTION_POLICY));
		} else if (requested == Direction.COPY && sourceRetention != null && shorter(targetRetention, sourceRetention)) {
			problems.add(("InfluxDB 2.x keeps data for %d days but the old server keeps it %s. Raise the retention of bucket '%s' in InfluxDB 2.x "
					+ "(Load Data, Buckets, Settings, or 'influx bucket update --id %s --retention %s'), then check again.")
					.formatted(targetRetention.toDays(), sourceRetention.isZero() ? "forever" : "for " + sourceRetention.toDays() + " days",
							bucket.path("name").asText(), bucket.path("id").asText(), sourceRetention.toSeconds() + "s"));
		}
	}

	private List<String> readableMeasurements(InfluxHttpClient origin, List<NotCopied> notCopied) throws IOException, InterruptedException {
		List<String> result = new ArrayList<>();
		for (String name : measurements(origin, notCopied)) {
			// InfluxDB lists some names with backslashes that it cannot query itself
			if (edge(origin, name, "ASC") == null) {
				notCopied.add(new NotCopied(name, "no readable data in retention policy " + RETENTION_POLICY));
			} else {
				result.add(name);
			}
		}
		return result;
	}

	private boolean sameServer() {
		EnphaseCollectorProperties.InfluxResource influx = properties.getInfluxdbResource();
		return influx.getHost().equalsIgnoreCase(properties.getInfluxdbMigrationSource().getHost())
				&& influx.getPort() == InfluxHttpClient.sourcePort(properties.getInfluxdbMigrationSource());
	}

	private Integer days(Duration retention) {
		return retention == null ? null : (int) retention.toDays();
	}

	// Zero keeps data forever
	private boolean shorter(Duration retention, Duration than) {
		return !retention.isZero() && (than.isZero() || retention.compareTo(than) < 0);
	}

	private boolean hasDatabase(InfluxHttpClient server) throws IOException, InterruptedException {
		for (JsonNode row : retry(() -> server.query("SHOW DATABASES")).path(0).path(VALUES)) {
			if (DATABASE.equals(row.path(0).asText())) {
				return true;
			}
		}
		return false;
	}

	// The bucket that writes to solardb/autogen reach, an explicit mapping winning over a virtual one
	private JsonNode targetBucket() throws IOException, InterruptedException {
		String org = properties.getInfluxdbResource().getOrg();
		String orgId = null;
		for (JsonNode candidate : retry(() -> target.api("api/v2/orgs", "org", org)).path("orgs")) {
			if (org.equals(candidate.path("name").asText())) {
				orgId = candidate.path("id").asText();
			}
		}
		if (orgId == null) {
			return null;
		}
		String id = orgId;
		JsonNode mapping = null;
		for (JsonNode candidate : retry(() -> target.api("api/v2/dbrps", "orgID", id, "db", DATABASE)).path("content")) {
			if (RETENTION_POLICY.equals(candidate.path("retention_policy").asText()) && (mapping == null || !candidate.path("virtual").asBoolean())) {
				mapping = candidate;
			}
		}
		if (mapping == null) {
			return null;
		}
		String bucketId = mapping.path("bucketID").asText();
		return retry(() -> target.api("api/v2/buckets/" + bucketId));
	}

	// The measurements holding what this application writes.  The others are listed with the reason.
	private List<String> measurements(InfluxHttpClient origin, List<NotCopied> notCopied) throws IOException, InterruptedException {
		List<String> result = new ArrayList<>();
		retry(origin::measurements).forEach((name, reason) -> {
			if (reason.isEmpty()) {
				result.add(name);
			} else {
				notCopied.add(new NotCopied(name, reason));
			}
		});
		return result;
	}

	private void otherRetentionPolicies(List<NotCopied> notCopied) throws IOException, InterruptedException {
		for (JsonNode row : retry(() -> source.query("SHOW RETENTION POLICIES ON " + identifier(DATABASE))).path(0).path(VALUES)) {
			String policy = row.path(0).asText();
			if (!RETENTION_POLICY.equals(policy) && !retry(() -> source.query("SELECT count(*) FROM " + identifier(policy) + "./.*/" + ALL_TIME)).isEmpty()) {
				notCopied.add(new NotCopied(policy, "retention policy other than " + RETENTION_POLICY));
			}
		}
	}

	private void transfer(Direction requested, Plan plan) throws IOException, InterruptedException {
		InfluxHttpClient origin = requested == Direction.COPY ? source : target;
		InfluxHttpClient destination = requested == Direction.COPY ? target : source;

		List<Item> frozen = freeze(origin, plan);
		synchronized (this) {
			items = frozen;
			state = State.RUNNING;
			copyStartedAt = settings.getClock().instant();
			lastProgressAt = copyStartedAt;
		}
		long total = frozen.stream().mapToLong(i -> i.total).sum();
		log.info("InfluxDB {} started: {} points in {} metrics", requested, total, frozen.size());

		int logged = 0;
		for (Item item : frozen) {
			synchronized (this) {
				state = State.RUNNING;
				current = item;
				item.state = MetricState.COPYING;
			}
			for (long start = item.first; start <= item.last; start += WINDOW_MILLIS) {
				long points = copyWindow(requested, origin, destination, plan, item, start);
				synchronized (this) {
					item.done += Math.min(points, item.total - item.done);
					lastProgressAt = settings.getClock().instant();
				}
				logged = logProgress(requested, logged);
			}
			synchronized (this) {
				state = State.VERIFYING;
				// Points that expired during the run can no longer be read
				item.done = item.total;
			}
			for (long start = item.first; start <= item.last; start += WINDOW_MILLIS) {
				long points = verifyOrCopyAgain(requested, origin, destination, plan, item, start);
				synchronized (this) {
					item.verified += Math.min(points, item.total - item.verified);
					lastProgressAt = settings.getClock().instant();
				}
				logged = logProgress(requested, logged);
			}
			synchronized (this) {
				item.verified = item.total;
				item.state = MetricState.VERIFIED;
			}
		}
		if (requested == Direction.REPAIR) {
			// Up to the newest point compared, in gateway time
			frozen.stream().mapToLong(i -> i.last).max().ifPresent(newest -> mirror.clearGap(Instant.ofEpochMilli(newest)));
		}
		rollback.invalidate();
		finish(State.DONE, null);
		log.info("InfluxDB {} finished: {} points verified, {} written", requested, total, run().pointsWritten());
	}

	// Bounds and totals are fixed at the start, so that readings arriving during the run cannot move the goal
	private List<Item> freeze(InfluxHttpClient origin, Plan plan) throws IOException, InterruptedException {
		List<Item> frozen = new ArrayList<>();
		for (String name : plan.measurements()) {
			Item item = new Item(name);
			Long first = edge(origin, name, "ASC");
			Long last = edge(origin, name, "DESC");
			if (first != null && last != null) {
				item.first = first;
				item.last = last;
				item.total = retry(() -> count(origin, name, item.first, item.last));
				frozen.add(item);
			}
		}
		return frozen;
	}

	private long verifyOrCopyAgain(Direction requested, InfluxHttpClient origin, InfluxHttpClient destination, Plan plan, Item item, long start)
			throws IOException, InterruptedException {
		long points = verifyWindow(requested, origin, destination, plan, item, start);
		if (points < 0) {
			copyWindow(requested, origin, destination, plan, item, start);
			points = verifyWindow(requested, origin, destination, plan, item, start);
		}
		if (points < 0) {
			throw new IOException("Verification of %s failed for the day starting %s".formatted(item.name, Instant.ofEpochMilli(start)));
		}
		return points;
	}

	// Logs every 10 percent, and returns the last tenth logged
	private int logProgress(Direction requested, int logged) {
		int tenth = run().percent() / 10;
		if (tenth > logged) {
			log.info("InfluxDB {}: {} percent", requested, tenth * 10);
		}
		return Math.max(tenth, logged);
	}

	// Returns the number of points the origin holds in the window
	private long copyWindow(Direction requested, InfluxHttpClient origin, InfluxHttpClient destination, Plan plan, Item item, long start)
			throws IOException, InterruptedException {
		long end = Math.min(start + WINDOW_MILLIS - 1, item.last);
		Map<Long, BigDecimal> wanted = retry(() -> read(origin, item.name, start, end));
		if (wanted.isEmpty()) {
			return 0;
		}
		Map<Long, BigDecimal> present = retry(() -> read(destination, item.name, start, end));
		long expired = expiredBefore(plan);
		List<String> lines = new ArrayList<>();
		wanted.forEach((time, value) -> {
			if (time >= expired && !matches(requested, present, time, value)) {
				lines.add(InfluxHttpClient.line(item.name, value, time));
			}
		});
		for (int i = 0; i < lines.size(); i += POINTS_PER_WRITE) {
			List<String> batch = lines.subList(i, Math.min(i + POINTS_PER_WRITE, lines.size()));
			retry(() -> {
				destination.write(String.join("\n", batch));
				return null;
			});
			synchronized (this) {
				pointsWritten += batch.size();
			}
		}
		return wanted.size();
	}

	// Returns the number of points the origin holds in the window, or -1 when the destination lacks one
	private long verifyWindow(Direction requested, InfluxHttpClient origin, InfluxHttpClient destination, Plan plan, Item item, long start)
			throws IOException, InterruptedException {
		long end = Math.min(start + WINDOW_MILLIS - 1, item.last);
		Map<Long, BigDecimal> wanted = retry(() -> read(origin, item.name, start, end));
		if (wanted.isEmpty()) {
			return 0;
		}
		Map<Long, BigDecimal> present = retry(() -> read(destination, item.name, start, end));
		long expired = expiredBefore(plan);
		boolean complete = wanted.entrySet().stream()
				.allMatch(point -> point.getKey() < expired || matches(requested, present, point.getKey(), point.getValue()));
		return complete ? wanted.size() : -1;
	}

	// COPY wants equal values.  REPAIR never changes a point the old server has.
	private boolean matches(Direction requested, Map<Long, BigDecimal> present, Long time, BigDecimal value) {
		BigDecimal existing = present.get(time);
		return existing != null && (requested == Direction.REPAIR || existing.compareTo(value) == 0);
	}

	private long expiredBefore(Plan plan) {
		Duration retention = plan.destinationRetention();
		return retention.isZero() ? Long.MIN_VALUE : settings.getClock().instant().minus(retention).plus(EXPIRY_MARGIN).toEpochMilli();
	}

	private Long edge(InfluxHttpClient server, String name, String order) throws IOException, InterruptedException {
		JsonNode row = retry(() -> server.query("SELECT \"value\" FROM " + from(name) + " ORDER BY time " + order + " LIMIT 1"))
				.path(0).path(VALUES).path(0);
		return row.isMissingNode() ? null : row.path(0).asLong();
	}

	private String between(long start, long end) {
		return " WHERE time >= " + start + "ms AND time <= " + end + "ms";
	}

	private long count(InfluxHttpClient server, String name, long start, long end) throws IOException {
		return server.query("SELECT count(\"value\") FROM " + from(name) + between(start, end)).path(0).path(VALUES).path(0).path(1).asLong(0);
	}

	// Fails when the server returns fewer points than it counted, for example because of a row limit
	private Map<Long, BigDecimal> read(InfluxHttpClient server, String name, long start, long end) throws IOException {
		long counted = count(server, name, start, end);
		Map<Long, BigDecimal> points = new LinkedHashMap<>();
		if (counted == 0) {
			return points;
		}
		server.query("SELECT \"value\" FROM " + from(name) + between(start, end)).path(0).path(VALUES).forEach(row -> {
			if (!Objects.requireNonNull(row.get(1)).isNull()) {
				points.put(row.get(0).asLong(), row.get(1).decimalValue());
			}
		});
		if (points.size() < counted) {
			throw new IOException("Read only %d of %d points of %s".formatted(points.size(), counted, name));
		}
		return points;
	}

	private <T> T retry(Request<T> request) throws IOException, InterruptedException {
		Duration backoff = settings.getRetryBackoff();
		for (int attempt = 0; ; attempt++) {
			try {
				return request.call();
			} catch (IOException e) {
				if (attempt == RETRIES) {
					throw e;
				}
				log.warn("InfluxDB request failed, will retry: {}", e.getMessage());
				Thread.sleep(backoff);
				backoff = backoff.multipliedBy(2);
			}
		}
	}
}
