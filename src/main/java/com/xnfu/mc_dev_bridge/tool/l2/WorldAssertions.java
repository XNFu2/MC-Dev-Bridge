package com.xnfu.mc_dev_bridge.tool.l2;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.Inspection;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

import static com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.getBoolean;
import static com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.getInt;
import static com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.getStringOrNull;
import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.position;
import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;
import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.strings;

/** Read-only checks shared by world.assert, scenario assertions and tick-based polling. */
public final class WorldAssertions {
    private WorldAssertions() {}

    /** A scenario step accepts the live condition fields plus snapshot references and delegated tool arguments. */
    public static JsonObject schema(boolean scenarioStep) {
        JsonObject schema = WorldSerializeSupport.emptyObjectSchema();
        schema.add("required", strings(scenarioStep ? "type" : "check"));
        JsonObject props = schema.getAsJsonObject("properties");
        JsonArray checks = strings("blocks_match", "block_is", "block_not", "has_block_entity", "nbt_contains",
                "energy_equals", "energy_min", "energy_max", "fluid_min", "fluid_equals", "item_count_min");
        if (scenarioStep) {
            JsonObject type = prop("string", "Use assert for immediate checks, wait_until to poll live conditions.");
            type.add("enum", strings("assert", "wait_until", "wait_ticks", "snapshot", "set_blocks", "world.set_blocks",
                    "structure_place", "structure.place", "cap_mutate", "cap.mutate", "interact", "interact_fake_player",
                    "interact.fake_player", "command", "command.run"));
            props.add("type", type);
            props.add("always", prop("boolean", "Run this step even after failFast skips other steps."));
            props.add("ticks", prop("integer", "wait_ticks delay, default 1."));
            props.add("name", prop("string", "Snapshot or structure name."));
            props.add("snapshot", prop("string", "Read a prior snapshot instead of pos in an assert step."));
            props.add("before", prop("string", "First snapshot for diff_changed."));
            props.add("after", prop("string", "Second snapshot for diff_changed."));
            props.add("command", prop("string", "Command for command.run."));
            props.add("permissionLevel", CommandRunTool.permissionSchema());
            checks.addAll(strings("diff_changed", "no_errors", "no_warnings"));
        }
        JsonObject check = prop("string", scenarioStep
                ? "Required for assert and wait_until. Only assert supports snapshots and logs." : "Live world condition.");
        check.add("enum", checks);
        props.add("check", check);
        props.add("dimension", prop("string", "Dimension id."));
        props.add("pos", position());
        JsonObject blocks = prop("array", "blocks_match takes 1..64 entries with pos and at least one of id, properties or blockEntityClass.");
        JsonObject block = WorldSerializeSupport.emptyObjectSchema();
        block.add("required", strings("pos"));
        JsonObject fields = block.getAsJsonObject("properties");
        fields.add("pos", position());
        fields.add("id", prop("string", "Exact block id."));
        fields.add("properties", prop("object", "Expected subset of block state properties."));
        fields.add("blockEntityClass", prop("string", "Exact fully qualified block entity class name."));
        if (scenarioStep) {
            fields.add("state", prop("string", "Block state for set_blocks."));
            fields.add("nbt", prop("string", "Optional SNBT for set_blocks."));
        } else {
            blocks.addProperty("minItems", 1);
            blocks.addProperty("maxItems", 64);
        }
        blocks.add("items", block);
        props.add("blocks", blocks);
        JsonObject expected = new JsonObject();
        expected.add("type", strings("string", "integer", "boolean"));
        expected.addProperty("description", "Block id/state, SNBT substring, amount, or boolean for has_block_entity/diff_changed.");
        props.add("expected", expected);
        JsonObject side = prop("string", "Exact side. Omit for unsided capabilities.");
        side.add("type", strings("string", "null"));
        props.add("side", side);
        JsonObject item = prop("string", "Item id filter for item_count_min.");
        if (scenarioStep) item.add("type", strings("string", "object"));
        props.add("item", item);
        props.add("fluid", prop("string", "Fluid id filter for fluid checks."));
        props.add("timeoutTicks", tickRange(scenarioStep ? "wait_until timeout, default 100." : "Omit for a single check."));
        props.add("intervalTicks", tickRange("Polling interval, default 1."));
        return schema;
    }

    private static JsonObject tickRange(String description) {
        JsonObject field = prop("integer", description);
        field.addProperty("minimum", 1);
        field.addProperty("maximum", 6000);
        return field;
    }

    public static CompletableFuture<JsonObject> live(JsonObject args, ToolContext ctx) {
        if (args.has("steps")) throw BridgeException.invalidArgument("world.assert accepts a single check, not steps");
        boolean wait = args.has("timeoutTicks");
        String check = ScenarioPlan.validateCheck(args, null, wait);
        return evaluate(args, check, ctx, Map.of(), wait);
    }

