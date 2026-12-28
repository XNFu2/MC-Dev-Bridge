package com.xnfu.mc_dev_bridge.tool;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.logging.LogRedactor;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Shared permissions, admission, deadlines and diagnostics for REST and MCP. */
public final class ToolExecutor {
    private static final int MAX_TIMEOUT_MS = 300_000;
    private static final int MAX_CAPTURED_LOGS_PER_CALL = 50;
    private final ToolRegistry registry;
    private final DualSideScheduler scheduler;
    private final LogRingBufferAppender logBuffer;
    private final Path gameDir;
    private final Supplier<BridgeConfig.BridgeSettings> settingsSupplier;
    private final AtomicInteger inFlight = new AtomicInteger();

    public ToolExecutor(ToolRegistry registry, DualSideScheduler scheduler, LogRingBufferAppender logBuffer,
                        Path gameDir, Supplier<BridgeConfig.BridgeSettings> settingsSupplier) {
        this.registry = registry;
        this.scheduler = scheduler;
        this.logBuffer = logBuffer;
        this.gameDir = gameDir;
        this.settingsSupplier = settingsSupplier;
    }

    public static boolean isToolEnabled(BridgeTool tool, BridgeConfig.BridgeSettings settings) {
        return disabledBy(tool, settings) == null;
    }

    private static String disabledBy(BridgeTool tool, BridgeConfig.BridgeSettings settings) {
        if (!settings.enableBridge()) return "enableBridge";
        if (tool.accessLevel() == ToolAccessLevel.WRITE && !settings.enableWriteTools()) return "enableWriteTools";
        if (tool.accessLevel() == ToolAccessLevel.EVAL && !settings.enableEval()) return "enableEval";
        return switch (tool.canonicalName()) {
            case "command.run" -> settings.security().enableCommandTool() ? null : "security.enableCommandTool";
            case "client.screenshot", "client.capture_views" ->
                    settings.security().enableScreenshots() ? null : "security.enableScreenshots";
            default -> null;
        };
    }

    public static void checkPermission(BridgeTool tool, BridgeConfig.BridgeSettings settings) {
        String option = disabledBy(tool, settings);
        if (option != null) {
            throw BridgeException.toolDisabled("Tool '" + tool.canonicalName() + "' requires " + option + "=true.");
        }
    }

    private static int timeoutField(JsonObject args, String field, int fallback) {
        if (!args.has(field) || args.get(field).isJsonNull()) return fallback;
        try {
            if (args.get(field).isJsonPrimitive()) {
                long value = Long.parseLong(args.get(field).getAsString());
                if (value > 0) return (int) Math.min(value, MAX_TIMEOUT_MS);
            }
        } catch (NumberFormatException ignored) {
            // An invalid timeout must not silently schedule a write with a different budget.
        }
        throw BridgeException.invalidArgument(field + " must be a positive integer in milliseconds.");
    }

    static int timeoutMs(String tool, JsonObject args, int configuredMs, Integer overrideMs) {
        int budget = overrideMs != null && overrideMs > 0 ? overrideMs : timeoutField(args, "timeoutMs", configuredMs);
        int defaultWait = switch (tool) {
            case "client.join_world" -> 90_000;
            case "client.leave_world" -> 30_000;
            case "client.wait" -> 10_000;
            case "client.capture_views" -> 60_000;
            default -> 0;
        };
        int wait = timeoutField(args, "waitTimeoutMs", defaultWait);
        if (wait > 0) {
            if (tool.equals("client.join_world") || tool.equals("client.leave_world")) wait = Math.max(5_000, wait);
            budget = Math.max(budget, wait + 5000);
        }
        return Math.min(MAX_TIMEOUT_MS, Math.max(1, budget));
    }

    public ToolExecutionEnvelope executeBlocking(String requested, JsonObject args, Integer timeoutOverrideMs) {
        return executeBlocking(requested, args, timeoutOverrideMs, () -> true);
    }

