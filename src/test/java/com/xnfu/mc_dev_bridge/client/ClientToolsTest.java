package com.xnfu.mc_dev_bridge.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.scheduler.TickDelayScheduler;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientToolsTest {
    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static ToolContext context(Path dir) {
        var scheduler = new DualSideScheduler(new TickDelayScheduler());
        scheduler.registerClientExecutor(new DualSideScheduler.ClientExecutor() {
            @Override
            public <T> CompletableFuture<T> submit(Callable<T> task) {
                try {
                    return CompletableFuture.completedFuture(task.call());
                } catch (Exception ex) {
                    return CompletableFuture.failedFuture(ex);
                }
            }
        });
        return new ToolContext(BridgeConfig.BridgeSettings.defaults(), dir, scheduler, null,
                new ToolRegistry(), 0, null);
    }

    @Test
    void joiningIsLocalAndKeepsPromptsUnlessExplicitlyAuthorized(@TempDir Path dir) {
        var join = new ClientJoinWorldTool();
        String flag = "autoConfirmExperimental";
        assertFalse(ClientJoinWorldTool.explicitFlag(json("{}"), flag));
        assertFalse(join.inputSchema().getAsJsonObject("properties").getAsJsonObject(flag).get("default").getAsBoolean());
        assertThrows(BridgeException.class, () -> ClientJoinWorldTool.explicitFlag(json("{'autoConfirmExperimental':'true'}"), flag));
        var settings = new BridgeConfig.BridgeSettings(true, true, false, 25580, true, 30_000, 8000, 1,
                "structures", "screenshots", false, true);
        ToolContext ctx = new ToolContext(settings, dir, null, null, null, 0, null);
        var denied = assertThrows(BridgeException.class, () ->
                join.execute(json("{'serverAddress':'example.invalid','leaveCurrentIfNeeded':true}"), ctx));
        assertEquals("TOOL_DISABLED", denied.getCode());
        assertTrue(denied.getMessage().contains("enableMultiplayerJoin"));
    }

    @Test
    void poseChecksCombineScreenWorldAndAngles() {
        var condition = ClientWaitTool.Condition.parse(json("""
                {"inWorld":true, "dimension":"minecraft:overworld", "screenClass":"BarrelScreen",
                 "pos":[1,2,3], "yaw":179.75, "pitch":15}
                """));
        Vec3 pos = new Vec3(1, 2, 3);
        assertTrue(condition.matches(true, "a.BarrelScreen", "minecraft:overworld", pos, -179.75f, 15));
        assertFalse(condition.matches(true, "none", "minecraft:overworld", pos, 180, 15));
        assertFalse(condition.matches(true, "a.BarrelScreen", "minecraft:the_end", pos, 180, 15));
        assertFalse(condition.matches(true, "a.BarrelScreen", "minecraft:overworld", pos, 177, 15));
        assertFalse(condition.matches(true, "a.BarrelScreen", "minecraft:overworld", pos.add(1, 0, 0), 180, 15));
        assertThrows(BridgeException.class, () -> ClientWaitTool.Condition.parse(json("""
                {"inWorld":false,"pitch":5}
                """)));
    }

    @Test
    void elapsedTimeAloneCannotPassFrameCondition() {
        var stable = new ClientPolling.Stability(30, 2);
        assertFalse(stable.sample(true, 0, 1));
        assertFalse(stable.sample(true, 50_000_000L, 2));
        assertFalse(stable.sample(false, 60_000_000L, 3));
        assertFalse(stable.sample(true, 65_000_000L, 4));
        assertFalse(stable.sample(true, 70_000_000L, 6));
        assertTrue(stable.sample(true, 95_000_000L, 7));
    }

    @Test
    void pollingExpiresBeforeRunningLateActions(@TempDir Path dir) throws Exception {
        ToolContext ctx = context(dir);
        var calls = new AtomicInteger();
        var error = assertThrows(CompletionException.class, () -> ClientPolling.until(ctx,
                ClientPolling.deadline(0), 10, "late", calls::incrementAndGet).join());
        assertEquals("TIMEOUT", ((BridgeException) error.getCause()).getCode());
        assertEquals(0, calls.get());
        var eventually = ClientPolling.until(ctx, ClientPolling.deadline(2000), 5, "late",
                () -> calls.incrementAndGet() == 3 ? "ready" : null);
        assertEquals("ready", eventually.get(3, TimeUnit.SECONDS));
        assertEquals(3, calls.get());
    }

    @Test
    void capturePreflightsAllDestinationsBeforeTakingControl(@TempDir Path dir) {
        var ctx = context(dir);
        var tool = new ClientCaptureViewsTool();
        assertEquals(ToolAccessLevel.WRITE, tool.accessLevel());
        assertEquals(ToolAccessLevel.READ, new ClientWaitTool().accessLevel());
        var views = ClientCaptureViewsTool.views(json("""
                {"views":[{"fileName":"qa/front","yaw":270,"pitch":10,"pos":[1.5,2,3]}]}
                """), ctx);
        assertTrue(views.getFirst().path().endsWith("qa/front.png"));
        assertEquals(-90f, views.getFirst().yaw());
        assertEquals(1.5, views.getFirst().pos().x);
        assertThrows(BridgeException.class, () -> tool.execute(json("""
                {"views":[{"fileName":"a","yaw":0,"pitch":0},{"fileName":"a.png","yaw":0,"pitch":10}]}
                """), ctx));
        assertThrows(BridgeException.class, () -> tool.execute(json("""
                {"views":[{"fileName":"a","yaw":0,"pitch":130}]}
                """), ctx));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(json("""
                {"views":[{"fileName":"../bad","yaw":0,"pitch":0}]}
                """), ctx));
        assertThrows(BridgeException.class, () -> new ClientWaitTool().execute(json("{}"), ctx));
    }
}
