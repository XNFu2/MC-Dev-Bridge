package com.xnfu.mc_dev_bridge.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;

/**
 * L1 client observation tool: lists local singleplayer saves and current session status.
 */
public final class ClientWorldsTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "client.worlds";
    }

    @Override
    public String description() {
        return "List local singleplayer worlds in saves/ and report the current client session/screen state.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        return WorldSerializeSupport.emptyObjectSchema();
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        return ctx.scheduler().supplyClient(() -> Minecraft.getInstance().getLevelSource())
                .thenCompose(ClientWorldsTool::summaries)
                .thenCompose(summaries -> ctx.scheduler().supplyClient(() -> {
                    ctx.checkActive();
                    return list(Minecraft.getInstance(), summaries);
                }));
    }

    static CompletableFuture<List<LevelSummary>> summaries(LevelStorageSource source) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return source.findLevelCandidates();
            } catch (Exception ex) {
                throw BridgeException.internalError("Failed to list local worlds: " + ex.getMessage(), ex);
            }
        }).thenCompose(source::loadLevelSummaries);
    }

    private static JsonObject list(Minecraft mc, List<LevelSummary> summaries) {
        JsonArray worlds = new JsonArray();
        for (LevelSummary s : summaries.stream().sorted(Comparator.comparingLong(LevelSummary::getLastPlayed).reversed()).toList()) {
            JsonObject item = new JsonObject();
            item.addProperty("levelId", s.getLevelId());
            item.addProperty("levelName", s.getLevelName());
            item.addProperty("lastPlayed", s.getLastPlayed());
            item.addProperty("gameMode", s.getGameMode().getName());
            item.addProperty("hardcore", s.isHardcore());
            item.addProperty("cheatsEnabled", s.hasCommands());
            item.addProperty("versionName", s.getWorldVersionName().getString());
            item.addProperty("compatible", s.isCompatible());
            item.addProperty("locked", s.isLocked());
            item.addProperty("experimental", s.isExperimental());
            worlds.add(item);
        }

        JsonObject out = new JsonObject();
        out.addProperty("inWorld", mc.level != null && mc.player != null);
        if (mc.screen != null) {
            out.addProperty("screenClass", mc.screen.getClass().getName());
        }
        IntegratedServer sp = mc.getSingleplayerServer();
        if (sp != null) {
            out.addProperty("currentWorldName", sp.getWorldData().getLevelName());
            out.addProperty("currentLevelId", sp.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                    .normalize().getParent() != null
                    ? sp.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).normalize().getFileName().toString()
                    : "");
        }
        out.addProperty("count", worlds.size());
        out.add("worlds", worlds);
        return out;
    }
}
