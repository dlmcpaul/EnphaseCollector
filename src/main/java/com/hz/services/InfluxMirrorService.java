package com.hz.services;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxMigrationEnabled;
import com.hz.models.events.MetricCollectionEvent;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Collectors;

import static com.hz.configuration.Profiles.INFLUXDB;

/**
 * Keeps writing every new reading to the old InfluxDB 1.8 server, so that going back to it stays possible.
 * The event thread only queues.  A thread of its own sends, so neither server can delay the other.
 */
@Service
@Profile(INFLUXDB)
@Conditional(InfluxMigrationEnabled.class)
@Lazy(false)
@Log4j2
public class InfluxMirrorService implements DisposableBean {

	private static final int READINGS_PER_WRITE = 100;
	private static final long LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

	// time comes from the gateway clock, queuedAt from this one
	private record Reading(Instant time, Instant queuedAt, String lines) {
	}

	public record Status(int queuedReadings, long droppedReadings, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant gapFrom, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant gapTo, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant oldestQueued, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant lastSuccessAt, String lastError) {
	}

	private final InfluxMigrationSettings settings;
	private final InfluxHttpClient source;
	private final int capacity;
	private final Deque<Reading> queue = new ArrayDeque<>();   // guards all the fields below
	private final Thread sender;
	private long dropped;
	private Instant gapFrom;
	private Instant gapTo;
	private Instant lastSuccessAt;
	private String lastError;
	private long lastLog = System.nanoTime() - LOG_INTERVAL_NANOS;
	private boolean closed;
	// Used by the sending thread only
	private Duration backoff;
	private int alone;   // readings still to be sent one at a time, after their batch was refused

	@Autowired
	public InfluxMirrorService(EnphaseCollectorProperties properties) {
		this(properties, new InfluxMigrationSettings());
	}

	public InfluxMirrorService(EnphaseCollectorProperties properties, InfluxMigrationSettings settings) {
		this.settings = settings;
		this.source = InfluxHttpClient.source(properties, settings, settings.getMirrorTimeout());
		// 25 hours of readings, and never less than at the default interval of 15 seconds
		this.capacity = settings.getQueueCapacity() > 0 ? settings.getQueueCapacity()
				: (int) Math.max(6000, Duration.ofHours(25).toMillis() / Math.max(1, properties.getRefreshSeconds()));
		this.backoff = settings.getRetryBackoff();
		// Not a virtual thread, as those can be held up by others that wait inside a lock
		this.sender = Thread.ofPlatform().daemon().name("influx-mirror").start(this::send);
	}

	// First of all listeners, so that a slow or failing output cannot hold it back
	@EventListener
	@Order(Ordered.HIGHEST_PRECEDENCE)
	public void metricListener(MetricCollectionEvent event) {
		try {
			Instant time = event.getCollectionTime().atZone(ZoneId.systemDefault()).toInstant();
			String lines = event.getMetrics().stream()
					.map(m -> InfluxHttpClient.line(m.getName(), m.getValue(), time.toEpochMilli()))
					.collect(Collectors.joining("\n"));
			if (lines.isEmpty()) {
				return;
			}
			synchronized (queue) {
				queue.addLast(new Reading(time, settings.getClock().instant(), lines));
				while (queue.size() > capacity) {
					recordGap(queue.removeFirst().time());
					dropped++;
				}
				queue.notifyAll();
			}
		} catch (Exception e) {
			log.error("Could not queue reading for the old InfluxDB server: {}", e.getMessage());
		}
	}

	public Status status() {
		synchronized (queue) {
			Reading oldest = queue.peekFirst();
			return new Status(queue.size(), dropped, gapFrom, gapTo, oldest == null ? null : oldest.time(), lastSuccessAt, lastError);
		}
	}

