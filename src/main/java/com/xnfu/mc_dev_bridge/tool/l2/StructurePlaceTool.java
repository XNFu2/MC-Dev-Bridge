package com.xnfu.mc_dev_bridge.tool.l2;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.common.io.ByteStreams;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtException;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * L2 write tool: places a structure from either external {@code structureDir/*.nbt} or vanilla StructureTemplateManager.
 */
public final class StructurePlaceTool implements BridgeTool {
    private static final int MAX_COMPRESSED_BYTES = 16 * 1024 * 1024;
    private static final int MAX_NBT_BYTES = 64 * 1024 * 1024;

    static CompoundTag readStructure(Path path) {
        if (!path.getFileName().toString().endsWith(".nbt")) {
            throw BridgeException.invalidArgument("Expected a compressed .nbt structure.");
        }
        try (var file = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (file.size() > MAX_COMPRESSED_BYTES) {
                throw BridgeException.invalidArgument("Compressed structure exceeds 16 MiB.");
            }
            var input = ByteStreams.limit(Channels.newInputStream(file), MAX_COMPRESSED_BYTES);
            CompoundTag tag = NbtIo.readCompressed(new BufferedInputStream(input), NbtAccounter.create(MAX_NBT_BYTES));
            // StructureTemplate.load materializes the full block list once per palette.
            long blocks = tag.getList("blocks", Tag.TAG_COMPOUND).size();
            long palettes = tag.getList("palettes", Tag.TAG_LIST).size();
            if (Math.max(1, blocks) * Math.max(1, palettes) > StructureGrabTool.MAX_BLOCKS) {
                throw BridgeException.invalidArgument("Structure has too many block entries across palettes.");
            }
            return tag;
        } catch (NoSuchFileException ex) {
            throw BridgeException.notFound("Structure file not found.");
        } catch (NbtException ex) {
            throw BridgeException.invalidArgument("Invalid structure or NBT exceeds the 64 MiB accounting or depth limit.");
        } catch (IOException ex) {
            throw BridgeException.invalidArgument("Unable to read compressed structure file.");
        }
    }

    @Override
    public String canonicalName() {
        return "structure.place";
    }

    @Override
    public String description() {
        return "Place a structure from an external .nbt file (16 MiB compressed, 64 MiB NBT budget) "
                + "or vanilla StructureTemplateManager.";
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
        props.add("dimension", prop("string", "Target dimension."));
        props.add("origin", prop("array", "Origin position [x,y,z]."));
        props.add("name", prop("string", "File name (for source=file) or ResourceLocation (for source=template_manager)."));
        props.add("source", prop("string", "file (default) or template_manager."));
        props.add("rotation", prop("string", "NONE, CLOCKWISE_90, CLOCKWISE_180, COUNTERCLOCKWISE_90."));
        props.add("mirror", prop("string", "NONE, LEFT_RIGHT, FRONT_BACK."));
        props.add("ignoreEntities", prop("boolean", "Ignore template entities (default false)."));
        props.add("flags", prop("integer", "Placement block update flags (default 2 = UPDATE_CLIENTS)."));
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
        String source = WorldSerializeSupport.getStringOrNull(args, "source");
        if (source == null || source.isBlank()) {
            source = "file";
        }
        Rotation rotation = parseRotation(WorldSerializeSupport.getStringOrNull(args, "rotation"));
        Mirror mirror = parseMirror(WorldSerializeSupport.getStringOrNull(args, "mirror"));
        boolean ignoreEntities = WorldSerializeSupport.getBoolean(args, "ignoreEntities", false);
        int flags = WorldSerializeSupport.getInt(args, "flags", Block.UPDATE_CLIENTS);
        BlockPos origin = WorldSerializeSupport.parseBlockPos(args.get("origin"), "origin");

        String finalSource = source.trim().toLowerCase(Locale.ROOT);
        return ctx.scheduler().supplyServer(server -> {
            ctx.checkServerWrite();
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimStr);
            StructureTemplate template;
            if ("template_manager".equals(finalSource) || "vanilla".equals(finalSource)) {
                ResourceLocation id = ResourceLocation.tryParse(name.trim());
                if (id == null) {
                    throw BridgeException.invalidArgument("Invalid structure ResourceLocation: " + name);
                }
                Optional<StructureTemplate> loaded = level.getStructureManager().get(id);
                if (loaded.isEmpty()) {
                    throw BridgeException.notFound("Structure template not found in template manager: " + id);
                }
                template = loaded.get();
            } else if ("file".equals(finalSource)) {
                String fileName = name.endsWith(".nbt") ? name : name + ".nbt";
                Path baseDir = BridgeConfig.resolveSafeGameSubdir(ctx.gameDir(), ctx.settings().structureDir());
                Path filePath = BridgeConfig.resolveSafeChildFile(baseDir, fileName);
                CompoundTag tag = readStructure(filePath);
                template = new StructureTemplate();
                template.load(level.holderLookup(Registries.BLOCK), tag);
            } else {
                throw BridgeException.invalidArgument("Unknown source '" + finalSource + "' (expected file or template_manager).");
            }

            StructurePlaceSettings settings = new StructurePlaceSettings()
                    .setRotation(rotation)
                    .setMirror(mirror)
                    .setIgnoreEntities(ignoreEntities);

            ctx.checkServerWrite();
            boolean placed = template.placeInWorld(level, origin, origin, settings, level.random, flags);
            Vec3i size = template.getSize(rotation);

            JsonObject out = new JsonObject();
            out.addProperty("placed", placed);
            out.addProperty("source", finalSource);
            out.addProperty("name", name);
            out.add("origin", WorldSerializeSupport.posToJson(origin));
            out.add("size", WorldSerializeSupport.posToJson(new BlockPos(size.getX(), size.getY(), size.getZ())));
            return out;
        });
    }

    private static Rotation parseRotation(String val) {
        if (val == null || val.isBlank()) {
            return Rotation.NONE;
        }
        try {
            return Rotation.valueOf(val.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw BridgeException.invalidArgument("Invalid rotation: " + val);
        }
    }

    private static Mirror parseMirror(String val) {
        if (val == null || val.isBlank()) {
            return Mirror.NONE;
        }
        try {
            return Mirror.valueOf(val.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw BridgeException.invalidArgument("Invalid mirror: " + val);
        }
    }

}
