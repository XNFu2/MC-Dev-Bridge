package com.xnfu.mc_dev_bridge.tool.l2;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.security.SafeGamePaths;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * L2 write tool: captures a world region into a vanilla-compatible compressed {@code .nbt} structure file.
 */
public final class StructureGrabTool implements BridgeTool {
    static final int MAX_BLOCKS = 262144;

    static Vec3i checkedSize(BlockPos from, BlockPos to) {
        long x = Math.abs((long) to.getX() - from.getX()) + 1;
        long y = Math.abs((long) to.getY() - from.getY()) + 1;
        long z = Math.abs((long) to.getZ() - from.getZ()) + 1;
        if (x > MAX_BLOCKS || y > MAX_BLOCKS || z > MAX_BLOCKS || x * y * z > MAX_BLOCKS) {
            throw BridgeException.invalidArgument("Structure capture exceeds " + MAX_BLOCKS + " blocks.");
        }
        return new Vec3i((int) x, (int) y, (int) z);
    }

    @Override
    public String canonicalName() {
        return "structure.grab";
    }

    @Override
    public String description() {
        return "Capture up to " + MAX_BLOCKS + " blocks into a vanilla-compatible .nbt file inside structureDir.";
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
        props.add("dimension", prop("string", "Source dimension."));
        props.add("from", prop("array", "Corner A [x,y,z]."));
        props.add("to", prop("array", "Corner B [x,y,z]."));
        props.add("name", prop("string", "Output template name (saved as <structureDir>/<name>.nbt)."));
        props.add("includeEntities", prop("boolean", "Include entities in the template (default false)."));
        props.add("author", prop("string", "Optional author metadata."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String dimStr = WorldSerializeSupport.getStringOrNull(args, "dimension");
        String name = WorldSerializeSupport.getStringOrNull(args, "name");
        if (name == null || name.isBlank()) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Missing required field: name"));
        }
        boolean includeEntities = WorldSerializeSupport.getBoolean(args, "includeEntities", false);
        String author = WorldSerializeSupport.getStringOrNull(args, "author");

        String fileName = name.endsWith(".nbt") ? name : name + ".nbt";
        Path baseDir = BridgeConfig.resolveSafeGameSubdir(ctx.gameDir(), ctx.settings().structureDir());
        Path target = BridgeConfig.resolveSafeChildFile(baseDir, fileName);

        BlockPos from = WorldSerializeSupport.parseBlockPos(args.get("from"), "from");
        BlockPos to = WorldSerializeSupport.parseBlockPos(args.get("to"), "to");

        BlockPos origin = new BlockPos(
                Math.min(from.getX(), to.getX()),
                Math.min(from.getY(), to.getY()),
                Math.min(from.getZ(), to.getZ())
        );
        Vec3i size = checkedSize(from, to);

        return ctx.scheduler().supplyServer(server -> {
            ctx.checkServerWrite();
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimStr);
            if (!level.isInWorldBounds(from) || !level.isInWorldBounds(to)) {
                throw BridgeException.invalidArgument("Structure extends outside world bounds.");
            }
            StructureTemplate template = new StructureTemplate();
            template.fillFromWorld(level, origin, size, includeEntities, Blocks.STRUCTURE_VOID);
            if (author != null && !author.isBlank()) {
                template.setAuthor(author);
            }
            CompoundTag tag = template.save(new CompoundTag());
            ctx.checkServerWrite();
            try {
                SafeGamePaths.writeAtomically(ctx.gameDir(), target,
                        output -> NbtIo.writeCompressed(tag, output), ctx::checkServerWrite);
            } catch (IOException ex) {
                throw BridgeException.internalError("Failed to write structure file.", ex);
            }

            JsonObject out = new JsonObject();
            out.addProperty("path", target.toAbsolutePath().normalize().toString().replace('\\', '/'));
            out.add("origin", WorldSerializeSupport.posToJson(origin));
            out.add("size", WorldSerializeSupport.posToJson(new BlockPos(size.getX(), size.getY(), size.getZ())));
            out.addProperty("volume", (long) size.getX() * size.getY() * size.getZ());
            out.addProperty("includeEntities", includeEntities);
            return out;
        });
    }

}
