package com.hz;

import com.hz.InfluxServers.Proxy;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxDBConfig;
import com.hz.configuration.InfluxDBSetup;
import com.hz.metrics.Metric;
import com.hz.models.events.MetricCollectionEvent;
import com.hz.services.InfluxMigrationService;
import com.hz.services.InfluxMigrationService.State;
import com.hz.services.InfluxMigrationSettings;
import com.hz.services.InfluxMirrorService;
import com.hz.services.InfluxRollbackService;
import com.hz.services.InfluxRollbackService.Readiness;
import com.hz.services.InfluxService;
import org.influxdb.InfluxDB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.hz.InfluxServers.PASSWORD;
import static com.hz.InfluxServers.TOKEN;
import static com.hz.InfluxServers.V207;
import static com.hz.InfluxServers.V210;
import static org.assertj.core.api.Assertions.assertThat;

// Acceptance tests B1 to B6, B8 and B10 to B14 for the migration from 1.8 to 2.x
@ExtendWith(OutputCaptureExtension.class)
class InfluxMigrationTest {

	private static final String PRODUCTION = Metric.METRIC_PRODUCTION_CURRENT;
	private static final String CONSUMPTION = Metric.METRIC_CONSUMPTION_CURRENT;
	private static final String PANEL = Metric.METRIC_PANEL_NAME_PREFIX + "121200000001";
	private static final long HOUR = Duration.ofHours(1).toMillis();
	private static final long DAY = Duration.ofDays(1).toMillis();

	private final List<AutoCloseable> open = new ArrayList<>();

