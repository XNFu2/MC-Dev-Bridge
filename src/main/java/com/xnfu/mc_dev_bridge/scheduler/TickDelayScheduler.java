package com.xnfu.mc_dev_bridge.scheduler;

import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Cross-tick tasks for one server session. Lifecycle and tick events run on the server thread.
 * Requests may arrive from any thread. Never invoke a task or complete a future under the queue lock.
 */
public final class TickDelayScheduler {
    private final PriorityQueue<PendingTask<?>> scheduled = new PriorityQueue<>(
            Comparator.comparingLong(PendingTask::targetTick));
    private volatile long currentTick;
    private volatile long generation;
    private volatile boolean running;

    public void onServerStarted() {
        changeSession(true);
    }

    public void onServerStopped() {
        changeSession(false);
    }

    private void changeSession(boolean starting) {
        PendingTask<?>[] pending;
        long session;
        synchronized (scheduled) {
            running = false;
            session = ++generation;
            pending = scheduled.toArray(PendingTask<?>[]::new);
            scheduled.clear();
        }
        // Cancellation may synchronously run scenario/eval callbacks. Reject new tasks until they finish.
        for (PendingTask<?> task : pending) {
            task.future.completeExceptionally(unavailable());
        }
        if (starting) {
            synchronized (scheduled) {
                if (generation == session) {
                    currentTick = 0;
                    running = true;
                }
            }
        }
    }

    public long generation() {
        return generation;
    }

    public boolean isRunning() {
        return running;
    }

    public long getCurrentTick() {
        return currentTick;
    }

    public CompletableFuture<Long> waitTicks(int ticks) {
        return waitTicks(ticks, 0L);
    }

    /** A nonzero deadline is an absolute System.nanoTime value, independent of paused server ticks. */
    public CompletableFuture<Long> waitTicks(int ticks, long deadlineNanos) {
        return waitTicks(ticks, deadlineNanos, generation);
    }

    public CompletableFuture<Long> waitTicks(int ticks, long deadlineNanos, long expectedGeneration) {
        if (ticks <= 0) {
            synchronized (scheduled) {
                if (!running || generation != expectedGeneration) return CompletableFuture.failedFuture(unavailable());
                if (deadlineNanos != 0 && System.nanoTime() - deadlineNanos >= 0) {
                    return CompletableFuture.failedFuture(expired());
                }
                return CompletableFuture.completedFuture(currentTick);
            }
        }
        return schedule(ticks, deadlineNanos, expectedGeneration, this::getCurrentTick);
    }

    /** Even a zero-delay action runs on a subsequent server tick, never on the submitting thread. */
    public <T> CompletableFuture<T> runAfterTicks(int ticks, Callable<T> action) {
        return schedule(Math.max(1, ticks), 0L, generation, action);
    }

    private <T> CompletableFuture<T> schedule(int ticks, long deadline, long session, Callable<T> action) {
        synchronized (scheduled) {
            if (!running || session != generation) {
                return CompletableFuture.failedFuture(unavailable());
            }
            long remaining = deadline == 0 ? 0 : deadline - System.nanoTime();
            if (deadline != 0 && remaining <= 0) {
                return CompletableFuture.failedFuture(expired());
            }
            CompletableFuture<T> future = new CompletableFuture<>();
            PendingTask<T> task = new PendingTask<>(currentTick + ticks, deadline, action, future);
            scheduled.add(task);
            var timer = deadline == 0 ? null : Deadlines.EXECUTOR.schedule(() -> {
                if (remove(task)) {
                    // User continuations must not stall the shared deadline thread.
                    Thread.startVirtualThread(() -> future.completeExceptionally(expired()));
                }
            }, remaining, TimeUnit.NANOSECONDS);
            future.whenComplete((value, error) -> {
                if (timer != null) timer.cancel(false);
                if (future.isCancelled()) remove(task);
            });
            return future;
        }
    }

    private boolean remove(PendingTask<?> task) {
        synchronized (scheduled) {
            return scheduled.remove(task);
        }
    }

    int pendingCount() {
        synchronized (scheduled) {
            return scheduled.size();
        }
    }

    /** Called exclusively from ServerTickEvent.Post. */
    public void onServerTickPost() {
        long session;
        synchronized (scheduled) {
            if (!running) return;
            session = generation;
            currentTick++;
            if (scheduled.isEmpty() || scheduled.peek().targetTick() > currentTick) return;
        }
        while (true) {
            PendingTask<?> task;
            synchronized (scheduled) {
                if (!running || generation != session || scheduled.isEmpty()
                        || scheduled.peek().targetTick() > currentTick) {
                    return;
                }
                task = scheduled.remove();
            }
            task.execute();
        }
    }

    private static BridgeException unavailable() {
        return BridgeException.serverUnavailable("No active server or the server session has changed.");
    }

    private static BridgeException expired() {
        return BridgeException.timeout("Request expired while waiting for server ticks.");
    }

    private record PendingTask<T>(long targetTick, long deadline, Callable<T> action, CompletableFuture<T> future) {
        void execute() {
            if (future.isDone()) return;
            if (deadline != 0 && System.nanoTime() - deadline >= 0) {
                future.completeExceptionally(expired());
                return;
            }
            try {
                future.complete(action.call());
            } catch (Throwable error) {
                future.completeExceptionally(error);
            }
        }
    }

    /** Lazy, shared timer. Completed tick waits do not retain their closures until the request deadline. */
    private static final class Deadlines {
        private static final ScheduledThreadPoolExecutor EXECUTOR = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon(true).name("mc-dev-bridge-tick-deadlines").factory());

        static {
            EXECUTOR.setRemoveOnCancelPolicy(true);
        }
    }
}
