package com.xnfu.mc_dev_bridge.tool.l2;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Validate the entire request before scheduling the first potentially mutating operation. */
record ScenarioPlan(List<Step> steps, boolean failuresOnly, boolean failFast) {
    static final int MAX_STEPS = 512;
    record Step(int index, String type, String action, JsonObject args) {}

    static ScenarioPlan parse(JsonObject request) {
        String report = request.has("report") ? name(request, "report") : "full";
        require(report.equals("full") || report.equals("failures"), "report must be full or failures");
        booleans(request, "failFast", "failOnWarn", "failOnError");
        require(request.has("steps") && request.get("steps").isJsonArray(), "Missing required array field: steps");
        require(!request.getAsJsonArray("steps").isEmpty(), "Provide at least one step");
        require(request.getAsJsonArray("steps").size() <= MAX_STEPS, "Scenario exceeds " + MAX_STEPS + " steps");
        if (request.has("dimension")) string(request, "dimension");
        List<Step> steps = new ArrayList<>();
        Set<String> snapshots = new HashSet<>();
        for (JsonElement entry : request.getAsJsonArray("steps")) {
            int index = steps.size();
            try {
                require(entry.isJsonObject(), "expected an object");
                JsonObject args = entry.getAsJsonObject().deepCopy();
                if (request.has("dimension") && !args.has("dimension")) {
                    args.add("dimension", request.get("dimension"));
                }
                booleans(args, "always");
                if (args.has("dimension")) string(args, "dimension");
                String type = name(args, "type");
                String action = switch (type) {
                    case "world.set_blocks", "set_blocks" -> "world.set_blocks";
                    case "structure.place", "structure_place" -> "structure.place";
                    case "cap.mutate", "cap_mutate" -> "cap.mutate";
                    case "interact", "interact_fake_player", "interact.fake_player" -> "interact.fake_player";
                    case "command", "command.run" -> "command.run";
                    case "wait_ticks", "snapshot", "assert", "wait_until" -> type;
                    default -> throw BridgeException.invalidArgument("Unknown step type: " + type);
                };
                switch (action) {
                    case "command.run" -> {
                        string(args, "command");
                        if (args.has("pos") && !args.get("pos").isJsonNull()) position(args, "pos");
                    }
                    case "world.set_blocks" -> validatePlacement(args);
                    case "structure.place" -> {
                        string(args, "name");
                        position(args, "origin");
                    }
                    case "cap.mutate" -> {
                        position(args, "pos");
                        direction(args);
                        String op = name(args, "op");
                        boolean valid = switch (name(args, "kind")) {
                            case "energy" -> Set.of("get", "receive", "insert", "fill", "extract", "drain").contains(op);
                            case "fluid" -> Set.of("get", "fill", "insert", "drain", "extract").contains(op);
                            case "item" -> Set.of("get", "insert", "extract", "set_slot", "clear").contains(op);
                            default -> false;
                        };
                        require(valid, "Unsupported capability kind or op");
                        require(!args.has("payload") || args.get("payload").isJsonObject(), "payload must be an object");
                    }
                    case "interact.fake_player" -> {
                        position(args, "pos");
                        direction(args);
                        require(!args.has("item") || args.get("item").isJsonObject(), "item must be an object");
                    }
                    case "wait_ticks" -> integer(args, "ticks", 0, Integer.MAX_VALUE);
                    case "snapshot" -> {
                        position(args, "pos");
                        String key = WorldSerializeSupport.getStringOrNull(args, "name");
                        if (key == null || key.isBlank()) args.addProperty("name", "snap_" + index);
                        snapshots.add(args.get("name").getAsString());
                    }
                    case "assert", "wait_until" -> validateCheck(args, action.equals("assert") ? snapshots : null,
                            action.equals("wait_until"));
                }
                steps.add(new Step(index, type, action, args));
            } catch (BridgeException invalid) {
                throw BridgeException.invalidArgument("steps[" + index + "]: " + invalid.getMessage());
            }
        }
        return new ScenarioPlan(steps, report.equals("failures"), WorldSerializeSupport.getBoolean(request, "failFast", false));
    }

