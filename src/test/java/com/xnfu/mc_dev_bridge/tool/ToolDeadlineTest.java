package com.xnfu.mc_dev_bridge.tool;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.config.BridgeConfig.BridgeSettings;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.scheduler.TickDelayScheduler;
import com.xnfu.mc_dev_bridge.security.AuthService;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class ToolDeadlineTest {
    private static BridgeSettings settings(boolean write) {
        return new BridgeSettings(true, write, false, 25580, true, 30_000, 8000, 1,
                "structures", "screenshots", false, true);
    }

    @Test
    void waitBudgetsIncludeSchedulingAndTransportMargin() {
        JsonObject input = new JsonObject();
        assertEquals(95_000, ToolExecutor.timeoutMs("client.join_world", input, 30_000, null));
        assertEquals(35_000, ToolExecutor.timeoutMs("client.leave_world", input, 30_000, null));
        assertEquals(65_000, ToolExecutor.timeoutMs("client.capture_views", input, 30_000, null));
        assertEquals(15_000, ToolExecutor.timeoutMs("client.wait", input, 1_000, null));
        input.addProperty("timeoutMs", 100);
        assertEquals(100, ToolExecutor.timeoutMs("scenario.run", input, 30_000, null));
        input.addProperty("waitTimeoutMs", 120_000);
        assertEquals(125_000, ToolExecutor.timeoutMs("client.join_world", input, 30_000, null));
        input.addProperty("waitTimeoutMs", Integer.MAX_VALUE);
        assertEquals(300_000, ToolExecutor.timeoutMs("client.join_world", input, 30_000, null));
        input.addProperty("timeoutMs", 0);
        assertThrows(BridgeException.class, () -> ToolExecutor.timeoutMs("scenario.run", input, 30_000, null));
    }

    @Test
    void revokeWriteBeforeQueuedMutation() {
        var ticks = new TickDelayScheduler();
        ticks.onServerStarted();
        var current = new AtomicReference<>(settings(true));
        var ctx = new ToolContext(current.get(), Path.of("."), new DualSideScheduler(ticks), null, null,
                0, null, current::get, 0, new AtomicBoolean(), ticks.generation());
        var write = ctx.waitTicks(1).thenRun(ctx::checkServerWrite);
        current.set(settings(false));
        ticks.onServerTickPost();
        var thrown = assertThrows(java.util.concurrent.CompletionException.class, write::join);
        assertEquals("TOOL_DISABLED", ((BridgeException) thrown.getCause()).getCode());
    }

    @Test
    @Timeout(10)
    void tokenRotationInvalidatesPendingGameThreadWork() throws Exception {
        var auth = new AuthService();
        var grant = auth.authorize("Bearer " + auth.getToken());
        assertNotNull(grant);
        var ticks = new TickDelayScheduler();
        ticks.onServerStarted();
        var registry = new ToolRegistry();
        var executor = new ToolExecutor(registry, new DualSideScheduler(ticks), null, Path.of("."), () -> settings(true));
        var queued = new CountDownLatch(1);
        var mutated = new AtomicBoolean();
        registry.register(new BridgeTool() {
            public String canonicalName() { return "test.queued"; }
            public String description() { return "test"; }
            public ToolAccessLevel accessLevel() { return ToolAccessLevel.WRITE; }
            public JsonObject inputSchema() { return new JsonObject(); }
            public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
                var tick = ctx.waitTicks(1);
                queued.countDown();
                return tick.thenApply(ignored -> {
                    ctx.checkServerWrite();
                    mutated.set(true);
                    return new JsonObject();
                });
            }
        });
        var call = CompletableFuture.supplyAsync(() -> executor.executeBlocking("test.queued", null, 5000, grant),
                Thread::startVirtualThread);
        assertTrue(queued.await(2, TimeUnit.SECONDS));
        auth.rotateToken();
        assertFalse(grant.getAsBoolean());
        ticks.onServerTickPost();
        var reply = call.get(2, TimeUnit.SECONDS);
        assertEquals(401, reply.httpStatus());
        assertNull(reply.data());
        assertTrue(reply.diagnostics().capturedLogs().isEmpty());
        assertFalse(mutated.get());
    }

    @Test
    @Timeout(10)
    void synchronousWorkIsTimedButOccupiesItsPermitUntilItExits() throws Exception {
        var registry = new ToolRegistry();
        var exec = new ToolExecutor(registry, null, null, Path.of("."), () -> settings(true));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var mutated = new AtomicBoolean();
        registry.register(new BridgeTool() {
            public String canonicalName() { return "test.block"; }
            public String description() { return "test"; }
            public ToolAccessLevel accessLevel() { return ToolAccessLevel.WRITE; }
            public JsonObject inputSchema() { return new JsonObject(); }
            public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
                started.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Worker never released");
                } catch (InterruptedException ex) {
                    throw new AssertionError(ex);
                }
                ctx.checkWriteAllowed();
                if (args.has("write")) mutated.set(true);
                return CompletableFuture.completedFuture(new JsonObject());
            }
        });
        var args = new JsonObject();
        args.addProperty("write", true);
        var call = CompletableFuture.supplyAsync(() -> exec.executeBlocking("test_block", args, 600),
                Thread::startVirtualThread);
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertEquals(408, call.get(2, TimeUnit.SECONDS).httpStatus());
            assertEquals(429, exec.executeBlocking("test.block", null, null).httpStatus());
        } finally {
            release.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        ToolExecutionEnvelope next;
        do {
            Thread.sleep(5);
            next = exec.executeBlocking("test.block", null, null);
        } while (next.httpStatus() == 429 && System.nanoTime() < deadline);
        assertTrue(next.ok());
        assertFalse(mutated.get());
    }
}
