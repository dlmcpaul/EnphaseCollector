package com.hz.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxMigrationEnabled;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static com.hz.configuration.Profiles.INFLUXDB;
import static com.hz.services.InfluxHttpClient.DATABASE;
import static com.hz.services.InfluxHttpClient.VALUES;
import static com.hz.services.InfluxHttpClient.identifier;

/**
 * Says whether going back to the old 1.8 server now would lose anything, judged from what that server holds.
 * READY is given only when every condition has been seen to hold.
 */
@Service
@Profile(INFLUXDB)
@Conditional(InfluxMigrationEnabled.class)
@Log4j2
public class InfluxRollbackService {

	private static final Duration COMPARED = Duration.ofDays(7);
	// Compared again every time, as the gateway clock is off by minutes and late writes happen
	private static final Duration RECHECKED = Duration.ofHours(3);
	// Readings this close to the end of the retention time are left out, as 'Copy missing readings back' leaves them out
	private static final Duration EXPIRY_MARGIN = Duration.ofHours(1);
	private static final long HOUR = Duration.ofHours(1).toMillis();
	private static final long DAY = Duration.ofDays(1).toMillis();
	private static final int HOURS_PER_READ = 24;
	private static final Duration STUCK = Duration.ofSeconds(30);
	// Reading times come from the gateway clock, which may be minutes ahead of or behind this one
	private static final Duration MINIMUM_RECENT = Duration.ofMinutes(10);
	private static final Duration AHEAD = Duration.ofDays(1);
	private static final String ALL_MEASUREMENTS = identifier(InfluxHttpClient.RETENTION_POLICY) + "./.*/";

	public enum Readiness { CHECKING, READY, NOT_READY }

	// The counts per metric of an hour on 2.x and on the old server
	private record Counts(Map<String, Long> expected, Map<String, Long> held) {
	}

	// from and to give the affected time range, when there is one
	public record Status(Readiness status, String reason, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant from, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant to, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant newestReading, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant checkedAt) {
	}

	private final InfluxMirrorService mirror;
	private final InfluxMigrationSettings settings;
	private final Duration recent;
	private final InfluxHttpClient source;
	// Comparing reads much more than the other requests, so it may take longer
	private final InfluxHttpClient compareSource;
	private final InfluxHttpClient compareTarget;
	// What earlier comparisons found, forgotten by a restart.  Guarded by verified.
	private final NavigableMap<Long, Counts> verified = new TreeMap<>();       // complete hours, by start
	private final NavigableMap<Long, Long> incomplete = new TreeMap<>();       // start and end of ranges
	private Instant comparedAt;
	private final Map<String, String> notCompared = new TreeMap<>();           // measurements a repair does not copy, with the reason
	private final AtomicReference<Status> last = new AtomicReference<>(new Status(Readiness.CHECKING, "Not checked yet", null, null, null, null));
	private volatile boolean stale = true;
	private Thread refresher;

	@Autowired
	public InfluxRollbackService(EnphaseCollectorProperties properties, InfluxMirrorService mirror) {
		this(properties, mirror, new InfluxMigrationSettings());
	}

	public InfluxRollbackService(EnphaseCollectorProperties properties, InfluxMirrorService mirror, InfluxMigrationSettings settings) {
		this.mirror = mirror;
		this.settings = settings;
		Duration intervals = Duration.ofMillis(3L * properties.getRefreshSeconds());
		this.recent = intervals.compareTo(MINIMUM_RECENT) > 0 ? intervals : MINIMUM_RECENT;
		this.source = InfluxHttpClient.source(properties, settings, settings.getMirrorTimeout());
		this.compareSource = InfluxHttpClient.source(properties, settings, settings.getCopyTimeout());
		this.compareTarget = InfluxHttpClient.target(properties, settings, settings.getCopyTimeout());
	}

