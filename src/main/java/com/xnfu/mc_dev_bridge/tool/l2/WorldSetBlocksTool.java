package com.xnfu.mc_dev_bridge.tool.l2;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * L2 write tool: sets individual blocks or fills a region, with optional BlockEntity NBT.
 */
public final class WorldSetBlocksTool implements BridgeTool {
    static final int MAX_BLOCKS = 32768;

    static void checkVolume(BlockPos from, BlockPos to) {
        long width = Math.abs((long) to.getX() - from.getX()) + 1;
        long height = Math.abs((long) to.getY() - from.getY()) + 1;
        long depth = Math.abs((long) to.getZ() - from.getZ()) + 1;
        // Check each factor before multiplying. Coordinates may span the entire int range.
        if (width > MAX_BLOCKS || height > MAX_BLOCKS || depth > MAX_BLOCKS || width * height * depth > MAX_BLOCKS) {
            throw BridgeException.invalidArgument("Fill volume exceeds max limit (" + MAX_BLOCKS + ").");
        }
    }

    @Override
    public String canonicalName() {
        return "world.set_blocks";
    }

    @Override
    public String description() {
        return "Place individual blocks (with optional BlockEntity SNBT) or fill a rectangular volume.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.WRITE;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("dimension", prop("string", "Target dimension (default minecraft:overworld)."));
        props.add("blocks", prop("array", "List of {pos, state, nbt?} objects."));
        props.add("fill", prop("object", "Volume fill object {from, to, state}."));
        props.add("flags", prop("integer", "Level.setBlock update flags (default 3 = UPDATE_ALL)."));
        props.add("requireLoaded", prop("boolean", "Refuse edits touching unloaded chunks to prevent sync chunk loading (default true)."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String dimStr = WorldSerializeSupport.getStringOrNull(args, "dimension");
        int flags = WorldSerializeSupport.getInt(args, "flags", Block.UPDATE_ALL);
        boolean requireLoaded = WorldSerializeSupport.getBoolean(args, "requireLoaded", true);
        boolean hasBlocks = args.has("blocks") && args.get("blocks").isJsonArray();
        boolean hasFill = args.has("fill") && args.get("fill").isJsonObject();
        if (!hasFill && (!hasBlocks || args.getAsJsonArray("blocks").isEmpty())) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Provide 'blocks' and/or 'fill'."));
        }
        if (hasBlocks && args.getAsJsonArray("blocks").size() > MAX_BLOCKS) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Block list size exceeds max limit (" + MAX_BLOCKS + ")."));
        }

        return ctx.scheduler().supplyServer(server -> {
            ctx.checkServerWrite();
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimStr);
            int placed = 0;
            JsonArray errors = new JsonArray();

            if (hasFill) {
                JsonObject fill = args.getAsJsonObject("fill");
                BlockPos from = WorldSerializeSupport.parseBlockPos(fill.get("from"), "fill.from");
                BlockPos to = WorldSerializeSupport.parseBlockPos(fill.get("to"), "fill.to");
                String stateStr = WorldSerializeSupport.getStringOrNull(fill, "state");
                if (stateStr == null || stateStr.isBlank()) {
                    throw BridgeException.invalidArgument("fill.state is required.");
                }
                int minX = Math.min(from.getX(), to.getX());
                int minY = Math.min(from.getY(), to.getY());
                int minZ = Math.min(from.getZ(), to.getZ());
                int maxX = Math.max(from.getX(), to.getX());
                int maxY = Math.max(from.getY(), to.getY());
                int maxZ = Math.max(from.getZ(), to.getZ());
                checkVolume(from, to);
                if (!level.isInWorldBounds(from) || !level.isInWorldBounds(to)) {
                    throw BridgeException.invalidArgument("Fill extends outside the world bounds.");
                }
                if (requireLoaded) {
                    int minChunkX = minX >> 4;
                    int maxChunkX = maxX >> 4;
                    int minChunkZ = minZ >> 4;
                    int maxChunkZ = maxZ >> 4;
                    for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                            if (!level.hasChunk(cx, cz)) {
                                throw BridgeException.invalidArgument(
                                        "Target chunk (" + cx + ", " + cz + ") is not loaded (set requireLoaded=false to force)."
                                );
                            }
                        }
                    }
                }
                BlockStateParser.BlockResult parsed = parseBlockState(level, stateStr);
                BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
                for (int x = minX; x <= maxX; x++) {
                    for (int y = minY; y <= maxY; y++) {
                        for (int z = minZ; z <= maxZ; z++) {
                            if ((placed & 255) == 0) ctx.checkServerWrite();
                            cursor.set(x, y, z);
                            if (!level.setBlock(cursor, parsed.blockState(), flags) && !level.getBlockState(cursor).equals(parsed.blockState())) {
                                throw BridgeException.invalidArgument("Block placement rejected at " + cursor);
                            }
                            if (parsed.nbt() != null) {
                                applyNbt(level, cursor, parsed.nbt());
                            }
                            placed++;
                        }
                    }
                }
            }

