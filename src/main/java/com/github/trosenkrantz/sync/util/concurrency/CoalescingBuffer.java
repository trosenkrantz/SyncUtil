package com.github.trosenkrantz.sync.util.concurrency;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * A coalescing (latest-wins) buffer of updates keyed by ID, with serialized push delivery.
 * <p>
 * Producers call {@link #put(Object, Object)} / {@link #putAll(Map)} and never block on the consumer.
 * If an update for an ID is already pending, it is overwritten; the consumer only ever sees the newest value,
 * and a value overwritten before delivery is never observed.
 * <p>
 * Push delivery guarantees, per consumer:
 * <ul>
 *   <li><b>Serialized:</b> at most one {@code consumer.accept(...)} runs at a time; never concurrent.</li>
 *   <li><b>No lost updates:</b> updates added while the consumer is running are delivered in a later batch.</li>
 *   <li><b>No duplicates:</b> already-delivered content is not re-fired; (a genuinely newer value for a key
 *       put during consumer execution may appear in the next batch).</li>
 * </ul>
 * Each delivered batch is an independent snapshot ({@link LinkedHashMap}, FIFO by first-seen key, caller-owned).
 * Consumer {@link RuntimeException}s are caught, routed to {@link #setErrorHandler(Consumer)}, and do not
 * break scheduling; the batch is not re-queued. Producer batches ({@link #putAll(Map)}) are applied atomically,
 * but consumer batch boundaries are independent of producer bulk boundaries.
 * <p>
 * Delivery runs on the supplied {@link Executor}; the caller owns its lifecycle. If it rejects a task,
 * pending updates are kept and a later {@link #put}/{@link #putAll}/{@link #close} retries scheduling.
 * Slow consumers naturally produce larger, more coalesced batches. This class does not throttle.
 */
public final class CoalescingBuffer<ID, T> {

    private final Executor executor;
    private final Consumer<Map<ID, T>> consumer;
    private final Object lock = new Object();
    private final LinkedHashMap<ID, T> pending = new LinkedHashMap<>();

    private Consumer<Throwable> errorHandler = ignored -> { };

    private boolean scheduled = false;
    private boolean closed = false;

    /**
     * Constructs this.
     * @param executor executor to run consumer callbacks on (caller-owned; never shut down by this class)
     * @param consumer receives each coalesced batch; must be safe to call on executor threads
     */
    public CoalescingBuffer(final Executor executor, final Consumer<Map<ID, T>> consumer) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.consumer = Objects.requireNonNull(consumer, "consumer");
    }

    /**
     * Sets a handler for {@link RuntimeException}s thrown by the consumer. Default: no-op. Handler failures are suppressed.
     * @param errorHandler error handler
     */
    public void setErrorHandler(final Consumer<Throwable> errorHandler) {
        synchronized (lock) { this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler"); }
    }

    /**
     * Adds or overwrites an update for {@code id}; schedules delivery. Producer never blocks on the consumer.
     * @param id update key (non-null)
     * @param value newest value for {@code id} (nullable)
     * @throws IllegalStateException if {@link #close()} has been called
     */
    public void put(final ID id, final T value) {
        Objects.requireNonNull(id, "id");
        synchronized (lock) {
            ensureOpen();
            pending.put(id, value);
        }
        trigger();
    }

    /**
     * Adds or overwrites updates for many keys atomically; schedules delivery once.
     * Consumer batch boundaries are independent of this bulk boundary.
     * @param updates updates to apply (keys non-null)
     * @throws IllegalStateException if {@link #close()} has been called
     */
    public void putAll(final Map<? extends ID, ? extends T> updates) {
        Objects.requireNonNull(updates, "updates");
        synchronized (lock) {
            ensureOpen();
            for (final Map.Entry<? extends ID, ? extends T> e : updates.entrySet()) {
                Objects.requireNonNull(e.getKey(), "id");
            }
            pending.putAll(updates);
        }
        trigger();
    }

    /**
     * Stops accepting updates and delivers anything still pending. Does not shut down the executor.
     */
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
        }
        trigger();
    }

    /** Returns true if {@link #close()} has been called. */
    public boolean isClosed() { synchronized (lock) { return closed; } }

    /** Returns number of distinct keys currently pending (not yet delivered). */
    public int size() { synchronized (lock) { return pending.size(); } }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("CoalescingBuffer is closed");
    }

    private void trigger() {
        synchronized (lock) {
            if (scheduled || pending.isEmpty()) return;
            scheduled = true;
        }
        try {
            executor.execute(this::drainAndDeliver);
        } catch (final RejectedExecutionException e) {
            synchronized (lock) { scheduled = false; } // keep pending; retry on next put/putAll/close
            throw e;
        }
    }

    private void drainAndDeliver() {
        final Map<ID, T> batch = new LinkedHashMap<>();
        synchronized (lock) {
            batch.putAll(pending);
            pending.clear();
        }
        try {
            if (!batch.isEmpty()) consumer.accept(batch);
        } catch (final RuntimeException e) {
            notifyError(e);
        } finally {
            synchronized (lock) { scheduled = false; }
        }
        trigger(); // anything added while consumer ran -> next serialized batch
    }

    private void notifyError(final RuntimeException e) {
        final Consumer<Throwable> handler;
        synchronized (lock) { handler = errorHandler; }
        try {
            handler.accept(e);
        } catch (final RuntimeException handlerFailure) {
            e.addSuppressed(handlerFailure); // never let handler break scheduling
        }
    }
}
