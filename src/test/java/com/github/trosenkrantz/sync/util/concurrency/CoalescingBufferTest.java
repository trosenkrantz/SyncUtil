package com.github.trosenkrantz.sync.util.concurrency;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CoalescingBufferTest {
    @Test
    void immediateSingleUpdate() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        assertEquals(0, buffer.size());
        buffer.put("a", "1");
        assertEquals(1, buffer.size());
        assertEquals(1, executor.tasks.size()); // scheduled once

        executor.runAll();
        assertEquals(1, batches.size());
        assertEquals(Collections.singletonMap("a", "1"), batches.get(0));
        assertEquals(0, buffer.size());
    }

    @Test
    void overwrittenBeforeDeliveryOnlyNewestObserved() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        buffer.put("a", "1");
        buffer.put("a", "2"); // overwrites not-yet-delivered
        assertEquals(1, executor.tasks.size()); // still one scheduled run

        executor.runAll();
        assertEquals(1, batches.size());
        assertEquals(Collections.singletonMap("a", "2"), batches.get(0)); // only newest
    }

    @Test
    void producerBulkAppliedAtomically() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        final Map<String, String> bulk = new HashMap<>();
        bulk.put("a", "1");
        bulk.put("b", "2");
        buffer.put("a", "0");
        buffer.putAll(bulk); // overwrites "a", adds "b", atomically
        assertEquals(1, executor.tasks.size());

        executor.runAll();
        assertEquals(1, batches.size());
        assertEquals(2, batches.get(0).size());
        assertEquals("1", batches.get(0).get("a"));
        assertEquals("2", batches.get(0).get("b"));
    }

    @Test
    void consumerBatchBoundariesIndependentOfProducerBulk() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        final Map<String, String> bulk = new HashMap<>();
        bulk.put("a", "1");
        bulk.put("b", "2");
        buffer.putAll(bulk);
        buffer.put("a", "3"); // merges + coalesces across producer calls into one consumer batch
        executor.runAll();

        assertEquals(1, batches.size());
        assertEquals("3", batches.get(0).get("a"));
        assertEquals("2", batches.get(0).get("b"));
    }

    @Test
    void maxBatchSizeSplitsOldestFirst() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add, 2);

        buffer.put("a", "1");
        buffer.put("b", "2");
        buffer.put("c", "3");
        executor.runAll();

        assertEquals(2, batches.size());
        assertEquals(Arrays.asList("a", "b"), new ArrayList<>(batches.get(0).keySet()));
        assertEquals(Collections.singletonList("c"), new ArrayList<>(batches.get(1).keySet()));
    }

    @Test
    void minimumIntervalDelaysNextConsumerCall() {
        final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        final List<Long> delays = new ArrayList<>();
        final Deque<Runnable> tasks = new ArrayDeque<>();
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            delays.add(invocation.getArgument(1));
            tasks.add(invocation.getArgument(0));
            return null;
        });

        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add, 10, Duration.ofSeconds(10));

        buffer.put("a", "1");
        assertEquals(1, tasks.size());
        assertEquals(Long.valueOf(0), delays.get(0)); // first call is immediate
        tasks.poll().run();
        assertEquals(1, batches.size());

        buffer.put("b", "2"); // right after a call -> must wait
        assertEquals(1, tasks.size()); // the previous task was polled; one new task is scheduled
        assertEquals(2, delays.size());
        assertTrue(delays.get(1) > 0 && delays.get(1) <= Duration.ofSeconds(10).toNanos());

        tasks.poll().run();
        assertEquals(2, batches.size());
    }

    @Test
    void shutdownCancelsScheduledDeliveryAndRejectsPuts() {
        final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        final ScheduledFuture<?> future = mock(ScheduledFuture.class);
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> future);

        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batch -> { }, 10, Duration.ofMillis(50));
        buffer.put("a", "1");
        buffer.shutdown();

        verify(future).cancel(false);
        assertThrows(IllegalStateException.class, () -> buffer.put("b", "2"));
    }

    @Test
    void serialisedEvenOnMultiThreadExecutor() throws InterruptedException {
        final ExecutorService executor = Executors.newFixedThreadPool(4); // NOT single-threaded on purpose
        try {
            final AtomicInteger concurrent = new AtomicInteger();
            final AtomicInteger maxConcurrent = new AtomicInteger();
            final CountDownLatch sentinel = new CountDownLatch(1);

            final CoalescingBuffer<String, Integer> buffer = new CoalescingBuffer<>(executor, batch -> {
                final int now = concurrent.incrementAndGet();
                maxConcurrent.accumulateAndGet(now, Math::max);
                try {
                    if (batch.containsKey("sentinel")) sentinel.countDown();
                } finally {
                    concurrent.decrementAndGet();
                }
            });

            for (int i = 0; i < 1000; i++) buffer.put("k" + (i % 10), i); // conflation: fewer deliveries is fine
            buffer.put("sentinel", 0);

            assertTrue(sentinel.await(5, TimeUnit.SECONDS));
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(1, maxConcurrent.get(), "consumer must never run concurrently with itself");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void producerDuringConsumerNotLost() throws InterruptedException {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final CountDownLatch inConsumer = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch second = new CountDownLatch(1);
            final List<Map<String, String>> batches = Collections.synchronizedList(new ArrayList<>());

            final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batch -> {
                batches.add(batch);
                if (batches.size() == 1) {
                    inConsumer.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    second.countDown();
                }
            });

            buffer.put("a", "1");
            assertTrue(inConsumer.await(5, TimeUnit.SECONDS));

            buffer.put("b", "x"); // added while consumer is blocked
            release.countDown();

            assertTrue(second.await(5, TimeUnit.SECONDS), "update during consumer must trigger next batch");
            assertEquals("x", lastValue(batches, "b"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void consumerExceptionPropagatesAndSchedulingContinues() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> ok = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batch -> {
            if (batch.containsKey("boom")) throw new RuntimeException("boom");
            ok.add(batch);
        });

        buffer.put("boom", "x");
        assertThrows(RuntimeException.class, executor::runAll);

        buffer.put("a", "1"); // still works after the consumer threw
        executor.runAll();
        assertEquals(Collections.singletonMap("a", "1"), ok.get(0));
    }

    @Test
    void nullIdRejected() {
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(Runnable::run, batch -> { });
        assertThrows(NullPointerException.class, () -> buffer.put(null, "x"));
    }

    private static String lastValue(final List<Map<String, String>> batches, final String key) {
        String value = null;
        for (final Map<String, String> batch : batches) {
            if (batch.containsKey(key)) value = batch.get(key);
        }
        return value;
    }

@Test
    void negativeMinIntervalRejected() {
        final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        assertThrows(IllegalArgumentException.class, () ->
                new CoalescingBuffer<>(executor, batch -> { }, 1, Duration.ofMillis(-1)));
    }

    @Test
    void invalidMaxBatchSizeRejected() {
        final ManualExecutor executor = new ManualExecutor();
        assertThrows(IllegalArgumentException.class, () -> new CoalescingBuffer<>(executor, batch -> { }, 0));
    }

    @Test
    void shutdownIsIdempotentAndFutureIsNullWhenNotScheduled() {
        final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        final ScheduledFuture<?> future = mock(ScheduledFuture.class);
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> future);

        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batch -> { }, 10, Duration.ofMillis(50));
        buffer.shutdown(); // no scheduled future -> cancel branch not taken
        buffer.shutdown(); // already shut down -> early return
        assertThrows(IllegalStateException.class, () -> buffer.putAll(Collections.singletonMap("a", "1")));
        verify(future, never()).cancel(false);
    }

    @Test
    void triggerReturnsEarlyWhenAlreadyScheduled() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);
        buffer.put("a", "1");
        assertEquals(1, executor.tasks.size());
        buffer.put("b", "2"); // pending not empty but already scheduled -> early return
        assertEquals(1, executor.tasks.size());
        executor.runAll();
        assertEquals(1, batches.size());
        assertEquals("2", batches.get(0).get("b"));
    }

    @Test
    void triggerReturnsEarlyWhenShutDownDuringQueuedDelivery() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        buffer.put("a", "1"); // queued in manual executor
        buffer.shutdown();    // cannot cancel a plain Executor task
        executor.runAll();    // drainAndDeliver runs, then trigger() sees shutdown

        assertEquals(1, batches.size());
        assertEquals(Collections.singletonMap("a", "1"), batches.get(0));
    }

    @Test
    void executorRejectionKeepsPendingAndRetries() {
        final AtomicBoolean reject = new AtomicBoolean(true);
        final List<Map<String, String>> batches = new ArrayList<>();
        final Executor executor = command -> {
            if (reject.get()) throw new java.util.concurrent.RejectedExecutionException("nope");
            command.run();
        };
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> buffer.put("a", "1"));
        assertEquals(1, buffer.size()); // kept

        reject.set(false);
        buffer.put("b", "2"); // retries
        assertEquals(1, batches.size());
        assertEquals("1", batches.get(0).get("a"));
        assertEquals("2", batches.get(0).get("b"));
        assertEquals(0, buffer.size());
    }

    @Test
    void generationGuardSkipsStaleFuture() throws Exception {
        final CountDownLatch scheduleCalled = new CountDownLatch(1);
        final CountDownLatch allowScheduleReturn = new CountDownLatch(1);
        final ScheduledFuture<?> future = mock(ScheduledFuture.class);

        final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            scheduleCalled.countDown();
            allowScheduleReturn.await(5, TimeUnit.SECONDS);
            return future;
        });

        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batch -> { }, 10, Duration.ZERO);

        final Thread thread = new Thread(() -> buffer.put("a", "1"));
        thread.start();
        assertTrue(scheduleCalled.await(5, TimeUnit.SECONDS));

        // While trigger() is blocked after schedule() returned value is not yet stored,
        // simulate a faster next generation and a shutdown that sets+clears the future.
        final java.lang.reflect.Field generationField = CoalescingBuffer.class.getDeclaredField("triggerGeneration");
        generationField.setAccessible(true);
        final java.lang.reflect.Field futureField = CoalescingBuffer.class.getDeclaredField("future");
        futureField.setAccessible(true);
        final java.lang.reflect.Field shutdownField = CoalescingBuffer.class.getDeclaredField("shutdown");
        shutdownField.setAccessible(true);
        synchronized (buffer) {
            generationField.setLong(buffer, generationField.getLong(buffer) + 1);
            futureField.set(buffer, null);
            shutdownField.setBoolean(buffer, true); // also prevents later trigger side effects
        }

        allowScheduleReturn.countDown();
        thread.join(5000);

        // stale future must not have been stored
        synchronized (buffer) {
            assertEquals(null, futureField.get(buffer));
        }
        verify(future, never()).cancel(false);
    }

    @Test
    void drainSkipsEmptyBatchWhenItemsRemoved() throws Exception {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        buffer.put("a", "1");
        final Runnable task = executor.tasks.poll();

        // Clear pending under lock so drainAndDeliver sees an empty batch.
        final java.lang.reflect.Field pendingField = CoalescingBuffer.class.getDeclaredField("pending");
        pendingField.setAccessible(true);
        synchronized (buffer) {
            ((Map<?, ?>) pendingField.get(buffer)).clear();
        }

        task.run();
        assertTrue(batches.isEmpty());
        assertEquals(0, buffer.size());
    }
}
