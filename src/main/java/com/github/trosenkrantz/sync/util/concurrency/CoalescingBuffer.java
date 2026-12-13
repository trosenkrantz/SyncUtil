package com.github.trosenkrantz.sync.util.concurrency;

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A coalescing (latest-wins) buffer of updates keyed by ID, with serialised push delivery.
 * <p>
 * Producers call {@link #put(Object, Object)} or {@link #putAll(Map)} and never block on the consumer.
 * If an update for an ID is already pending, it is overwritten.
 * The consumer only ever sees the newest value, and a value overwritten before delivery is never observed.
 * <p>
 * Push delivery guarantees, per consumer:
 * <ul>
 *   <li><b>Serialised:</b> at most one {@code consumer.accept(...)} call runs at a time; calls never overlap.
 *       Work that the consumer itself dispatches elsewhere is outside this guarantee.</li>
 *   <li><b>No lost updates:</b> updates added while the consumer is running are delivered in a later batch.</li>
 *   <li><b>No duplicates:</b> already-delivered content is not re-fired.
 *       A genuinely newer value for a key put during consumer execution may appear in the next batch.</li>
 * </ul>
 * Each delivered batch is an independent snapshot owned by the consumer.
 * The snapshot is iterated in FIFO order by first-seen key, so that {@code maxBatchSize} splits a backlog oldest-first.
 * Producer bulk ({@link #putAll(Map)}) is applied atomically.
 * Consumer batch boundaries are independent of producer bulk boundaries.
 * <p>
 * Consumer {@link RuntimeException}s propagate to the executor; wrap the consumer code to handle them.
 * Scheduling continues after such an exception.
 * <p>
 * Delivery runs on the supplied executor.
 * The executor is supplied and owned by the caller and is never shut down by this class.
 * Slow consumers naturally produce larger, more coalesced batches.
 * {@code maxBatchSize} bounds the consumer batch.
 * An optional minimum interval between consumer calls throttles the consumer.
 */
public class CoalescingBuffer<ID, T> {
    private final Executor executor;
    private final ScheduledExecutorService scheduler;
    private final long minIntervalNanos;
    private final int maxBatchSize;
    private final Consumer<Map<ID, T>> consumer;
    private final LinkedHashMap<ID, T> pending = new LinkedHashMap<>();

    private boolean scheduled = false;
    private long lastConsumerStartNanos;

    /**
     * Constructs this without a minimum interval, delivering all pending updates in one batch.
     * @param executor executor to run consumer callbacks on; never shut down by this class
     * @param consumer receives each coalesced batch
     */
    public CoalescingBuffer(final Executor executor, final Consumer<Map<ID, T>> consumer) {
        this(executor, consumer, Integer.MAX_VALUE);
    }

    /**
     * Constructs this without a minimum interval.
     * @param executor executor to run consumer callbacks on; never shut down by this class
     * @param consumer receives each coalesced batch
     * @param maxBatchSize maximum number of keys per consumer batch
     */
    public CoalescingBuffer(final Executor executor, final Consumer<Map<ID, T>> consumer, final int maxBatchSize) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.consumer = Objects.requireNonNull(consumer, "consumer");
        this.maxBatchSize = requirePositive(maxBatchSize, "maxBatchSize");
        this.scheduler = null;
        this.minIntervalNanos = 0;
        this.lastConsumerStartNanos = System.nanoTime();
    }

    /**
     * Constructs this with a minimum interval between consumer calls.
     * @param executor scheduled executor to run consumer callbacks on; never shut down by this class
     * @param consumer receives each coalesced batch
     * @param maxBatchSize maximum number of keys per consumer batch
     * @param minInterval minimum interval between starts of consumer calls; zero means no minimum
     */
    public CoalescingBuffer(final ScheduledExecutorService executor, final Consumer<Map<ID, T>> consumer, final int maxBatchSize, final Duration minInterval) {
        Objects.requireNonNull(minInterval, "minInterval");
        if (minInterval.isNegative()) throw new IllegalArgumentException("minInterval must not be negative, but was " + minInterval + ".");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.consumer = Objects.requireNonNull(consumer, "consumer");
        this.maxBatchSize = requirePositive(maxBatchSize, "maxBatchSize");
        this.scheduler = executor;
        this.minIntervalNanos = minInterval.toNanos();
        this.lastConsumerStartNanos = System.nanoTime() - this.minIntervalNanos;
    }

    /**
     * Adds or overwrites an update for {@code id} and schedules delivery.
     * @param id update key (non-null)
     * @param value newest value for {@code id} (nullable)
     */
    public void put(final ID id, final T value) {
        Objects.requireNonNull(id, "id");
        synchronized (this) {
            pending.put(id, value);
        }
        trigger();
    }

    /**
     * Adds or overwrites updates for many keys atomically and schedules delivery.
     * @param updates updates to apply (keys non-null)
     */
    public void putAll(final Map<? extends ID, ? extends T> updates) {
        Objects.requireNonNull(updates, "updates");
        for (final Map.Entry<? extends ID, ? extends T> entry : updates.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "id");
        }
        synchronized (this) {
            pending.putAll(updates);
        }
        trigger();
    }

    /** Returns number of distinct keys currently pending (not yet delivered). */
    public int size() {
        synchronized (this) {
            return pending.size();
        }
    }

    private static int requirePositive(final int value, final String name) {
        if (value < 1) throw new IllegalArgumentException(name + " must be positive, but was " + value + ".");
        return value;
    }

    @SuppressWarnings("FutureReturnValueIgnored") // the returned future is not needed; delivery is best-effort
    private void trigger() {
        final long delayMillis;
        synchronized (this) {
            if (scheduled || pending.isEmpty()) return;
            scheduled = true;
            delayMillis = computeDelayMillis();
        }
        try {
            if (scheduler != null) {
                scheduler.schedule(this::drainAndDeliver, delayMillis, TimeUnit.MILLISECONDS);
            } else {
                executor.execute(this::drainAndDeliver);
            }
        } catch (final RejectedExecutionException e) {
            synchronized (this) {
                scheduled = false; // keep pending; retry on next put/putAll
            }
            throw e;
        }
    }

    private long computeDelayMillis() {
        if (minIntervalNanos <= 0) return 0;
        final long remainingNanos = minIntervalNanos - (System.nanoTime() - lastConsumerStartNanos);
        if (remainingNanos <= 0) return 0;
        return (remainingNanos + 999_999L) / 1_000_000L;
    }

    private void drainAndDeliver() {
        final Map<ID, T> batch = new LinkedHashMap<>();
        synchronized (this) {
            lastConsumerStartNanos = System.nanoTime();
            final Iterator<Map.Entry<ID, T>> iterator = pending.entrySet().iterator();
            while (iterator.hasNext() && batch.size() < maxBatchSize) {
                final Map.Entry<ID, T> entry = iterator.next();
                batch.put(entry.getKey(), entry.getValue());
                iterator.remove();
            }
        }
        try {
            if (!batch.isEmpty()) {
                consumer.accept(batch);
            }
        } finally {
            synchronized (this) {
                scheduled = false;
            }
            trigger(); // remainder and anything added while the consumer ran -> next serialised batch
        }
    }
}
