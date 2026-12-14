package com.github.trosenkrantz.sync.util.concurrency;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;

/**
 * Collects tasks and runs them manually.
 */
final class ManualExecutor implements Executor {
    final Queue<Runnable> tasks = new ArrayDeque<>();

    @Override
    public void execute(final Runnable command) {
        tasks.add(command);
    }

    void runAll() {
        Runnable runnable;
        while ((runnable = tasks.poll()) != null) {
            runnable.run();
        }
    }
}
