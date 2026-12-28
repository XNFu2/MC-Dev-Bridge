package com.xnfu.mc_dev_bridge.tool.l1;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.ToolSchemas;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.Inspection;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/**
 * L1 observation tool: inspects BlockState, BlockEntity NBT, and 6-side + null NeoForge capabilities.
 */
public final class WorldInspectTool implements BridgeTool {
    private static final int MAX_BATCH_POSITIONS = 64;

    @Override
    public String canonicalName() {
        return "world.inspect";
    }

    @Override
    public String description() {
        return "Inspect one block or up to 64 positions. Use fields=[\"blockState\"] for fast state-only queries.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();

        JsonObject dim = ToolSchemas.prop("string", "Dimension to inspect.");
        dim.addProperty("default", "minecraft:overworld");
        props.add("dimension", dim);

        props.add("pos", ToolSchemas.position());

        JsonObject positions = ToolSchemas.prop("array", "Batch of up to 64 positions. Takes priority over pos.");
        positions.add("items", ToolSchemas.position());
        positions.addProperty("minItems", 1);
        positions.addProperty("maxItems", MAX_BATCH_POSITIONS);
        props.add("positions", positions);

        JsonObject includeNbt = ToolSchemas.prop("boolean", "Set false to omit NBT regardless of fields.");
        includeNbt.addProperty("default", true);
        props.add("includeNbt", includeNbt);

        JsonObject includeCaps = ToolSchemas.prop("boolean", "Set false to omit capabilities regardless of fields.");
        includeCaps.addProperty("default", true);
        props.add("includeCapabilities", includeCaps);

        props.add("fields", selection(Inspection.FIELDS, false,
                "Output groups. blockEntity covers presence, type and class. Always returns dimension, pos and chunkLoaded."));
        props.add("capabilities", selection(Inspection.CAPABILITIES, false, "Capability types to query (default all)."));
        props.add("sides", selection(Inspection.SIDES, true, "Only query these faces. null is the unsided capability."));
        JsonObject format = choices(Inspection.NBT_FORMATS, false);
        format.addProperty("default", "both");
        props.add("nbtFormat", format);
        props.add("slotOffset", integer(0, Integer.MAX_VALUE, "First physical item slot to inspect (default 0)."));
        props.add("slotLimit", integer(1, Inspection.MAX_SLOT_LIMIT,
                "Physical slots per handler before excluding empty slots (default all). Read nextSlotOffset to continue."));
        JsonObject skip = ToolSchemas.prop("boolean", "Omit empty slots while preserving physical slot numbers.");
        skip.addProperty("default", false);
        props.add("skipEmptySlots", skip);
        schema.add("properties", props);
        return schema;
    }

    private static JsonObject integer(int min, int max, String description) {
        JsonObject prop = ToolSchemas.prop("integer", description);
        prop.addProperty("minimum", min);
        prop.addProperty("maximum", max);
        return prop;
    }

    private static JsonObject choices(List<String> entries, boolean nullable) {
        JsonObject prop = new JsonObject();
        JsonArray values = ToolSchemas.strings(entries.toArray(String[]::new));
        if (nullable) {
            prop.add("type", ToolSchemas.strings("string", "null"));
            values.add(com.google.gson.JsonNull.INSTANCE);
        } else {
            prop.addProperty("type", "string");
        }
        prop.add("enum", values);
        return prop;
    }

    private static JsonObject selection(List<String> entries, boolean nullable, String description) {
        JsonObject prop = ToolSchemas.prop("array", description);
        prop.addProperty("minItems", 1);
        prop.addProperty("maxItems", entries.size());
        prop.addProperty("uniqueItems", true);
        prop.add("items", choices(entries, nullable));
        return prop;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        JsonElement dimension = args.get("dimension");
        if (dimension != null && !dimension.isJsonNull()
                && (!dimension.isJsonPrimitive() || !dimension.getAsJsonPrimitive().isString())) {
            throw BridgeException.invalidArgument("dimension must be a string.");
        }
        String dimStr = WorldSerializeSupport.getStringOrNull(args, "dimension");
        boolean batch = args.has("positions");
        if (!batch && !args.has("pos")) {
            throw BridgeException.invalidArgument("Provide either 'pos' or 'positions'.");
        }
        Inspection options = Inspection.fromArgs(args);
        BlockPos[] positions;
        if (batch) {
            if (!args.get("positions").isJsonArray()) {
                throw BridgeException.invalidArgument("positions must be an array.");
            }
            JsonArray input = args.getAsJsonArray("positions");
            if (input.isEmpty() || input.size() > MAX_BATCH_POSITIONS) {
                throw BridgeException.invalidArgument("Provide 1.." + MAX_BATCH_POSITIONS + " positions.");
            }
            positions = new BlockPos[input.size()];
            for (int i = 0; i < input.size(); i++) {
                positions[i] = WorldSerializeSupport.parseBlockPos(input.get(i), "positions[" + i + "]");
            }
        } else {
            positions = new BlockPos[]{WorldSerializeSupport.parseBlockPos(args.get("pos"), "pos")};
        }

        return ctx.scheduler().supplyServer(server -> {
            ctx.checkServerSession();
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimStr);
            if (!batch) return WorldSerializeSupport.inspectBlock(level, positions[0], options);

            // A multiblock can use the same position for multiple roles. Preserve order and multiplicity.
            var byPosition = new HashMap<BlockPos, JsonObject>();
            JsonArray results = new JsonArray();
            for (BlockPos pos : positions) {
                ctx.checkActive();
                results.add(byPosition.computeIfAbsent(pos, p -> WorldSerializeSupport.inspectBlock(level, p, options)));
            }
            JsonObject out = new JsonObject();
            out.addProperty("count", results.size());
            out.add("blocks", results);
            return out;
        });
    }
}
