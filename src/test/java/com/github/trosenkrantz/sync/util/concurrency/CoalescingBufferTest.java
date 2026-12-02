package com.github.trosenkrantz.sync.util.concurrency;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CoalescingBufferTest {

    /** Collects tasks; runs them manually. */
    private static final class ManualExecutor implements Executor {
        final Queue<Runnable> tasks = new ArrayDeque<>();
        @Override public void execute(final Runnable command) { tasks.add(command); }
        void runAll() { Runnable r; while ((r = tasks.poll()) != null) r.run(); }
    }

    @Test
    void immediateSingleUpdate() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        buffer.put("a", "1");
        assertEquals(1, executor.tasks.size()); // scheduled once

        executor.runAll();
        assertEquals(1, batches.size());
        assertEquals(Collections.singletonMap("a", "1"), batches.get(0));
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
    void serializedEvenOnMultiThreadExecutor() throws InterruptedException {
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

    private static String lastValue(final List<Map<String, String>> batches, final String key) {
        String value = null;
        for (final Map<String, String> b : batches) { if (b.containsKey(key)) value = b.get(key); }
        return value;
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
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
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
    void consumerExceptionDoesNotBreakScheduling() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> ok = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();

        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batch -> {
            if (batch.containsKey("boom")) throw new RuntimeException("boom");
            ok.add(batch);
        });
        buffer.setErrorHandler(errors::add);

        buffer.put("boom", "x");
        executor.runAll();
        buffer.put("a", "1"); // still works after consumer threw
        executor.runAll();

        assertEquals(1, errors.size());
        assertEquals("boom", errors.get(0).getMessage());
        assertEquals(Collections.singletonMap("a", "1"), ok.get(0));
    }

    @Test
    void closeFlushesPendingAndRejectsPuts() {
        final ManualExecutor executor = new ManualExecutor();
        final List<Map<String, String>> batches = new ArrayList<>();
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(executor, batches::add);

        buffer.put("a", "1");
        buffer.close();
        executor.runAll();

        assertEquals(Collections.singletonMap("a", "1"), batches.get(0));
        assertTrue(buffer.isClosed());
        assertThrows(IllegalStateException.class, () -> buffer.put("b", "2"));
    }

    @Test
    void nullIdRejected() {
        final CoalescingBuffer<String, String> buffer = new CoalescingBuffer<>(r -> r.run(), b -> { });
        assertThrows(NullPointerException.class, () -> buffer.put(null, "x"));
    }
}
