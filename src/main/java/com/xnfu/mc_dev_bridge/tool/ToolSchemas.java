package com.xnfu.mc_dev_bridge.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.Map;

/** Shared schema fragments and field-presence rules. The dispatch path never constructs a schema. */
public final class ToolSchemas {
    private static final Map<String, String[]> REQUIRED = Map.ofEntries(
            Map.entry("command.run", new String[]{"command"}),
            Map.entry("cap.mutate", new String[]{"pos", "kind", "op"}),
            Map.entry("interact.fake_player", new String[]{"pos"}),
            Map.entry("structure.grab", new String[]{"name", "from", "to"}),
            Map.entry("structure.place", new String[]{"name", "origin"}),
            Map.entry("scenario.run", new String[]{"steps"}),
            Map.entry("world.assert", new String[]{"check"}),
            Map.entry("registry.query", new String[]{"type"}),
            Map.entry("registry.batch", new String[]{"type", "ids"}),
            Map.entry("recipe.inspect", new String[]{"id"}),
            Map.entry("client.capture_views", new String[]{"views"}),
            Map.entry("eval.java", new String[]{"code"}),
            Map.entry("eval.js", new String[]{"code"})
    );
    private static final Map<String, String[]> ALTERNATIVES = Map.of(
            "client.join_world", new String[]{"world", "serverAddress"},
            "world.inspect", new String[]{"pos", "positions"},
            "world.set_blocks", new String[]{"blocks", "fill"},
            "reflect.inspect", new String[]{"className", "search", "packagePrefix"}
    );

    private ToolSchemas() {}

    public static JsonObject prop(String type, String desc) {
        JsonObject field = type(type);
        field.addProperty("description", desc);
        return field;
    }

    public static JsonArray strings(String... values) {
        JsonArray list = new JsonArray(values.length);
        for (String value : values) list.add(value);
        return list;
    }

    public static JsonObject position() {
        JsonObject xyz = type("object");
        JsonObject axes = new JsonObject();
        for (String axis : new String[]{"x", "y", "z"}) axes.add(axis, type("integer"));
        xyz.add("properties", axes);
        xyz.add("required", strings("x", "y", "z"));
        JsonArray alternatives = new JsonArray();
        alternatives.add(triple("integer"));
        alternatives.add(xyz);
        JsonObject pos = new JsonObject();
        pos.add("oneOf", alternatives);
        return pos;
    }

    static JsonObject request(String name, JsonObject source) {
        JsonObject schema = source == null ? type("object") : source.deepCopy();
        if (!schema.has("properties")) schema.add("properties", new JsonObject());
        JsonObject fields = schema.getAsJsonObject("properties");
        if (!fields.has("timeoutMs")) {
            JsonObject timeout = prop("integer", "Optional tool deadline in milliseconds.");
            timeout.addProperty("minimum", 1);
            timeout.addProperty("maximum", 300000);
            fields.add("timeoutMs", timeout);
        }
        String[] required = REQUIRED.get(name);
        if (required != null && !schema.has("required")) schema.add("required", strings(required));
        String[] alternatives = ALTERNATIVES.get(name);
        if (alternatives != null && !schema.has("oneOf") && !schema.has("anyOf")) {
            JsonArray branches = new JsonArray();
            for (String key : alternatives) {
                JsonObject branch = new JsonObject();
                branch.add("required", strings(key));
                branches.add(branch);
            }
            schema.add(name.equals("client.join_world") ? "oneOf" : "anyOf", branches);
        }
        switch (name) {
            case "client.join_world", "client.leave_world" -> {
                boolean join = name.equals("client.join_world");
                JsonObject wait = field(fields, "waitTimeoutMs", "integer");
                wait.addProperty("minimum", 5000);
                wait.addProperty("maximum", join ? 240000 : 120000);
                wait.addProperty("default", join ? 90000 : 30000);
            }
            case "cap.mutate" -> {
                fields.add("pos", position());
                side(fields);
                choices(fields, "kind", "energy", "fluid", "item");
                choices(fields, "op", "get", "receive", "insert", "fill", "extract", "drain", "set_slot", "clear");
            }
            case "interact.fake_player" -> {
                fields.add("pos", position());
                side(fields);
                JsonObject offset = triple("number");
                offset.addProperty("description", "Hit offset inside block, default [0.5,0.5,0.5].");
                fields.add("hitOffset", offset);
                choices(fields, "hand", "main", "off");
                choices(fields, "action", "auto", "use_on_first", "use_item_on", "use_without_item", "use_on", "attack");
            }
            case "world.set_blocks" -> {
                JsonObject blocks = field(fields, "blocks", "array");
                blocks.addProperty("maxItems", 32768);
                blocks.add("items", placement(false));
                fields.add("fill", placement(true));
            }
            case "structure.grab" -> {
                fields.add("from", position());
                fields.add("to", position());
            }
            case "structure.place" -> {
                fields.add("origin", position());
                choices(fields, "source", "file", "template_manager", "vanilla");
                choices(fields, "rotation", "NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90");
                choices(fields, "mirror", "NONE", "LEFT_RIGHT", "FRONT_BACK");
            }
            case "command.run" -> fields.add("pos", position());
            case "eval.java" -> {
                field(fields, "imports", "array").add("items", type("string"));
                choices(fields, "side", "server", "client", "any");
                choices(fields, "mode", "snippet", "class");
            }
            case "eval.js" -> choices(fields, "side", "server", "client", "any");
            case "logs.query", "logs.summary" ->
                    choices(fields, "minLevel", "ALL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF");
        }
        return schema;
    }

