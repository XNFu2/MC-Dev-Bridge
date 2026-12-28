package com.xnfu.mc_dev_bridge.tool;

import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Per-call settings, monotonic deadline and cooperative cancellation across game thread handoffs. */
public record ToolContext(
        BridgeConfig.BridgeSettings settings,
        Path gameDir,
        DualSideScheduler scheduler,
        LogRingBufferAppender logBuffer,
        ToolRegistry registry,
        long startLogSeq,
        Long tickStart,
        Supplier<BridgeConfig.BridgeSettings> settingsSupplier,
        long deadlineNanos,
        AtomicBoolean cancelled,
        long serverGeneration,
        BooleanSupplier authorization
) {
    public ToolContext(BridgeConfig.BridgeSettings settings, Path gameDir, DualSideScheduler scheduler,
                       LogRingBufferAppender logBuffer, ToolRegistry registry, long startLogSeq, Long tickStart,
                       Supplier<BridgeConfig.BridgeSettings> settingsSupplier, long deadlineNanos,
                       AtomicBoolean cancelled, long serverGeneration) {
        this(settings, gameDir, scheduler, logBuffer, registry, startLogSeq, tickStart, settingsSupplier,
                deadlineNanos, cancelled, serverGeneration, () -> true);
    }

    public ToolContext(BridgeConfig.BridgeSettings settings, Path gameDir, DualSideScheduler scheduler,
                       LogRingBufferAppender logBuffer, ToolRegistry registry, long startLogSeq, Long tickStart) {
        this(settings, gameDir, scheduler, logBuffer, registry, startLogSeq, tickStart, () -> settings, 0L,
                new AtomicBoolean(), generation(scheduler));
    }

    static long generation(DualSideScheduler scheduler) {
        return scheduler == null ? 0L : scheduler.getTickDelayScheduler().generation();
    }

    public void checkServerSession() {
        checkActive();
        if (scheduler == null || !scheduler.getTickDelayScheduler().isRunning()
                || generation(scheduler) != serverGeneration) {
            throw BridgeException.serverUnavailable("No active server or the server session has changed.");
        }
    }

    public CompletableFuture<Long> waitTicks(int ticks) {
        checkServerSession();
        return scheduler.getTickDelayScheduler().waitTicks(ticks, deadlineNanos, serverGeneration);
    }

    public void checkServerWrite() {
        checkServerSession();
        checkWriteAllowed();
    }

    public BridgeConfig.BridgeSettings currentSettings() {
        var current = settingsSupplier.get();
        checkActive();
        return current;
    }

    public void checkActive() {
        if (!authorization.getAsBoolean()) {
            throw BridgeException.unauthorized("Authorization changed. Reconnect and verify state before retrying.");
        }
        if (cancelled.get() || (deadlineNanos != 0L && System.nanoTime() - deadlineNanos >= 0L)) {
            throw BridgeException.timeout("Request expired. Check the current state before retrying writes.");
        }
    }

    /** Call on the game thread immediately before a queued mutation. */
    public void checkWriteAllowed() {
        checkActive();
        var now = currentSettings();
        if (!now.enableBridge() || !now.enableWriteTools()) {
            throw BridgeException.toolDisabled("Write tools have been disabled.");
        }
    }
}