	@AfterEach
	void close() throws Exception {
		for (AutoCloseable resource : open.reversed()) {
			resource.close();
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void b1b2b8CopiesEverythingOnceAndLeavesTheSourceAlone(String version) throws Exception {
		Rig rig = new Rig(version);
		int seeded = seed();
		var before = InfluxServers.points(InfluxServers.v18());
		String catalogue = InfluxServers.catalogue();

		rig.migrate();

		assertThat(rig.target()).isEqualTo(before);
		assertThat(rig.migration.run().pointsWritten()).isEqualTo(seeded);
		assertThat(rig.migration.run().pointsTotal()).isEqualTo(seeded);
		assertThat(rig.migration.run().percent()).isEqualTo(100);
		assertThat(rig.migration.run().metricsDone()).isEqualTo(3);

		rig.migrate();

		assertThat(rig.migration.run().pointsWritten()).isZero();
		assertThat(rig.migration.run().pointsDone()).isEqualTo(seeded);
		assertThat(InfluxServers.points(InfluxServers.v18())).isEqualTo(before);
		assertThat(InfluxServers.catalogue()).isEqualTo(catalogue);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void b3b14TargetStoppingMidCopyFailsAndStartResumes(String version, CapturedOutput output) throws Exception {
		Rig rig = new Rig(version);
		int seeded = seed();
		AtomicInteger writes = new AtomicInteger();
		rig.targetProxy.beforeWrite(() -> {
			if (writes.incrementAndGet() == 3) {
				rig.targetProxy.mode(Proxy.Mode.DOWN);
			}
		});

		rig.migration.start();
		rig.awaitEnd();

		assertThat(rig.migration.run().state()).isEqualTo(State.FAILED);
		assertThat(rig.migration.run().error()).contains("InfluxDB 2.x");
		assertThat(rig.migration.run().metrics()).anyMatch(m -> m.status() == InfluxMigrationService.MetricState.FAILED);

		rig.targetProxy.mode(Proxy.Mode.PASS);
		rig.migrate();

		assertThat(rig.target()).isEqualTo(InfluxServers.points(InfluxServers.v18()));
		// Points already there count as done, not as written
		assertThat(rig.migration.run().pointsDone()).isEqualTo(seeded);
		assertThat(rig.migration.run().pointsWritten()).isPositive().isLessThan(seeded);
		assertThat(output).doesNotContain(PASSWORD, TOKEN);
	}

	@Test
	void b4EqualCountsDoNotSkipAWindow() throws Exception {
		Rig rig = new Rig(V207);
		long start = hourStart() - 5 * HOUR;
		InfluxServers.write18(line(PRODUCTION, "1.5", start), line(PRODUCTION, "2.5", start + 1000), line(PRODUCTION, "3.5", start + 2000));
		assertThat(rig.setup.ensureReady()).isTrue();
		// same count within the same bounds: one equal, one with another value, one at another time
		InfluxServers.write(InfluxServers.v2(V207), "autogen",
				line(PRODUCTION, "1.5", start), line(PRODUCTION, "9.0", start + 1000), line(PRODUCTION, "3.5", start + 1500));

		rig.migrate();

		assertThat(rig.target().get(PRODUCTION)).containsAllEntriesOf(InfluxServers.points(InfluxServers.v18()).get(PRODUCTION)).hasSize(4);
		assertThat(rig.migration.run().pointsWritten()).isEqualTo(2);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void b5ShorterTargetRetentionBlocksStart(String version) throws Exception {
		Rig rig = new Rig(version);
		seed();
		InfluxServers.createTargetBucket(version, "short-lived", Duration.ofDays(30).toSeconds());

		rig.migration.start();
		rig.awaitEnd();

		assertThat(rig.migration.run().state()).isEqualTo(State.FAILED);
		assertThat(rig.migration.checkResult().ok()).isFalse();
		assertThat(rig.migration.checkResult().targetRetentionDays()).isEqualTo(30);
		assertThat(rig.migration.run().error()).contains("Raise the retention", "short-lived", "365");
		assertThat(rig.target()).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void b6OddNamesAreCopiedAndTheRestIsListed(String version) throws Exception {
		Rig rig = new Rig(version);
		long time = hourStart() - HOUR;
		// line protocol of: a b,c"d'e\f, g\h and a name with a backslash before a comma, which 1.8 itself cannot query
		InfluxServers.write18(line("a\\ b\\,c\"d'e\\f", "1.25", time), line("g\\h", "2.25", time), line("x\\\\,y", "4", time), line("<b>markup</b>", "3", time),
				"tagged,site=roof value=1 " + time, "texts value=\"x\" " + time);
		InfluxServers.command("CREATE RETENTION POLICY extra ON solardb DURATION INF REPLICATION 1");
		InfluxServers.write(InfluxServers.v18(), "extra", line("elsewhere", "1", time));
		var source = InfluxServers.points(InfluxServers.v18());
		assertThat(source.keySet()).contains("a b,c\"d'e\\f", "g\\h");

		rig.migrate();

		var target = rig.target();
		assertThat(target.keySet()).containsExactlyInAnyOrder("a b,c\"d'e\\f", "g\\h", "<b>markup</b>");
		target.forEach((name, values) -> assertThat(values).isEqualTo(source.get(name)));
		assertThat(rig.migration.checkResult().notCopied()).extracting(InfluxMigrationService.NotCopied::name)
				.contains("tagged", "texts", "extra", "x,y");
	}

	enum Moment { AFTER_DONE, MID_COPY, TARGET_STOPPED }

	@ParameterizedTest
	@EnumSource(Moment.class)
	void b10RollbackLosesNothing(Moment moment) throws Exception {
		Rig rig = new Rig(V207);
		seed();
		var history = InfluxServers.points(InfluxServers.v18()).get(PRODUCTION);
		Map<Long, BigDecimal> published = new TreeMap<>(history);

		App before = rig.oldApp();
		published.putAll(before.collect(11));
		App switched = rig.newApp();
		published.putAll(switched.collect(12));
		if (moment == Moment.MID_COPY) {
			AtomicInteger writes = new AtomicInteger();
			rig.targetProxy.beforeWrite(() -> {
				if (writes.incrementAndGet() == 2) {
					// the restart happens while the copy is stuck on the server
					sleep(1000);
				}
			});
			rig.migration.start();
			await(() -> writes.get() >= 2);
		} else {
			rig.migrate();
		}
		if (moment == Moment.TARGET_STOPPED) {
			rig.targetProxy.mode(Proxy.Mode.DOWN);
		}
		published.putAll(switched.collect(13));
		rig.awaitQueueEmpty();
		rig.migration.destroy();
		rig.mirror.destroy();

		published.putAll(rig.oldApp().collect(14));

		await(() -> InfluxServers.points(InfluxServers.v18()).get(PRODUCTION).size() == published.size());
		assertThat(InfluxServers.points(InfluxServers.v18()).get(PRODUCTION)).isEqualTo(published);
	}

	@Test
	void b11BlackholedOldServerDelaysNothingAndTheQueueDrains() throws Exception {
		Rig rig = new Rig(V207);
		App app = rig.newApp();
		app.collect(1);
		rig.awaitQueueEmpty();
		rig.sourceProxy.mode(Proxy.Mode.BLACKHOLE);

		long started = System.nanoTime();
		app.collect(2);
		app.collect(3);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(800));

		await(() -> rig.target().get(PRODUCTION).size() == 3);
		InfluxRollbackService.Status status = rig.rollback.refreshNow();
		assertThat(status.status()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.reason()).contains("does not answer");

		rig.sourceProxy.mode(Proxy.Mode.PASS);
		rig.awaitQueueEmpty();
		assertThat(InfluxServers.points(InfluxServers.v18())).isEqualTo(rig.target());
		InfluxRollbackService.Status ready = rig.rollback.refreshNow();
		assertThat(ready.status()).isEqualTo(Readiness.READY);
		// only the last 7 days are compared, and the text says so
		assertThat(ready.reason()).contains("last 7 days", "'Copy missing readings back' compares everything");
	}

	@Test
	void b11FullQueueDropsTheOldestAndRecordsTheGap() throws Exception {
		Rig rig = new Rig(V207, 2);
		App app = rig.newApp();
		app.collect(1);
		rig.awaitQueueEmpty();
		rig.sourceProxy.mode(Proxy.Mode.DOWN);
		Map<Long, BigDecimal> lost = app.collect(2);
		app.collect(3);
		app.collect(4);
		app.collect(5);
		rig.sourceProxy.mode(Proxy.Mode.PASS);
		rig.awaitQueueEmpty();

		assertThat(rig.mirror.status().droppedReadings()).isPositive();
		InfluxRollbackService.Status status = rig.rollback.refreshNow();
		assertThat(status.status()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.from()).isEqualTo(Instant.ofEpochMilli(lost.keySet().iterator().next()));
		assertThat(status.to()).isNotNull();
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void b12LostReadingsAreFoundAndRepairedWithoutChangingAny(String version) throws Exception {
		Rig rig = new Rig(version);
		seed();
		rig.migrate();
		App app = rig.newApp();
		app.collect(1);
		rig.awaitQueueEmpty();
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);

		// a restart while the old server is down loses the queue
		rig.sourceProxy.mode(Proxy.Mode.DOWN);
		Map<Long, BigDecimal> lost = app.collect(2);
		lost.putAll(app.collect(3));
		rig.restart();
		rig.sourceProxy.mode(Proxy.Mode.PASS);
		rig.newApp().collect(4);
		rig.awaitQueueEmpty();
		// a point both sides hold with different values must stay as it is on the old server
		Map.Entry<Long, BigDecimal> kept = InfluxServers.points(InfluxServers.v18()).get(CONSUMPTION).entrySet().iterator().next();
		InfluxServers.write18(line(CONSUMPTION, "-77", kept.getKey()));

		InfluxRollbackService.Status status = rig.rollback.refreshNow();
		assertThat(status.status()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.from()).isBeforeOrEqualTo(Instant.ofEpochMilli(lost.keySet().iterator().next()));
		assertThat(status.to()).isAfter(Instant.ofEpochMilli(lost.keySet().iterator().next()));

		rig.migration.repair();
		rig.awaitEnd();

		assertThat(rig.migration.run().state()).as(rig.migration.run().error()).isEqualTo(State.DONE);
		assertThat(rig.migration.run().direction()).isEqualTo(InfluxMigrationService.Direction.REPAIR);
		assertThat(InfluxServers.points(InfluxServers.v18()).get(PRODUCTION)).containsAllEntriesOf(lost);
		assertThat(InfluxServers.points(InfluxServers.v18()).get(CONSUMPTION).get(kept.getKey())).isEqualByComparingTo("-77");
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);
	}

	@Test
	void b13MigratingAgainAfterARollbackCompletesTheTarget() throws Exception {
		Rig rig = new Rig(V210);
		seed();
		rig.migrate();
		rig.newApp().collect(1);
		rig.awaitQueueEmpty();
		rig.oldApp().collect(2);
		rig.restart();

		rig.migrate();

		assertThat(rig.target()).isEqualTo(InfluxServers.points(InfluxServers.v18()));
	}

	@Test
	void b14ReadingsArrivingDuringTheRunDoNotMoveTheGoal() throws Exception {
		Rig rig = new Rig(V207);
		int seeded = seed();
		List<InfluxMigrationService.Run> seen = new ArrayList<>();
		AtomicInteger writes = new AtomicInteger();
		rig.targetProxy.beforeWrite(() -> {
			long later = System.currentTimeMillis() + writes.incrementAndGet() * 1000L;
			InfluxServers.write18(line(PRODUCTION, "5", later), line(CONSUMPTION, "5", later), line(PANEL, "5", later));
			seen.add(rig.migration.run());
		});

		rig.migrate();
		seen.add(rig.migration.run());

		assertThat(seen).extracting(InfluxMigrationService.Run::percent).isSorted().allMatch(p -> p <= 100);
		assertThat(seen).extracting(InfluxMigrationService.Run::pointsDone).isSorted().allMatch(d -> d <= seeded);
		assertThat(seen.subList(0, seen.size() - 1)).allMatch(r -> r.pointsTotal() == seeded);
		assertThat(rig.target().values().stream().mapToInt(Map::size).sum()).isEqualTo(seeded);
	}

	@ParameterizedTest
	@ValueSource(strings = {V207, V210})
	void readingsAheadOfTheServerClockAreCopiedMirroredAndReady(String version) throws Exception {
		Rig rig = new Rig(version);
		seed();
		Duration ahead = Duration.ofSeconds(60);
		long future = System.currentTimeMillis() + ahead.toMillis();
		InfluxServers.write18(line(PRODUCTION, "7", future));

		rig.migrate();
		assertThat(rig.target().get(PRODUCTION)).containsKey(future);

		App app = rig.newApp();
		Map<Long, BigDecimal> live = app.collect(8, ahead);
		rig.awaitQueueEmpty();
		assertThat(InfluxServers.points(InfluxServers.v18()).get(PRODUCTION)).containsAllEntriesOf(live);
		InfluxRollbackService.Status status = rig.rollback.refreshNow();
		assertThat(status.status()).as(status.reason()).isEqualTo(Readiness.READY);
		assertThat(status.newestReading()).isAfter(Instant.now());

		// a reading dated in the future that only 2.x holds is still noticed, and repaired
		long missing = System.currentTimeMillis() + ahead.toMillis() * 2;
		InfluxServers.write(InfluxServers.v2(version), "autogen", line(PRODUCTION, "9", missing));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.NOT_READY);
		rig.migration.repair();
		rig.awaitEnd();
		assertThat(InfluxServers.points(InfluxServers.v18()).get(PRODUCTION)).containsKey(missing);
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);
	}

	@Test
	void aHoleOlderThanSevenDaysIsFoundAfterARestart() throws Exception {
		Rig rig = new Rig(V210);
		assertThat(rig.setup.ensureReady()).isTrue();
		long old = System.currentTimeMillis() - 30 * DAY;
		long now = System.currentTimeMillis() - 60_000;
		both(V210, line(PRODUCTION, "1", now));
		write2(V210, line(PRODUCTION, "1", old));
		rig.restart();

		InfluxRollbackService.Status status = rig.rollback.refreshNow();

		assertThat(status.status()).as(status.reason()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.from()).isBeforeOrEqualTo(Instant.ofEpochMilli(old));
		assertThat(status.to()).isAfter(Instant.ofEpochMilli(old));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.NOT_READY);
		InfluxServers.write18(line(PRODUCTION, "1", old));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);
	}

	@Test
	void anIncompleteRangeStaysComparedUntilItIsComplete() throws Exception {
		Rig rig = new Rig(V207);
		assertThat(rig.setup.ensureReady()).isTrue();
		long now = System.currentTimeMillis() - 60_000;
		long hole = now - 6 * DAY;
		both(V207, line(PRODUCTION, "1", now));
		// equal counts for the day, so only comparing the range again can find it
		InfluxServers.write18(line(PRODUCTION, "1", hole + 1));
		write2(V207, line(PRODUCTION, "1", hole));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.NOT_READY);

		rig.settings.setClock(Clock.offset(Clock.systemUTC(), Duration.ofDays(3)));
		both(V207, line(PRODUCTION, "1", now + 3 * DAY));
		InfluxRollbackService.Status status = rig.rollback.refreshNow();

		assertThat(status.status()).as(status.reason()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.from()).isBeforeOrEqualTo(Instant.ofEpochMilli(hole));
		InfluxServers.write18(line(PRODUCTION, "1", hole));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);
	}

	@Test
	void equalHourlyCountsWithOtherTimestampsAreNotReady() throws Exception {
		Rig rig = new Rig(V207);
		assertThat(rig.setup.ensureReady()).isTrue();
		long hour = hourStart() - 10 * HOUR;
		both(V207, line(PRODUCTION, "1", System.currentTimeMillis() - 60_000));
		InfluxServers.write18(line(PRODUCTION, "1", hour + 1000), line(PRODUCTION, "1", hour + 3000));
		write2(V207, line(PRODUCTION, "1", hour + 1000), line(PRODUCTION, "1", hour + 2000));

		InfluxRollbackService.Status status = rig.rollback.refreshNow();

		assertThat(status.status()).as(status.reason()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.from()).isEqualTo(Instant.ofEpochMilli(hour));
		assertThat(status.to()).isEqualTo(Instant.ofEpochMilli(hour + HOUR));
	}

	@Test
	void verifiedHoursAreComparedAgainWhenRecentOrChanged() throws Exception {
		Rig rig = new Rig(V207);
		assertThat(rig.setup.ensureReady()).isTrue();
		long recent = System.currentTimeMillis() - 60_000;
		long earlier = hourStart() - 10 * HOUR;
		both(V207, line(PRODUCTION, "1", recent), line(PRODUCTION, "1", earlier));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);

		// same counts as before, one reading now at another time
		InfluxServers.command("DELETE FROM \"" + PRODUCTION + "\" WHERE time = " + recent + "ms");
		InfluxServers.write18(line(PRODUCTION, "1", recent + 1));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.NOT_READY);
		InfluxServers.write18(line(PRODUCTION, "1", recent));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);

		// a late write into an hour verified before
		write2(V207, line(PRODUCTION, "1", earlier + 5));
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.NOT_READY);
	}

	@Test
	void readingsDatedDaysAheadAreNotReadyBecauseOfTheClock() throws Exception {
		Rig rig = new Rig(V207);
		assertThat(rig.setup.ensureReady()).isTrue();
		long now = System.currentTimeMillis() - 60_000;
		both(V207, line(PRODUCTION, "1", now));
		// only 2.x holds this one
		write2(V207, line(PRODUCTION, "1", now + 2 * DAY));
		InfluxRollbackService.Status status = rig.rollback.refreshNow();
		assertThat(status.status()).as(status.reason()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.reason()).contains("clock");

		InfluxServers.write18(line(PRODUCTION, "1", now + 2 * DAY));
		status = rig.rollback.refreshNow();
		assertThat(status.status()).as(status.reason()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.reason()).contains("clock");
	}

	@Test
	void dataOfOtherToolsDoesNotKeepItNotReady() throws Exception {
		Rig rig = new Rig(V210);
		long time = System.currentTimeMillis() - 60_000;
		InfluxServers.write18(line(PRODUCTION, "1.5", time));
		assertThat(rig.setup.ensureReady()).isTrue();
		// two series at the same time, and nothing of it on the old server
		InfluxServers.write(InfluxServers.v2(V210), "autogen", line(PRODUCTION, "1.5", time), line(PRODUCTION, "2.5", time - 1000),
				"weather,site=a value=5 " + time, "weather,site=b value=6 " + time);

		InfluxRollbackService.Status status = rig.rollback.refreshNow();
		assertThat(status.status()).isEqualTo(Readiness.NOT_READY);
		assertThat(status.reason()).contains("lacks readings of 1 metrics");

		rig.migration.repair();
		rig.awaitEnd();
		status = rig.rollback.refreshNow();
		assertThat(status.status()).isEqualTo(Readiness.READY);
		assertThat(status.reason()).contains("Not compared: weather (has tags)");
	}

	@Test
	void anOldAnswerIsNotShownAsReady() throws Exception {
		Rig rig = new Rig(V207);
		long time = System.currentTimeMillis() - 60_000;
		InfluxServers.write18(line(PRODUCTION, "1.5", time));
		assertThat(rig.setup.ensureReady()).isTrue();
		assertThat(rig.rollback.refreshNow().status()).isEqualTo(Readiness.READY);
		assertThat(rig.rollback.status().status()).isEqualTo(Readiness.READY);

		rig.settings.setClock(java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofDays(3)));

		assertThat(rig.rollback.status().status()).isEqualTo(Readiness.CHECKING);
	}

	@Test
	void percentAndTimeLeftCountTheVerification() throws Exception {
		Rig rig = new Rig(V207);
		long end = hourStart() - HOUR;
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < 6 * 24; i++) {
			lines.add(line(PRODUCTION, "1", end - i * HOUR));
		}
		InfluxServers.write18(lines.toArray(String[]::new));
		// the service reads the clock after every window, which is where the progress is sampled
		List<InfluxMigrationService.Run> seen = new CopyOnWriteArrayList<>();
		AtomicBoolean sampling = new AtomicBoolean();
		rig.settings.setClock(new Clock() {
			@Override
			public ZoneId getZone() {
				return ZoneOffset.UTC;
			}

			@Override
			public Clock withZone(ZoneId zone) {
				return this;
			}

			@Override
			public Instant instant() {
				if (rig.migration != null && Thread.currentThread().getName().equals("influx-migration") && sampling.compareAndSet(false, true)) {
					sleep(300);
					seen.add(rig.migration.run());
					sampling.set(false);
				}
				return Instant.now();
			}
		});

		rig.migrate();
		seen.add(rig.migration.run());

		assertThat(seen).extracting(InfluxMigrationService.Run::percent).isSorted();
		assertThat(seen).allMatch(r -> r.percent() < 100 || r.state() == State.DONE);
		assertThat(seen.getLast().percent()).isEqualTo(100);
		List<InfluxMigrationService.Run> verifying = seen.stream().filter(r -> r.state() == State.VERIFYING).toList();
		assertThat(verifying).isNotEmpty().allMatch(r -> r.pointsDone() == r.pointsTotal());
		assertThat(verifying.getFirst().percent()).isBetween(50, 70);
		assertThat(verifying.getFirst().estimatedSecondsLeft()).isPositive();
		assertThat(verifying.getLast().percent()).isGreaterThan(verifying.getFirst().percent());
	}

	@Test
	void aRefusedReadingDoesNotTakeItsBatchWithIt() throws Exception {
		Rig rig = new Rig(V207);
		long start = System.currentTimeMillis() - 60_000;
		InfluxServers.write18("bad value=\"text\" " + start);
		rig.sourceProxy.mode(Proxy.Mode.DOWN);
		for (int i = 1; i <= 10; i++) {
			List<Metric> metrics = new ArrayList<>(List.of(new Metric(PRODUCTION, BigDecimal.ONE)));
			if (i == 5) {
				metrics.add(new Metric("bad", BigDecimal.ONE));
			}
			rig.mirror.metricListener(new MetricCollectionEvent(this, LocalDateTime.ofInstant(Instant.ofEpochMilli(start + i), ZoneId.systemDefault()), metrics));
		}
		rig.sourceProxy.mode(Proxy.Mode.PASS);
		rig.awaitQueueEmpty();

		assertThat(InfluxServers.points(InfluxServers.v18()).get(PRODUCTION)).hasSize(10);
		assertThat(rig.mirror.status().droppedReadings()).isEqualTo(1);
		assertThat(rig.mirror.status().gapFrom()).isEqualTo(Instant.ofEpochMilli(start + 5));
		assertThat(rig.mirror.status().gapTo()).isEqualTo(Instant.ofEpochMilli(start + 5));
	}

	private static void write2(String version, String... lines) {
		InfluxServers.write(InfluxServers.v2(version), "autogen", lines);
	}

	private static void both(String version, String... lines) {
		InfluxServers.write18(lines);
		write2(version, lines);
	}

	@Test
	void stoppingSendsTheQueuedReadingFirst() throws Exception {
		Rig rig = new Rig(V207);
		rig.sourceProxy.beforeWrite(() -> sleep(200));
		rig.mirror.metricListener(reading());

		rig.mirror.destroy();

		assertThat(rig.mirror.status().queuedReadings()).isZero();
		await(() -> InfluxServers.points(InfluxServers.v18()).containsKey(PRODUCTION));
	}

	@ParameterizedTest
	@EnumSource(value = Proxy.Mode.class, names = {"DOWN", "BLACKHOLE"})
	void stoppingIsPromptWhenTheOldServerIsDown(Proxy.Mode mode) {
		Rig rig = new Rig(V207);
		rig.sourceProxy.mode(mode);
		rig.mirror.metricListener(reading());

		long started = System.nanoTime();
		rig.mirror.destroy();

		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(900));
	}

	private MetricCollectionEvent reading() {
		return new MetricCollectionEvent(this, LocalDateTime.now(), List.of(new Metric(PRODUCTION, BigDecimal.ONE)));
	}

	// Three metrics, every 30 minutes for three days, ending an hour ago
	private static int seed() {
		long end = hourStart() - HOUR;
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < 144; i++) {
			long time = end - i * HOUR / 2;
			lines.add(line(PRODUCTION, BigDecimal.valueOf(i * 1.1f).toString(), time));
			lines.add(line(CONSUMPTION, BigDecimal.valueOf(i * 0.3f).toString(), time + 1));
			lines.add(line(PANEL, Integer.toString(i), time + 2));
		}
		InfluxServers.write18(lines.toArray(String[]::new));
		return lines.size();
	}

	private static long hourStart() {
		return Instant.now().truncatedTo(ChronoUnit.HOURS).toEpochMilli();
	}

	private static String line(String escapedName, String value, long time) {
		return escapedName + " value=" + value + " " + time;
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static void await(BooleanSupplier condition) {
		long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
		while (!condition.getAsBoolean()) {
			assertThat(System.nanoTime()).as("timed out").isLessThan(deadline);
			sleep(20);
		}
	}

	// The application's own InfluxDB output, on whichever server its settings point to
	private static final class App {
		private final InfluxDB database;
		private final InfluxService service;
		private final InfluxMirrorService mirror;

		App(InfluxDB database, InfluxDBSetup setup, InfluxMirrorService mirror) {
			this.database = database;
			this.service = new InfluxService(database, setup);
			this.mirror = mirror;
		}

		// Returns what was published for the production metric
		Map<Long, BigDecimal> collect(int value) {
			return collect(value, Duration.ZERO);
		}

		// ahead is how far the gateway clock is ahead
		Map<Long, BigDecimal> collect(int value, Duration ahead) {
			sleep(2);
			LocalDateTime now = LocalDateTime.now().plus(ahead).truncatedTo(ChronoUnit.MILLIS);
			BigDecimal reading = BigDecimal.valueOf(value);
			MetricCollectionEvent event = new MetricCollectionEvent(this, now, List.of(new Metric(PRODUCTION, reading), new Metric(CONSUMPTION, reading)));
			if (mirror != null) {
				mirror.metricListener(event);
			}
			service.metricListener(event);
			database.flush();
			return new TreeMap<>(Map.of(now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), reading));
		}
	}

	// The migration as the application wires it, with both servers behind proxies
	private final class Rig {
		private final String version;
		private final Proxy sourceProxy;
		private final Proxy targetProxy;
		private final EnphaseCollectorProperties properties;
		private final InfluxMigrationSettings settings = new InfluxMigrationSettings();
		private final InfluxDBSetup setup;
		private InfluxMirrorService mirror;
		private InfluxRollbackService rollback;
		private InfluxMigrationService migration;

		Rig(String version) {
			this(version, 0);
		}

		Rig(String version, int queueCapacity) {
			this.version = version;
			InfluxServers.emptySource();
			InfluxServers.emptyTarget(version);
			sourceProxy = new Proxy(InfluxServers.v18());
			targetProxy = new Proxy(InfluxServers.v2(version));
			open.add(sourceProxy);
			open.add(targetProxy);
			properties = InfluxServers.properties(sourceProxy.port, targetProxy.port);
			settings.setQueueCapacity(queueCapacity);
			settings.setConnectTimeout(Duration.ofSeconds(1));
			settings.setMirrorTimeout(Duration.ofSeconds(1));
			settings.setCopyTimeout(Duration.ofSeconds(5));
			settings.setRetryBackoff(Duration.ofMillis(10));
			settings.setMirrorMaxBackoff(Duration.ofMillis(50));
			settings.setDrainWait(Duration.ofMillis(500));
			setup = new InfluxDBSetup(properties);
			restart();
		}

		void restart() {
			if (mirror != null) {
				mirror.destroy();
			}
			mirror = new InfluxMirrorService(properties, settings);
			rollback = new InfluxRollbackService(properties, mirror, settings);
			migration = new InfluxMigrationService(properties, setup, mirror, rollback, settings);
			open.add(mirror::destroy);
			open.add(migration::destroy);
		}

		App newApp() {
			InfluxDB database = new InfluxDBConfig(properties).destinationInfluxDB(setup);
			open.add(database::close);
			return new App(database, setup, mirror);
		}

		App oldApp() {
			EnphaseCollectorProperties old = InfluxServers.oldProperties(InfluxServers.v18().getFirstMappedPort());
			InfluxDBSetup noSetup = new InfluxDBSetup(old);
			InfluxDB database = new InfluxDBConfig(old).destinationInfluxDB(noSetup);
			open.add(database::close);
			return new App(database, noSetup, null);
		}

		Map<String, Map<Long, BigDecimal>> target() {
			return InfluxServers.points(InfluxServers.v2(version));
		}

		void migrate() throws IOException {
			assertThat(migration.start()).isTrue();
			awaitEnd();
			assertThat(migration.run().state()).as(migration.run().error()).isEqualTo(State.DONE);
		}

		void awaitEnd() {
			await(() -> migration.run().finishedAt() != null);
		}

		void awaitQueueEmpty() {
			await(() -> mirror.status().queuedReadings() == 0);
		}
	}
}