    static void validate(String name, JsonObject args) {
        // Rhino availability takes precedence over JS argument errors in the existing tool.
        if (name.equals("eval.js")) return;
        String[] required = REQUIRED.get(name);
        if (required != null) {
            for (String key : required) {
                if (!present(args.get(key))) throw BridgeException.invalidArgument("Missing required field: " + key);
            }
        }
        String[] alternatives = ALTERNATIVES.get(name);
        if (alternatives != null) {
            int count = 0;
            for (String key : alternatives) if (present(args.get(key))) count++;
            if (name.equals("client.join_world") && count != 1) {
                throw BridgeException.invalidArgument("Provide exactly one of 'world' or 'serverAddress'.");
            }
            if (count == 0) throw BridgeException.invalidArgument("Provide at least one of: " + String.join(", ", alternatives));
        }
    }

    private static boolean present(JsonElement value) {
        return value != null && !value.isJsonNull() && (!value.isJsonPrimitive() || !value.getAsString().isBlank());
    }

    private static JsonObject type(String type) {
        JsonObject field = new JsonObject();
        field.addProperty("type", type);
        return field;
    }

    private static JsonObject field(JsonObject properties, String key, String type) {
        if (!properties.has(key)) properties.add(key, type(type));
        return properties.getAsJsonObject(key);
    }

    private static JsonObject triple(String componentType) {
        JsonObject array = type("array");
        array.add("items", type(componentType));
        array.addProperty("minItems", 3);
        array.addProperty("maxItems", 3);
        return array;
    }

    private static JsonObject placement(boolean fill) {
        JsonObject object = type("object");
        JsonObject fields = new JsonObject();
        fields.add("state", prop("string", "Block state string, e.g. minecraft:stone."));
        if (fill) {
            fields.add("from", position());
            fields.add("to", position());
            object.add("required", strings("from", "to", "state"));
        } else {
            fields.add("pos", position());
            fields.add("nbt", prop("string", "Optional block entity SNBT."));
            object.add("required", strings("pos", "state"));
        }
        object.add("properties", fields);
        return object;
    }

    private static void side(JsonObject fields) {
        JsonObject side = field(fields, "side", "string");
        side.add("type", strings("string", "null"));
        JsonArray values = strings("north", "south", "east", "west", "up", "down", "null", "none");
        values.add(JsonNull.INSTANCE);
        side.add("enum", values);
    }

    private static void choices(JsonObject fields, String key, String... values) {
        field(fields, key, "string").add("enum", strings(values));
    }
}