            if (hasBlocks) {
                JsonArray list = args.getAsJsonArray("blocks");
                for (int i = 0; i < list.size(); i++) {
                    if ((i & 255) == 0) ctx.checkServerWrite();
                    else ctx.checkActive();
                    try {
                        JsonObject item = list.get(i).getAsJsonObject();
                        BlockPos pos = WorldSerializeSupport.parseBlockPos(item.get("pos"), "blocks[" + i + "].pos");
                        if (!level.isInWorldBounds(pos)) {
                            throw BridgeException.invalidArgument("Position outside the world bounds: " + pos);
                        }
                        if (requireLoaded && !level.isLoaded(pos)) {
                            throw BridgeException.invalidArgument("Target chunk is not loaded at " + pos);
                        }
                        String stateStr = WorldSerializeSupport.getStringOrNull(item, "state");
                        if (stateStr == null || stateStr.isBlank()) {
                            throw BridgeException.invalidArgument("blocks[" + i + "].state is required.");
                        }
                        BlockStateParser.BlockResult parsed = parseBlockState(level, stateStr);
                        BlockState state = parsed.blockState();
                        CompoundTag nbt = parsed.nbt();
                        String explicitNbt = WorldSerializeSupport.getStringOrNull(item, "nbt");
                        if (explicitNbt != null && !explicitNbt.isBlank()) {
                            CompoundTag parsedExplicit = TagParser.parseTag(explicitNbt);
                            if (nbt == null) {
                                nbt = parsedExplicit;
                            } else {
                                nbt.merge(parsedExplicit);
                            }
                        }
                        if (!level.setBlock(pos, state, flags) && !level.getBlockState(pos).equals(state)) {
                            throw BridgeException.invalidArgument("Block placement rejected at " + pos);
                        }
                        if (nbt != null) {
                            applyNbt(level, pos, nbt);
                        }
                        placed++;
                    } catch (Exception ex) {
                        JsonObject err = new JsonObject();
                        err.addProperty("index", i);
                        err.addProperty("message", ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                        errors.add(err);
                    }
                }
            }

            JsonObject out = new JsonObject();
            out.addProperty("dimension", level.dimension().location().toString());
            out.addProperty("placed", placed);
            out.add("errors", errors);
            return out;
        });
    }

    private static BlockStateParser.BlockResult parseBlockState(ServerLevel level, String raw) {
        try {
            return BlockStateParser.parseForBlock(level.holderLookup(Registries.BLOCK), new StringReader(raw), true);
        } catch (CommandSyntaxException ex) {
            throw BridgeException.invalidArgument("Invalid block state '" + raw + "': " + ex.getMessage());
        }
    }

    private static void applyNbt(ServerLevel level, BlockPos pos, CompoundTag nbt) {
        BlockEntity be = level.getBlockEntity(pos);
        if (be != null) {
            CompoundTag copy = nbt.copy();
            copy.putInt("x", pos.getX());
            copy.putInt("y", pos.getY());
            copy.putInt("z", pos.getZ());
            be.loadWithComponents(copy, level.registryAccess());
            be.setChanged();
            level.sendBlockUpdated(pos, level.getBlockState(pos), level.getBlockState(pos), Block.UPDATE_ALL);
        }
    }

}