	// Never blocks.  The check runs in the background, at most once per refresh time.
	public synchronized Status status() {
		Status cached = last.get();
		boolean old = stale || cached.checkedAt() == null
				|| !settings.getClock().instant().isBefore(cached.checkedAt().plus(settings.getRollbackRefresh()));
		if (old && (refresher == null || !refresher.isAlive())) {
			refresher = Thread.ofPlatform().daemon().name("influx-rollback").start(this::refresh);
		}
		if (cached.status() != Readiness.READY) {
			return cached;
		}
		// Nobody asked for a while, so much can have happened since
		if (settings.getClock().instant().isAfter(cached.checkedAt().plus(settings.getRollbackRefresh().multipliedBy(3)))) {
			return new Status(Readiness.CHECKING, "Checking again", null, null, cached.newestReading(), cached.checkedAt());
		}
		// Trouble seen by the mirror shows at once, without waiting for the next check
		InfluxMirrorService.Status queue = mirror.status();
		Status trouble = mirrorProblem(queue, cached.newestReading(), cached.checkedAt());
		boolean stuck = mirror.waiting().compareTo(STUCK) > 0;
		if (queue.gapFrom() != null || queue.lastError() != null || stuck) {
			return trouble;
		}
		return cached;
	}

	void invalidate() {
		stale = true;
		Status previous = last.get();
		if (previous.status() == Readiness.READY) {
			last.set(new Status(Readiness.CHECKING, "Checking again", null, null, previous.newestReading(), previous.checkedAt()));
		}
	}

	public synchronized Status refreshNow() {
		refresh();
		return last.get();
	}

