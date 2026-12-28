package com.xnfu.mc_dev_bridge.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

final class TickDelaySchedulerTest {
    private final TickDelayScheduler ticks = new TickDelayScheduler();

    private static void failsWith(String code, CompletableFuture<?> future) {
        ExecutionException failed = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertEquals(code, assertInstanceOf(BridgeException.class, failed.getCause()).getCode());
    }

    @Test
    void missingWorldRejectsWaitsAndActionsImmediately() {
        assertFalse(ticks.isRunning());
        failsWith("SERVER_UNAVAILABLE", ticks.waitTicks(1));
        failsWith("SERVER_UNAVAILABLE", ticks.waitTicks(0));
        failsWith("SERVER_UNAVAILABLE", ticks.runAfterTicks(0, () -> 1));
        assertEquals(0, ticks.pendingCount());
    }

    @Test
    void pausedWorldExpiresWithoutTicksAndReleasesQueue() {
        ticks.onServerStarted();
        failsWith("TIMEOUT", ticks.waitTicks(0, System.nanoTime() - 1));
        failsWith("TIMEOUT", ticks.waitTicks(1, System.nanoTime() - 1));
        var waiting = ticks.waitTicks(Integer.MAX_VALUE, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100));
        failsWith("TIMEOUT", waiting);
        assertEquals(0, ticks.pendingCount());
        assertEquals(0, ticks.getCurrentTick());
        assertTrue(ticks.isRunning());
    }

    @Test
    void stopAndRestartRejectCallbackSubmissionsAndStaleSessions() {
        ticks.onServerStarted();
        long first = ticks.generation();
        ticks.onServerTickPost();
        var old = ticks.waitTicks(1);
        var callback = old.handle((value, error) -> ticks.waitTicks(1));
        ticks.onServerStarted();
        assertTrue(ticks.isRunning());
        assertNotEquals(first, ticks.generation());
        assertEquals(0, ticks.getCurrentTick());
        failsWith("SERVER_UNAVAILABLE", old);
        failsWith("SERVER_UNAVAILABLE", callback.join());
        failsWith("SERVER_UNAVAILABLE", ticks.waitTicks(1, 0, first));

        long second = ticks.generation();
        var pending = ticks.runAfterTicks(1, () -> true);
        var retry = pending.handle((value, error) -> ticks.runAfterTicks(1, () -> false));
        ticks.onServerStopped();
        assertFalse(ticks.isRunning());
        assertNotEquals(second, ticks.generation());
        failsWith("SERVER_UNAVAILABLE", pending);
        failsWith("SERVER_UNAVAILABLE", retry.join());
        assertEquals(0, ticks.pendingCount());
    }

    @Test
    void cancellationsAreRemovedAndNestedActionsRunOnTheNextTick() {
        ticks.onServerStarted();
        assertEquals(0L, ticks.waitTicks(0).join());
        var again = new AtomicBoolean();
        var cancelled = ticks.runAfterTicks(1, () -> again.getAndSet(true));
        assertTrue(cancelled.cancel(false));
        assertEquals(0, ticks.pendingCount());
        var first = ticks.waitTicks(1, System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
        var second = first.thenCompose(tick -> ticks.runAfterTicks(0, ticks::getCurrentTick));
        assertEquals(1, ticks.pendingCount());
        ticks.onServerTickPost();
        assertEquals(1L, first.join());
        assertFalse(second.isDone());
        ticks.onServerTickPost();
        assertEquals(2L, second.join());
        assertFalse(again.get());
        assertEquals(0, ticks.pendingCount());
    }
}