	// How long the oldest reading has been waiting
	Duration waiting() {
		synchronized (queue) {
			Reading oldest = queue.peekFirst();
			return oldest == null ? Duration.ZERO : Duration.between(oldest.queuedAt(), settings.getClock().instant());
		}
	}

	// A repair has compared every point up to this time
	void clearGap(Instant upTo) {
		synchronized (queue) {
			if (gapTo != null && !gapTo.isAfter(upTo)) {
				gapFrom = null;
				gapTo = null;
			}
		}
	}

	void awaitEmpty(Duration wait) throws InterruptedException {
		long deadline = System.nanoTime() + wait.toNanos();
		synchronized (queue) {
			while (!queue.isEmpty() && lastError == null) {
				long left = (deadline - System.nanoTime()) / 1_000_000;
				if (left <= 0) {
					return;
				}
				queue.wait(left);
			}
		}
	}

	// A restart for a rollback must not lose the last reading, so give the queue a moment to be sent
	@Override
	public void destroy() {
		try {
			awaitEmpty(settings.getDrainWait());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		synchronized (queue) {
			closed = true;
		}
		sender.interrupt();
	}

	private void recordGap(Instant time) {
		if (gapFrom == null || time.isBefore(gapFrom)) {
			gapFrom = time;
		}
		if (gapTo == null || time.isAfter(gapTo)) {
			gapTo = time;
		}
	}

	private void send() {
		try {
			List<Reading> batch = nextBatch(READINGS_PER_WRITE);
			while (!batch.isEmpty()) {
				send(batch);
				batch = nextBatch(alone > 0 ? 1 : READINGS_PER_WRITE);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void send(List<Reading> batch) throws InterruptedException {
		try {
			source.write(batch.stream().map(Reading::lines).collect(Collectors.joining("\n")));
			remove(batch);
			alone = Math.max(0, alone - batch.size());
			backoff = settings.getRetryBackoff();
		} catch (Exception e) {
			boolean refused = e instanceof InfluxHttpClient.InfluxException failure && failure.status == 400;
			if (refused && batch.size() > 1) {
				// Find the readings that are refused, so that only those are lost
				alone = batch.size();
				return;
			}
			failed(batch, e, refused);
			if (refused) {
				alone = Math.max(0, alone - 1);
				return;
			}
			Thread.sleep(backoff);
			backoff = backoff.multipliedBy(2);
			if (backoff.compareTo(settings.getMirrorMaxBackoff()) > 0) {
				backoff = settings.getMirrorMaxBackoff();
			}
		}
	}

	private List<Reading> nextBatch(int limit) throws InterruptedException {
		synchronized (queue) {
			while (queue.isEmpty() && !closed) {
				queue.wait();
			}
			List<Reading> batch = new ArrayList<>();
			if (!closed) {
				Iterator<Reading> readings = queue.iterator();
				while (readings.hasNext() && batch.size() < limit) {
					batch.add(readings.next());
				}
			}
			return batch;
		}
	}

	// The oldest may have been dropped while they were on their way
	private void remove(List<Reading> batch) {
		synchronized (queue) {
			for (Reading reading : batch) {
				if (queue.peekFirst() == reading) {
					queue.removeFirst();
				}
			}
			lastSuccessAt = settings.getClock().instant();
			lastError = null;
			queue.notifyAll();
		}
	}

	private void failed(List<Reading> batch, Exception e, boolean refused) {
		synchronized (queue) {
			lastError = e.getMessage();
			// Sending it again cannot help, and would hold back everything behind it
			if (refused) {
				batch.forEach(reading -> recordGap(reading.time()));
				dropped += batch.size();
				batch.forEach(queue::remove);
			}
			queue.notifyAll();
		}
		if (System.nanoTime() - lastLog >= LOG_INTERVAL_NANOS) {
			lastLog = System.nanoTime();
			log.error("Writing to the old InfluxDB server failed{}: {}", refused ? ", readings dropped" : ", will retry", e.getMessage());
		}
	}
}