    public ToolExecutionEnvelope executeBlocking(String requested, JsonObject args, Integer timeoutOverrideMs,
                                                 BooleanSupplier authorization) {
        long start = System.nanoTime();
        long generation = ToolContext.generation(scheduler);
        long startSeq = logBuffer == null ? 0 : logBuffer.currentSeq();
        Long tickStart = tick();
        var settings = settingsSupplier.get();
        BridgeTool tool = registry.find(requested).orElse(null);
        String name = tool == null ? String.valueOf(requested) : tool.canonicalName();
        String mcpName = tool == null ? name.replace('.', '_') : tool.mcpName();
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            if (!authorization.getAsBoolean()) throw BridgeException.unauthorized("Authorization changed. Reconnect.");
            if (tool == null) throw BridgeException.notFound("Unknown tool: " + name);
            checkPermission(tool, settings);
            JsonObject input = args == null ? new JsonObject() : args;
            int timeout = timeoutMs(name, input, settings.defaultTimeoutMs(), timeoutOverrideMs);
            long deadline = start + TimeUnit.MILLISECONDS.toNanos(timeout);
            var ctx = new ToolContext(settings, gameDir, scheduler, logBuffer, registry, startSeq, tickStart,
                    settingsSupplier, deadline, cancelled, generation, authorization);
            var task = submit(tool, input, ctx, Math.max(1, settings.maxConcurrentRequests()));
            JsonElement data = task.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            ctx.checkActive();
            return new ToolExecutionEnvelope(true, name, mcpName, elapsed(start), tickStart, tick(), data,
                    null, null, 200, capture(startSeq));
        } catch (Throwable error) {
            Throwable cause = error;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException) && cause.getCause() != null) {
                cause = cause.getCause();
            }
            BridgeException failure;
            if (cause instanceof TimeoutException || cause instanceof InterruptedException) {
                cancelled.set(true);
                if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
                failure = BridgeException.timeout("Request timed out or interrupted. Check the current state before retrying writes.");
            } else if (cause instanceof BridgeException be) {
                failure = be;
            } else if (cause instanceof IllegalArgumentException bad) {
                failure = BridgeException.invalidArgument(bad.getMessage());
            } else {
                failure = BridgeException.internalError(cause.getClass().getSimpleName() + " during tool execution.", cause);
            }
            if (!authorization.getAsBoolean()) {
                cancelled.set(true);
                failure = BridgeException.unauthorized("Authorization changed. Reconnect and check the result before retrying.");
            }
            return new ToolExecutionEnvelope(false, name, mcpName, elapsed(start), tickStart, tick(), null,
                    failure.getCode(), LogRedactor.redact(failure.getMessage()), failure.getDetails(), failure.getHttpStatus(),
                    failure.getHttpStatus() == 401 ? LogRingBufferAppender.WindowDiagnostics.empty() : capture(startSeq));
        }
    }

    private CompletableFuture<JsonElement> submit(BridgeTool tool, JsonObject input, ToolContext ctx, int limit) {
        // Keep the permit across a caller timeout until the underlying work actually exits.
        int count;
        do {
            count = inFlight.get();
            if (count >= limit) throw BridgeException.tooManyRequests("Concurrent request limit reached (" + limit + ").");
        } while (!inFlight.compareAndSet(count, count + 1));

        try {
            // Some tools compile or enumerate classes synchronously before returning a future.
            // Start them off the HTTP worker, with the same deadline as the subsequent game work.
            return CompletableFuture.supplyAsync(() -> {
                ctx.checkActive();
                checkPermission(tool, ctx.currentSettings());
                tool.validateArguments(input);
                var result = tool.execute(input, ctx);
                if (result == null) throw BridgeException.internalError("Missing tool result: " + tool.canonicalName(), null);
                return result;
            }, Thread::startVirtualThread).thenCompose(f -> f).whenComplete((r, e) -> inFlight.decrementAndGet());
        } catch (Throwable error) {
            inFlight.decrementAndGet();
            throw error;
        }
    }

    private Long tick() {
        return scheduler == null ? null : scheduler.getServerTickCountOrNull();
    }

    private LogRingBufferAppender.WindowDiagnostics capture(long startSeq) {
        return logBuffer == null ? LogRingBufferAppender.WindowDiagnostics.empty()
                : logBuffer.captureWindowWarningsAndErrors(startSeq, MAX_CAPTURED_LOGS_PER_CALL);
    }

    private static long elapsed(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