    static CompletableFuture<JsonObject> evaluate(JsonObject args, String check, ToolContext ctx,
                                                   Map<String, JsonObject> snapshots, boolean wait) {
        if ("diff_changed".equals(check)) {
            JsonObject before = snapshots.get(getStringOrNull(args, "before"));
            JsonObject after = snapshots.get(getStringOrNull(args, "after"));
            if (!loaded(before) || !loaded(after)) {
                return CompletableFuture.completedFuture(unavailable(check, !loaded(before) ? before : after));
            }
            boolean changed = !before.equals(after);
            boolean expected = getBoolean(args, "expected", true);
            return CompletableFuture.completedFuture(result(check, changed == expected,
                    "changed=" + changed + ", expected=" + expected));
        }
        if ("no_errors".equals(check) || "no_warnings".equals(check)) {
            var diag = ctx.logBuffer().captureWindowWarningsAndErrors(ctx.startLogSeq(), 0);
            boolean passed = "no_errors".equals(check) ? diag.errorCount() == 0 : diag.warnCount() == 0;
            return CompletableFuture.completedFuture(result(check, passed,
                    "warnCount=" + diag.warnCount() + ", errorCount=" + diag.errorCount()));
        }

        Direction side = WorldSerializeSupport.parseDirectionOrNull(getStringOrNull(args, "side"));
        String sideKey = WorldSerializeSupport.sideKey(side);
        if (args.has("snapshot")) {
            JsonObject snapshot = snapshots.get(getStringOrNull(args, "snapshot"));
            return CompletableFuture.completedFuture(checkTarget(check, args, snapshot, sideKey));
        }
        ctx.checkServerSession();
        String dimension = getStringOrNull(args, "dimension");
        Inspection options = Inspection.forCheck(check, side);
        Supplier<CompletableFuture<JsonObject>> query = () -> ctx.scheduler().supplyServer(server -> {
            ctx.checkServerSession();
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimension);
            if ("blocks_match".equals(check)) {
                return blocksMatch(args.getAsJsonArray("blocks"), entry -> {
                    ctx.checkServerSession();
                    return inspect(level, entry, options);
                });
            }
            return checkTarget(check, args, inspect(level, args, options), sideKey);
        });
        return wait ? poll(ctx, query, ctx.scheduler().getTickDelayScheduler().getCurrentTick(),
                getInt(args, "timeoutTicks", 100), getInt(args, "intervalTicks", 1), 1) : query.get();
    }

    private static JsonObject inspect(ServerLevel level, JsonObject entry, Inspection options) {
        BlockPos pos = WorldSerializeSupport.parseBlockPos(entry.get("pos"), "pos");
        return WorldSerializeSupport.inspectBlock(level, pos, options);
    }

    // Always read once immediately and once at the deadline, even when the interval does not divide the timeout.
    static CompletableFuture<JsonObject> poll(ToolContext ctx, Supplier<CompletableFuture<JsonObject>> query,
                                              long startTick, int timeout, int interval, int attempt) {
        ctx.checkServerSession();
        var scheduler = ctx.scheduler().getTickDelayScheduler();
        return query.get().thenCompose(out -> {
            ctx.checkServerSession();
            long elapsed = scheduler.getCurrentTick() - startTick;
            boolean passed = out.get("passed").getAsBoolean();
            if (passed || elapsed >= timeout) {
                out.addProperty("attempts", attempt);
                out.addProperty("waitedTicks", elapsed);
                out.addProperty("timedOut", !passed);
                return CompletableFuture.completedFuture(out);
            }
            int delay = (int) Math.min(interval, timeout - elapsed);
            return ctx.waitTicks(delay).thenCompose(t -> poll(ctx, query, startTick, timeout, interval, attempt + 1));
        });
    }

    static JsonObject blocksMatch(JsonArray expectations, Function<JsonObject, JsonObject> readBlock) {
        JsonArray mismatches = new JsonArray();
        for (int i = 0; i < expectations.size(); i++) {
            JsonObject expected = expectations.get(i).getAsJsonObject();
            JsonObject actual = readBlock.apply(expected);
            JsonObject diff = new JsonObject();
            if (!loaded(actual)) {
                diff.addProperty("reason", "CHUNK_UNLOADED");
            } else {
                JsonObject state = actual.getAsJsonObject("blockState");
                compare(diff, "id", expected.get("id"), state.get("id"));
                compare(diff, "blockEntityClass", expected.get("blockEntityClass"), actual.get("blockEntityClass"));
                if (expected.has("properties")) {
                    for (var property : expected.getAsJsonObject("properties").entrySet()) {
                        compare(diff, "properties." + property.getKey(), property.getValue(),
                                state.getAsJsonObject("properties").get(property.getKey()));
                    }
                }
            }
            if (diff.size() > 0) {
                diff.addProperty("index", i);
                diff.add("pos", expected.get("pos"));
                mismatches.add(diff);
            }
        }
        JsonObject out = result("blocks_match", mismatches.isEmpty(),
                "matched=" + (expectations.size() - mismatches.size()) + "/" + expectations.size());
        out.add("mismatches", mismatches);
        return out;
    }

    private static void compare(JsonObject diff, String key, JsonElement expected, JsonElement actual) {
        if (expected == null || (actual != null && actual.getAsString().equals(expected.getAsString()))) return;
        JsonObject change = new JsonObject();
        change.add("expected", expected);
        if (actual == null) change.addProperty("missing", true);
        else change.add("actual", actual);
        diff.add(key, change);
    }

    static JsonObject checkTarget(String check, JsonObject args, JsonObject target, String sideKey) {
        if (!loaded(target)) return unavailable(check, target);
        String expected = getStringOrNull(args, "expected");
        JsonObject out = switch (check) {
            case "block_is", "block_not" -> {
                JsonObject state = target.getAsJsonObject("blockState");
                if (state == null || !state.has("id") || !state.has("stateString")) {
                    yield result(check, false, "Missing block state");
                }
                String id = getStringOrNull(state, "id");
                String actual = getStringOrNull(state, "stateString");
                boolean matches = expected.equals(id) || expected.equals(actual);
                boolean positive = check.equals("block_is");
                yield result(check, positive == matches, "actual=" + actual + (positive ? ", expected=" : ", forbidden=") + expected);
            }
            case "has_block_entity" -> {
                boolean actual = target.get("hasBlockEntity").getAsBoolean();
                boolean wanted = getBoolean(args, "expected", true);
                yield result(check, actual == wanted, "actual=" + actual + ", expected=" + wanted);
            }
            case "nbt_contains" -> {
                String snbt = getStringOrNull(target, "snbt");
                boolean found = snbt != null && snbt.contains(expected);
                yield result(check, found, found ? "matched" : "Missing NBT or substring: " + expected);
            }
            case "energy_equals", "energy_min", "energy_max", "fluid_min", "fluid_equals", "item_count_min" ->
                    checkCapability(check, args, target, sideKey);
            default -> throw BridgeException.invalidArgument("Unsupported assert check: " + check);
        };
        out.add("pos", target.get("pos"));
        return out;
    }

    private static JsonObject checkCapability(String check, JsonObject args, JsonObject target, String sideKey) {
        String kind = check.substring(0, check.indexOf('_'));
        JsonObject caps = target.getAsJsonObject("capabilities");
        JsonObject side = caps == null ? null : caps.getAsJsonObject(sideKey);
        if (side == null || !side.has(kind)) {
            JsonObject out = result(check, false, "Missing " + kind + " capability on side " + sideKey);
            out.addProperty("reason", "MISSING_CAPABILITY");
            return out;
        }
        JsonObject capability = side.getAsJsonObject(kind);
        int expected = getInt(args, "expected", "item".equals(kind) ? 1 : 0);
        long actual = 0;
        if ("energy".equals(kind)) {
            actual = capability.get("stored").getAsLong();
        } else {
            String filter = getStringOrNull(args, kind);
            boolean item = kind.equals("item");
            for (JsonElement entry : capability.getAsJsonArray("contents")) {
                JsonObject stack = entry.getAsJsonObject().getAsJsonObject(item ? "stack" : "fluid");
                if (!stack.get("empty").getAsBoolean()
                        && (filter == null || filter.isBlank() || filter.equals(getStringOrNull(stack, "id")))) {
                    actual += stack.get(item ? "count" : "amount").getAsLong();
                }
            }
        }
        boolean passed = check.endsWith("_min") ? actual >= expected :
                check.endsWith("_max") ? actual <= expected : actual == expected;
        return result(check, passed, "actual=" + actual + ", expected=" + expected + ", side=" + sideKey);
    }

    static boolean loaded(JsonObject target) {
        return target != null && getBoolean(target, "chunkLoaded", false);
    }

    private static JsonObject unavailable(String check, JsonObject target) {
        String reason = target == null ? "MISSING_SNAPSHOT" : "CHUNK_UNLOADED";
        JsonObject out = result(check, false, reason);
        out.addProperty("reason", reason);
        if (target != null) out.add("pos", target.get("pos"));
        return out;
    }

    static JsonObject result(String check, boolean passed, String detail) {
        JsonObject out = new JsonObject();
        out.addProperty("assertion", check);
        out.addProperty("passed", passed);
        out.addProperty("detail", detail);
        return out;
    }
}