    // Only immediate scenario assertions may refer to earlier snapshots and log windows.
    static String validateCheck(JsonObject args, Set<String> snapshots, boolean wait) {
        String check = name(args, "check");
        if (wait) {
            integer(args, "timeoutTicks", 1, 6000);
            integer(args, "intervalTicks", 1, 6000);
        } else {
            require(!args.has("timeoutTicks") && !args.has("intervalTicks"), "Use wait_until for tick-based polling");
        }
        if (args.has("snapshot")) snapshot(args, "snapshot", snapshots);
        switch (check) {
            case "no_errors", "no_warnings" -> require(snapshots != null, "Log checks require a scenario assert step");
            case "diff_changed" -> {
                snapshot(args, "before", snapshots);
                snapshot(args, "after", snapshots);
                booleans(args, "expected");
            }
            case "blocks_match" -> {
                require(!args.has("snapshot"), "blocks_match requires live positions");
                require(args.has("blocks") && args.get("blocks").isJsonArray()
                        && args.getAsJsonArray("blocks").size() >= 1 && args.getAsJsonArray("blocks").size() <= 64,
                        "blocks must contain 1..64 expectations");
                int i = 0;
                for (JsonElement entry : args.getAsJsonArray("blocks")) {
                    require(entry.isJsonObject(), "blocks[" + i + "] must be an object");
                    JsonObject block = entry.getAsJsonObject();
                    position(block, "pos");
                    require(block.has("id") || block.has("blockEntityClass") || block.has("properties"),
                            "blocks[" + i + "] requires id, properties or blockEntityClass");
                    if (block.has("id")) string(block, "id");
                    if (block.has("blockEntityClass")) string(block, "blockEntityClass");
                    if (block.has("properties")) {
                        require(block.get("properties").isJsonObject() && block.getAsJsonObject("properties").size() > 0,
                                "blocks[" + i + "].properties must be a nonempty object");
                        for (var field : block.getAsJsonObject("properties").entrySet()) {
                            require(field.getValue().isJsonPrimitive(), "Invalid expected property: " + field.getKey());
                        }
                    }
                    i++;
                }
            }
            case "block_is", "block_not", "has_block_entity", "nbt_contains", "energy_equals", "energy_min",
                    "energy_max", "fluid_equals", "fluid_min", "item_count_min" -> {
                if (!args.has("snapshot")) position(args, "pos");
                direction(args);
                if (check.equals("item_count_min") && args.has("item")) string(args, "item");
                if (check.startsWith("fluid_") && args.has("fluid")) string(args, "fluid");
                switch (check) {
                    case "block_is", "block_not", "nbt_contains" -> string(args, "expected");
                    case "has_block_entity" -> booleans(args, "expected");
                    default -> integer(args, "expected", Integer.MIN_VALUE, Integer.MAX_VALUE);
                }
            }
            default -> throw BridgeException.invalidArgument("Unsupported assert check: " + check);
        }
        return check;
    }

    private static void validatePlacement(JsonObject args) {
        require(args.has("blocks") || args.has("fill"), "Provide blocks and/or fill");
        booleans(args, "requireLoaded");
        if (args.has("fill")) {
            require(args.get("fill").isJsonObject(), "fill must be an object");
            JsonObject fill = args.getAsJsonObject("fill");
            WorldSetBlocksTool.checkVolume(WorldSerializeSupport.parseBlockPos(fill.get("from"), "fill.from"),
                    WorldSerializeSupport.parseBlockPos(fill.get("to"), "fill.to"));
            string(fill, "state");
        }
        if (args.has("blocks")) {
            require(args.get("blocks").isJsonArray(), "blocks must be an array");
            require(args.has("fill") || !args.getAsJsonArray("blocks").isEmpty(), "Provide at least one block or fill");
            require(args.getAsJsonArray("blocks").size() <= WorldSetBlocksTool.MAX_BLOCKS, "Too many blocks");
            for (JsonElement entry : args.getAsJsonArray("blocks")) {
                require(entry.isJsonObject(), "Each block must be an object");
                position(entry.getAsJsonObject(), "pos");
                string(entry.getAsJsonObject(), "state");
            }
        }
    }

    private static void snapshot(JsonObject args, String key, Set<String> snapshots) {
        require(snapshots != null, "Snapshots require a scenario assert step");
        String value = string(args, key);
        require(snapshots.contains(value), "Unknown snapshot: " + value);
    }

    private static void direction(JsonObject args) {
        if (args.has("side") && !args.get("side").isJsonNull()) {
            WorldSerializeSupport.parseDirectionOrNull(string(args, "side"));
        }
    }

    private static void position(JsonObject args, String key) {
        WorldSerializeSupport.parseBlockPos(args.get(key), key);
    }

    private static void integer(JsonObject args, String key, int min, int max) {
        if (!args.has(key)) return;
        int val = intValue(args.get(key), key);
        require(val >= min && val <= max, key + " outside range " + min + ".." + max);
    }

    private static int intValue(JsonElement value, String key) {
        try {
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                return value.getAsBigDecimal().intValueExact();
            }
        } catch (NumberFormatException | ArithmeticException ignored) {
            // Reject overflow and fractional values rather than silently changing a numeric condition.
        }
        throw BridgeException.invalidArgument("Expected integer: " + key);
    }

    private static void booleans(JsonObject args, String... keys) {
        for (String key : keys) {
            require(!args.has(key) || (args.get(key).isJsonPrimitive() && args.getAsJsonPrimitive(key).isBoolean()),
                    "Expected boolean: " + key);
        }
    }

    static String name(JsonObject args, String key) {
        return string(args, key).trim().toLowerCase(Locale.ROOT);
    }

    private static String string(JsonObject args, String key) {
        JsonElement value = args.get(key);
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                && !value.getAsString().isBlank(), "Missing or invalid string: " + key);
        return value.getAsString();
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw BridgeException.invalidArgument(message);
    }
}
