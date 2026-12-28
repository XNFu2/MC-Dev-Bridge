package com.xnfu.mc_dev_bridge.tool.l2;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.scheduler.TickDelayScheduler;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import com.xnfu.mc_dev_bridge.tool.l1.WorldAssertTool;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

final class ScenarioRunToolTest {
    private final TickDelayScheduler ticks = runningServer();

    private static TickDelayScheduler runningServer() {
        TickDelayScheduler ticks = new TickDelayScheduler();
        ticks.onServerStarted();
        return ticks;
    }
    private final ToolRegistry registry = new ToolRegistry();
    private final ToolContext ctx = new ToolContext(new BridgeConfig.BridgeSettings(true, true, false,
            25580, true, 30000, 8000, 4000, 16, "structures", "screenshots", false, true,
            new BridgeConfig.SecuritySettings(true, 2, false, false, false)), Path.of("."),
            new DualSideScheduler(ticks), new LogRingBufferAppender(100), registry, 0L, 0L);
    private final List<String> calls = new ArrayList<>();

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    private void register(String toolName, String response) {
        registry.register(new BridgeTool() {
            public String canonicalName() { return toolName; }
            public String description() { return "Scenario test double"; }
            public ToolAccessLevel accessLevel() { return ToolAccessLevel.WRITE; }
            public JsonObject inputSchema() { return new JsonObject(); }
            public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext context) {
                calls.add(args.has("command") ? args.get("command").getAsString() : toolName);
                return CompletableFuture.completedFuture(json(response));
            }
        });
    }

    private JsonObject run(String request) {
        return new ScenarioRunTool().execute(json(request), ctx).join().getAsJsonObject();
    }

    @Test
    void preflightsCommandPolicyBeforeEveryScenarioWrite() {
        register("command.run", "{'succeeded':true}");
        register("world.set_blocks", "{'placed':1,'errors':[]}");
        var request = json("""
                {"steps":[{"type":"set_blocks","blocks":[{"pos":[0,70,0],"state":"minecraft:stone"}]},
                          {"type":"command","command":"time query daytime","permissionLevel":3,"always":true}]}
                """);
        var denied = assertThrows(BridgeException.class, () -> new ScenarioRunTool().execute(request, ctx));
        assertEquals("TOOL_DISABLED", denied.getCode());
        var writeOnly = new BridgeConfig.BridgeSettings(true, true, false, 25580, true, 30000,
                8000, 1, "structures", "screenshots", false, true);
        var noCommands = new ToolContext(writeOnly, Path.of("."), ctx.scheduler(), ctx.logBuffer(), registry, 0, null);
        request.getAsJsonArray("steps").get(1).getAsJsonObject().remove("permissionLevel");
        denied = assertThrows(BridgeException.class, () -> new ScenarioRunTool().execute(request, noCommands));
        assertEquals("TOOL_DISABLED", denied.getCode());
        assertTrue(calls.isEmpty());
    }

    @Test
    void commandLevelsAreExplicitlyBoundedAndNotCoerced() {
        assertEquals(2, CommandRunTool.permissionLevel(json("{}"), ctx.settings()));
        assertEquals(0, CommandRunTool.permissionLevel(json("{'permissionLevel':0}"), ctx.settings()));
        for (String value : List.of("null", "false", "'2'", "2.1", "5", "-1", "2147483648")) {
            var denied = assertThrows(BridgeException.class, () ->
                    CommandRunTool.permissionLevel(json("{'permissionLevel':" + value + "}"), ctx.settings()));
            assertEquals("INVALID_ARGUMENT", denied.getCode());
        }
    }

    @Test
    void oversizedPlanIsRejectedBeforeExecution() {
        var many = new JsonArray();
        for (int i = 0; i <= ScenarioPlan.MAX_STEPS; i++) many.add(json("{'type':'wait_ticks','ticks':1}"));
        var request = new JsonObject();
        request.add("steps", many);
        assertThrows(BridgeException.class, () -> new ScenarioRunTool().execute(request, ctx));
    }

    @Test
    void businessFailuresCannotPassEvenWhenFutureSucceeds() {
        register("command.run", "{'succeeded':false}");
        register("world.set_blocks", "{'placed':0,'errors':[{'index':0,'message':'not loaded'}]}");
        JsonObject report = run("""
                {"steps":[{"type":"command","command":"unknown"},
                          {"type":"set_blocks","blocks":[{"pos":[9,8,7],"state":"minecraft:stone"}]}]}
                """);
        assertEquals("FAIL", report.get("status").getAsString());
        assertEquals(2, report.get("stepCount").getAsInt());
        for (JsonElement row : report.getAsJsonArray("steps")) {
            assertTrue(row.getAsJsonObject().get("executionOk").getAsBoolean());
            assertFalse(row.getAsJsonObject().get("ok").getAsBoolean());
        }
        assertEquals("[9,8,7]", report.getAsJsonArray("steps").get(1).getAsJsonObject().getAsJsonObject("result")
                .getAsJsonArray("errors").get(0).getAsJsonObject().get("pos").toString());
    }

    @Test
    void validatesAllStepsBeforeFirstWriteAndNeverDispatchesThroughReadTool() {
        register("command.run", "{'succeeded':true}");
        assertThrows(BridgeException.class, () -> run("{'steps':[]}"));
        for (String badStep : List.of("null", "{}", "{'type':'nonsense'}", "{'type':'snapshot','pos':[1,2]}",
                "{'type':'set_blocks','blocks':[]}",
                "{'type':'assert','check':'item_count_min','pos':[1,2,3],'item':{}}",
                "{'type':'assert','check':'block_not','pos':[1,2,3]}",
                "{'type':'assert','check':'block_is','snapshot':'missing','expected':'minecraft:air'}",
                "{'type':'set_blocks','fill':{'from':[-2147483648,0,0],'to':[2147483647,0,0],'state':'minecraft:stone'}}",
                "{'type':'set_blocks','fill':{'from':[0,0,0],'to':[1023,1023,1023],'state':'minecraft:stone'}}",
                "{'type':'wait_until','check':'blocks_match','blocks':[]}",
                "{'type':'wait_until','check':'blocks_match','blocks':[{'pos':[1,2,3],'id':'x'}],'intervalTicks':0}")) {
            BridgeException error = assertThrows(BridgeException.class,
                    () -> run("{'steps':[{'type':'command','command':'write'}," + badStep + "]}"));
            assertTrue(error.getMessage().contains("steps[1]"));
        }
        var read = new WorldAssertTool();
        assertEquals(ToolAccessLevel.READ, read.accessLevel());
        assertThrows(BridgeException.class, () -> read.execute(json("{'check':'command','command':'write'}"), ctx));
        assertThrows(BridgeException.class, () -> read.execute(json("{'check':'no_errors'}"), ctx));
        assertTrue(calls.isEmpty());
    }

    @Test
    void failFastPreservesCleanupAndCompactReportStillCountsSuccesses() {
        register("command.run", "{'succeeded':true}");
        register("structure.place", "{'placed':false}");
        JsonObject report = run("""
                {"report":"failures","failFast":true,"steps":[
                  {"type":"structure_place","origin":[0,0,0],"name":"missing"},
                  {"type":"command","command":"skipped"},
                  {"type":"command","command":"cleanup","always":true},
                  {"type":"assert","check":"no_errors","always":true}]}
                """);
        assertEquals(List.of("structure.place", "cleanup"), calls);
        assertEquals("FAIL", report.get("status").getAsString());
        assertEquals(3, report.get("stepCount").getAsInt());
        assertEquals(1, report.get("skippedCount").getAsInt());
        assertEquals(1, report.getAsJsonArray("steps").size());
        assertEquals(1, report.get("assertionCount").getAsInt());
        assertEquals(0, report.getAsJsonArray("assertions").size());
    }

    @Test
    void unavailableIsNeitherAirNorZeroAndNoExplicitDirectionFallback() {
        JsonObject missing = json("{'pos':[1,2,3],'chunkLoaded':false}");
        JsonObject expected = json("{'expected':'minecraft:air'}");
        JsonObject zero = json("{'expected':0}");
        assertFalse(passes("block_not", expected, missing, "null"));
        assertFalse(passes("energy_equals", zero, missing, "null"));
        assertFalse(passes("has_block_entity", json("{'expected':false}"), missing, "null"));
        JsonObject air = json("""
                {"chunkLoaded":true,"blockState":{"id":"minecraft:air","stateString":"minecraft:air"},
                 "capabilities":{"null":{"energy":{"stored":0}}}}
                """);
        assertTrue(passes("block_is", expected, air, "null"));
        assertFalse(passes("block_is", json("{'expected':'minecraft:stone'}"), air, "null"));
        assertTrue(passes("energy_equals", zero, air, "null"));
        assertFalse(passes("energy_equals", zero, air, "north"));
        assertFalse(passes("fluid_equals", zero, air, "null"));
    }

    private boolean passes(String check, JsonObject expected, JsonObject actual, String side) {
        return WorldAssertions.checkTarget(check, expected, actual, side).get("passed").getAsBoolean();
    }

    @Test
    void batchReportsOnlyMismatchedFieldsAndPositions() {
        JsonArray entries = JsonParser.parseString("""
                [{"pos":[1,2,3],"id":"test:a","properties":{"lit":true},"blockEntityClass":"test.BE"},
                 {"pos":[4,5,6],"id":"test:a","properties":{"facing":"south"},"blockEntityClass":"test.Bad"},
                 {"pos":[7,8,9],"id":"test:a"}]
                """).getAsJsonArray();
        JsonObject block = json("""
                {"chunkLoaded":true,"blockState":{"id":"test:a","properties":{"lit":"true","facing":"north"}},
                 "blockEntityClass":"test.BE"}
                """);
        JsonObject result = WorldAssertions.blocksMatch(entries, entry ->
                entry == entries.get(2) ? json("{'chunkLoaded':false}") : block);
        JsonArray diffs = result.getAsJsonArray("mismatches");
        assertFalse(result.get("passed").getAsBoolean());
        assertEquals(2, diffs.size());
        JsonObject diff = diffs.get(0).getAsJsonObject();
        assertFalse(diff.has("id"));
        assertTrue(diff.has("blockEntityClass"));
        assertEquals("north", diff.getAsJsonObject("properties.facing").get("actual").getAsString());
        assertEquals("CHUNK_UNLOADED", diffs.get(1).getAsJsonObject().get("reason").getAsString());
    }

    @Test
    void stoppedServerAbortsScenarioEvenWithCleanupAndNewWorld() {
        register("command.run", "{'succeeded':true}");
        var scenario = new ScenarioRunTool().execute(json("""
                {"steps":[{"type":"wait_ticks","ticks":1},{"type":"command","command":"cleanup","always":true}]}
                """), ctx);
        ticks.onServerStopped();
        ticks.onServerStarted();
        ticks.onServerTickPost();
        var failure = assertThrows(CompletionException.class, scenario::join);
        assertEquals("SERVER_UNAVAILABLE", ((BridgeException) failure.getCause()).getCode());
        assertThrows(BridgeException.class, ctx::checkServerWrite);
        assertTrue(calls.isEmpty());
    }

    @Test
    void cancelledWaitCannotResumeWritesOrPollAgain() {
        register("command.run", "{'succeeded':true}");
        var scenario = new ScenarioRunTool().execute(json("""
                {"steps":[{"type":"wait_ticks","ticks":1},{"type":"command","command":"write","always":true}]}
                """), ctx);
        var poll = WorldAssertions.poll(ctx, () -> {
            calls.add("check");
            return CompletableFuture.completedFuture(WorldAssertions.result("block_is", false, "waiting"));
        }, 0L, 5, 1, 1);
        ctx.cancelled().set(true);
        ticks.onServerTickPost();
        assertTrue(scenario.isCompletedExceptionally());
        assertTrue(poll.isCompletedExceptionally());
        var timeout = assertThrows(CompletionException.class, scenario::join);
        assertEquals("TIMEOUT", ((BridgeException) timeout.getCause()).getCode());
        assertEquals(List.of("check"), calls);
    }

    @Test
    void waitsAcrossTicksAndChecksAgainAtDeadlineWithoutBlocking() {
        var success = WorldAssertions.poll(ctx, () -> CompletableFuture.completedFuture(
                WorldAssertions.result("block_is", ticks.getCurrentTick() == 2, "test")), 0L, 5, 2, 1);
        var timeout = WorldAssertions.poll(ctx, () -> CompletableFuture.completedFuture(
                WorldAssertions.result("block_not", false, "test")), 0L, 3, 2, 1);
        ticks.onServerTickPost();
        assertFalse(success.isDone());
        ticks.onServerTickPost();
        assertTrue(success.isDone());
        assertFalse(success.join().get("timedOut").getAsBoolean());
        assertFalse(timeout.isDone());
        ticks.onServerTickPost();
        assertTrue(timeout.isDone());
        assertTrue(timeout.join().get("timedOut").getAsBoolean());
        assertEquals(3, timeout.join().get("attempts").getAsInt());
        assertEquals(3L, timeout.join().get("waitedTicks").getAsLong());
    }
}