	private void refresh() {
		stale = false;
		Instant now = settings.getClock().instant();
		try {
			synchronized (verified) {
				last.set(evaluate(now));
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			log.warn("InfluxDB rollback check failed: {}", e.getMessage());
			last.set(notReady(e.getMessage(), null, null, null, now));
		}
	}

	private Status evaluate(Instant now) throws IOException, InterruptedException {
		Instant newest;
		try {
			if (!source.serverVersion().startsWith("1.")) {
				return notReady("The old server is not InfluxDB 1.x", null, null, null, now);
			}
			if (!hasDatabase()) {
				return notReady("The old server has no database " + DATABASE + ", or the user may not read it", null, null, null, now);
			}
			newest = edge(source, "DESC");
		} catch (IOException e) {
			return notReady("The old server does not answer. " + e.getMessage(), null, null, null, now);
		}
		if (newest != null && newest.isAfter(now.plus(AHEAD))) {
			return clockWrong(newest, now);
		}
		if (newest == null || newest.isBefore(now.minus(recent))) {
			mirror.awaitEmpty(settings.getDrainWait());
			InfluxMirrorService.Status queue = mirror.status();
			return queue.queuedReadings() > 0 || queue.gapFrom() != null ? mirrorProblem(queue, newest, now)
					: notReady("The newest reading on the old server is not recent", newest, null, newest, now);
		}
		try {
			return compare(newest, now);
		} catch (IOException e) {
			// The message starts with the name of the server that failed
			String reason = e.getMessage().startsWith(InfluxHttpClient.TARGET_LABEL)
					? "Cannot compare with InfluxDB 2.x. If it is lost, restore the old settings now. " : "The old server does not answer. ";
			return notReady(reason + e.getMessage(), null, null, newest, now);
		}
	}

	private Status mirrorProblem(InfluxMirrorService.Status queue, Instant newest, Instant checked) {
		if (queue.gapFrom() != null) {
			return notReady("Readings were not written to the old server. Run 'Copy missing readings back'.", queue.gapFrom(), queue.gapTo(), newest, checked);
		}
		String why = queue.lastError() == null ? "" : " " + queue.lastError();
		return notReady(queue.queuedReadings() + " readings are still waiting to be written to the old server." + why,
				queue.oldestQueued(), null, newest, checked);
	}

	// The last days are compared by timestamps, what is older by daily counts when first checked after a start.
	// A range found incomplete stays compared until it is complete.
	private Status compare(Instant newest, Instant now) throws IOException, InterruptedException {
		findNotCompared();
		Instant newestOnTarget = edge(compareTarget, "DESC");
		if (newestOnTarget != null && newestOnTarget.isAfter(now.plus(AHEAD))) {
			return clockWrong(newest, now);
		}
		Duration retention = compareSource.retention();
		if (retention == null) {
			return notReady("The old server has no retention policy " + InfluxHttpClient.RETENTION_POLICY, null, null, newest, now);
		}
		// What the old server no longer keeps cannot be completed
		long kept = retention.isZero() ? 0 : now.minus(retention).plus(EXPIRY_MARGIN).toEpochMilli();
		// Reaches back to the last comparison, so that no time passes between two of them uncompared
		Instant since = comparedAt == null || comparedAt.isAfter(now) ? now : comparedAt;
		long recentStart = Math.max(kept, since.minus(COMPARED).truncatedTo(ChronoUnit.HOURS).toEpochMilli());
		long end = now.plus(AHEAD).toEpochMilli() + 1;

		NavigableMap<Long, Map<String, Long>> expected = counts(compareTarget, recentStart, end, HOUR);
		NavigableMap<Long, Map<String, Long>> held = counts(compareSource, recentStart, end, HOUR);
		long recheck = now.minus(RECHECKED).truncatedTo(ChronoUnit.HOURS).toEpochMilli();
		List<Long> unverified = expected.keySet().stream()
				.filter(hour -> hour >= recheck || !new Counts(expected.get(hour), held.getOrDefault(hour, Map.of())).equals(verified.get(hour)))
				.toList();
		verified.headMap(recentStart).clear();
		incomplete.tailMap(recentStart).keySet().removeIf(hour -> !expected.containsKey(hour));

		Set<String> metrics = new HashSet<>();
		for (List<Long> hours : consecutive(unverified)) {
			Status trouble = compareHours(hours, expected, held, metrics, newest, now);
			if (trouble != null) {
				return trouble;
			}
		}
		Status trouble = drain(newest, now);
		if (trouble != null) {
			return trouble;
		}

		compareIncomplete(kept, recentStart, metrics);
		if (comparedAt == null) {
			compareDays(kept, recentStart, metrics);
		}
		comparedAt = now;

		if (!incomplete.isEmpty()) {
			return notReady("The old server lacks readings of %d metrics. Run 'Copy missing readings back'.".formatted(metrics.size()),
					Instant.ofEpochMilli(incomplete.firstKey()), Instant.ofEpochMilli(Collections.max(incomplete.values())), newest, now);
		}
		return new Status(Readiness.READY, "The old server holds every reading of the last 7 days and as many per day before that. "
				+ "'Copy missing readings back' compares everything." + skipped(), null, null, newest, now);
	}

	private void findNotCompared() throws IOException {
		notCompared.clear();
		compareTarget.measurements().forEach((name, reason) -> {
			if (!reason.isEmpty()) {
				notCompared.put(name, reason);
			}
		});
	}

	// Splits the hours into runs without a gap, short enough to be read at once
	private List<List<Long>> consecutive(List<Long> hours) {
		List<List<Long>> runs = new ArrayList<>();
		List<Long> run = List.of();
		for (long hour : hours) {
			if (run.isEmpty() || run.size() == HOURS_PER_READ || hour != run.getLast() + HOUR) {
				run = new ArrayList<>();
				runs.add(run);
			}
			run.add(hour);
		}
		return runs;
	}

	// Compares consecutive hours by timestamps.  Returns what makes comparing pointless now, or null.
	private Status compareHours(List<Long> hours, Map<Long, Map<String, Long>> expected, Map<Long, Map<String, Long>> held, Set<String> metrics,
			Instant newest, Instant now) throws IOException, InterruptedException {
		long from = hours.getFirst();
		long to = hours.getLast() + HOUR;
		Map<String, NavigableSet<Long>> wanted = timestamps(compareTarget, from, to);
		Status trouble = drain(newest, now);
		if (trouble != null) {
			return trouble;
		}
		Map<String, NavigableSet<Long>> present = timestamps(compareSource, from, to);
		for (long hour : hours) {
			Set<String> lacking = lacking(wanted, present, expected.get(hour), hour, hour + HOUR);
			if (lacking.isEmpty()) {
				incomplete.remove(hour);
				verified.put(hour, new Counts(expected.get(hour), held.getOrDefault(hour, Map.of())));
			} else {
				metrics.addAll(lacking);
				incomplete.put(hour, hour + HOUR);
				verified.remove(hour);
			}
		}
		return null;
	}

	// Ranges found incomplete earlier that are no longer among the recent hours
	private void compareIncomplete(long kept, long recentStart, Set<String> metrics) throws IOException {
		for (Map.Entry<Long, Long> range : List.copyOf(incomplete.headMap(recentStart).entrySet())) {
			long from = Math.max(kept, range.getKey());
			long to = range.getValue();
			Set<String> lacking = from < to ? compareRange(from, to) : Set.of();
			if (lacking.isEmpty()) {
				incomplete.remove(range.getKey());
			} else {
				metrics.addAll(lacking);
			}
		}
	}

	// Everything older than the hours compared by timestamps
	private void compareDays(long kept, long before, Set<String> metrics) throws IOException {
		Instant oldest = edge(compareTarget, "ASC");
		if (oldest == null) {
			return;
		}
		long start = Math.max(kept, oldest.toEpochMilli());
		if (start >= before) {
			return;
		}
		NavigableMap<Long, Map<String, Long>> expected = counts(compareTarget, start, before, DAY);
		NavigableMap<Long, Map<String, Long>> actual = counts(compareSource, start, before, DAY);
		expected.forEach((day, byMetric) -> byMetric.forEach((metric, count) -> {
			if (actual.getOrDefault(day, Map.of()).getOrDefault(metric, 0L) < count) {
				metrics.add(metric);
				incomplete.put(Math.max(day, start), Math.min(day + DAY, before));
			}
		}));
	}

	// The metrics of which the old server lacks readings.  Counts first, as they are cheap.
	private Set<String> compareRange(long from, long to) throws IOException {
		Map<String, Long> expected = total(counts(compareTarget, from, to, DAY));
		Map<String, Long> actual = total(counts(compareSource, from, to, DAY));
		Set<String> fewer = expected.keySet().stream()
				.filter(metric -> actual.getOrDefault(metric, 0L) < expected.get(metric))
				.collect(Collectors.toSet());
		if (!fewer.isEmpty()) {
			return fewer;
		}
		return lacking(timestamps(compareTarget, from, to), timestamps(compareSource, from, to), expected, from, to);
	}

	private Map<String, Long> total(Map<Long, Map<String, Long>> counts) {
		Map<String, Long> result = new HashMap<>();
		counts.values().forEach(byMetric -> byMetric.forEach((metric, count) -> result.merge(metric, count, Long::sum)));
		return result;
	}

	// The metrics with a timestamp on 2.x that the old server does not have.  expected holds the counts on 2.x.
	private Set<String> lacking(Map<String, NavigableSet<Long>> wanted, Map<String, NavigableSet<Long>> present, Map<String, Long> expected,
			long from, long to) throws IOException {
		Set<String> result = new HashSet<>();
		for (Map.Entry<String, Long> metric : expected.entrySet()) {
			NavigableSet<Long> times = wanted.getOrDefault(metric.getKey(), Collections.emptyNavigableSet()).subSet(from, true, to, false);
			if (times.size() < metric.getValue()) {
				throw new IOException(InfluxHttpClient.TARGET_LABEL + ": read only %d of %d points".formatted(times.size(), metric.getValue()));
			}
			if (!present.getOrDefault(metric.getKey(), Collections.emptyNavigableSet()).containsAll(times)) {
				result.add(metric.getKey());
			}
		}
		return result;
	}

	// Whatever 2.x was just seen to hold was queued for the old server before, so it is there once the queue is empty
	private Status drain(Instant newest, Instant now) throws InterruptedException {
		mirror.awaitEmpty(settings.getDrainWait());
		InfluxMirrorService.Status queue = mirror.status();
		return queue.queuedReadings() > 0 || queue.gapFrom() != null ? mirrorProblem(queue, newest, now) : null;
	}

	private String skipped() {
		if (notCompared.isEmpty()) {
			return "";
		}
		String names = notCompared.entrySet().stream().limit(3).map(e -> e.getKey() + " (" + e.getValue() + ")").collect(Collectors.joining(", "));
		return " Not compared: " + names + (notCompared.size() > 3 ? " and " + (notCompared.size() - 3) + " more." : ".");
	}

	private Status clockWrong(Instant newest, Instant now) {
		return notReady("The newest reading is dated more than a day ahead of this server. Check the clock of the gateway and of this server.",
				null, null, newest, now);
	}

	private Status notReady(String reason, Instant from, Instant to, Instant newest, Instant checked) {
		return new Status(Readiness.NOT_READY, reason, from, to, newest, checked);
	}

	private boolean hasDatabase() throws IOException {
		for (JsonNode row : source.query("SHOW DATABASES").path(0).path(VALUES)) {
			if (DATABASE.equals(row.path(0).asText())) {
				return true;
			}
		}
		return false;
	}

	private Instant edge(InfluxHttpClient server, String order) throws IOException {
		Long edge = null;
		for (JsonNode series : server.query("SELECT \"value\" FROM " + ALL_MEASUREMENTS + " ORDER BY time " + order + " LIMIT 1")) {
			if (notCompared.containsKey(series.path("name").asText())) {
				continue;
			}
			long time = series.path(VALUES).path(0).path(0).asLong();
			if (edge == null || (order.equals("ASC") ? time < edge : time > edge)) {
				edge = time;
			}
		}
		return edge == null ? null : Instant.ofEpochMilli(edge);
	}

	private String between(long from, long to) {
		// Explicit, as InfluxQL otherwise ends a GROUP BY time() at now() and hides readings with later times
		return " WHERE time >= " + from + "ms AND time < " + to + "ms";
	}

	// Counts per metric, by the start of the hour or day
	private NavigableMap<Long, Map<String, Long>> counts(InfluxHttpClient server, long from, long to, long bucket) throws IOException {
		String query = "SELECT count(\"value\") FROM " + ALL_MEASUREMENTS + between(from, to) + " GROUP BY time(" + bucket + "ms) fill(none)";
		NavigableMap<Long, Map<String, Long>> counts = new TreeMap<>();
		server.query(query).forEach(series -> series.path(VALUES).forEach(row -> {
			if (row.path(1).asLong(0) > 0 && !notCompared.containsKey(series.path("name").asText())) {
				counts.computeIfAbsent(row.path(0).asLong(), start -> new HashMap<>())
						.merge(series.path("name").asText(), row.path(1).asLong(), Long::sum);
			}
		}));
		return counts;
	}

	private Map<String, NavigableSet<Long>> timestamps(InfluxHttpClient server, long from, long to) throws IOException {
		Map<String, NavigableSet<Long>> times = new HashMap<>();
		server.query("SELECT \"value\" FROM " + ALL_MEASUREMENTS + between(from, to)).forEach(series -> {
			NavigableSet<Long> metric = times.computeIfAbsent(series.path("name").asText(), name -> new TreeSet<>());
			series.path(VALUES).forEach(row -> metric.add(row.path(0).asLong()));
		});
		return times;
	}
}
