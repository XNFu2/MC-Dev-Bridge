package com.xnfu.mc_dev_bridge.client;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.BackupConfirmScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DatapackLoadFailureScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.RecoverWorldDataScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;

/**
 * L2 client session tool: joins a singleplayer world or multiplayer server directly via public Minecraft APIs
 * without simulating mouse clicks or stealing window focus.
 */
public final class ClientJoinWorldTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "client.join_world";
    }

    @Override
    public String description() {
        return "Join a singleplayer save (by levelId or display levelName) or a multiplayer server without mouse automation.";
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
        props.add("world", prop("string", "Singleplayer save folder levelId or display levelName."));
        props.add("serverAddress", prop("string", "Multiplayer address (host or host:port). Requires security.enableMultiplayerJoin."));
        props.add("serverName", prop("string", "Optional display label for multiplayer ServerData."));
        props.add("waitForReady", prop("boolean", "Wait asynchronously until player is inside the world (default true)."));
        props.add("waitTimeoutMs", prop("integer", "Max wait time in milliseconds (default 90000, range 5000..240000)."));
        var confirm = prop("boolean", "Skip the known singleplayer backup prompt only. Other confirmations require user action.");
        confirm.addProperty("default", false);
        props.add("autoConfirmExperimental", confirm);
        props.add("leaveCurrentIfNeeded", prop("boolean", "Disconnect from the current world first if already in another world (default false)."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String worldParam = trimToNull(WorldSerializeSupport.getStringOrNull(args, "world"));
        String serverAddrParam = trimToNull(WorldSerializeSupport.getStringOrNull(args, "serverAddress"));
        String serverNameParam = trimToNull(WorldSerializeSupport.getStringOrNull(args, "serverName"));
        boolean waitForReady = WorldSerializeSupport.getBoolean(args, "waitForReady", true);
        int waitTimeoutMs = Math.max(5000, Math.min(WorldSerializeSupport.getInt(args, "waitTimeoutMs", 90000), 240000));
        boolean autoConfirm = explicitFlag(args, "autoConfirmExperimental");
        boolean leaveCurrent = explicitFlag(args, "leaveCurrentIfNeeded");

        if ((worldParam == null) == (serverAddrParam == null)) {
            return CompletableFuture.failedFuture(
                    BridgeException.invalidArgument("Provide exactly one of 'world' or 'serverAddress'.")
            );
        }

        boolean isSingleplayer = worldParam != null;
        checkJoinAllowed(ctx, isSingleplayer);
        if (!isSingleplayer && autoConfirm) {
            throw BridgeException.invalidArgument("Backup confirmation is only available for local saves.");
        }
        String mode = isSingleplayer ? "singleplayer" : "multiplayer";
        long startMs = System.currentTimeMillis();
        long deadline = ClientPolling.deadline(waitTimeoutMs);

        // Level summaries involve disk I/O. Do not wait for them on the render thread.
        CompletableFuture<LevelResolution> target = isSingleplayer
                ? ctx.scheduler().supplyClient(() -> Minecraft.getInstance().getLevelSource())
                        .thenCompose(source -> resolveSingleplayerLevel(source, worldParam))
                : CompletableFuture.completedFuture(new LevelResolution(serverAddrParam,
                        serverNameParam != null ? serverNameParam : serverAddrParam));

        return target.thenCompose(resolved -> ctx.scheduler().supplyClient(() -> {
            checkJoinAllowed(ctx, isSingleplayer);
            if (waitForReady && System.nanoTime() - deadline >= 0) {
                throw BridgeException.timeout("World lookup exceeded waitTimeoutMs.");
            }
            Minecraft mc = Minecraft.getInstance();
            String resolvedId = resolved.levelId;
            String resolvedName = resolved.levelName;
            if (isSingleplayer) {
                IntegratedServer sp = mc.getSingleplayerServer();
                if (mc.level != null && mc.player != null && sp != null) {
                    String activeId = sp.getWorldPath(LevelResource.ROOT).normalize().getFileName().toString();
                    if (activeId.equals(resolvedId)) {
                        return new StartOutcome(true, false, resolvedId, resolvedName, buildInWorldPayload(mc, mode, resolvedId, resolvedName, List.of(), 0L, true));
                    }
                }
            }

            boolean needLeave = mc.level != null;
            if (needLeave && !leaveCurrent) {
                throw new BridgeException(
                        "ALREADY_IN_WORLD",
                        409,
                        "Client is already in a world. Pass leaveCurrentIfNeeded=true or call client.leave_world first."
                );
            }
            return new StartOutcome(false, needLeave, resolvedId, resolvedName, null);
        })).thenCompose(outcome -> {
            if (outcome.alreadyInTarget) {
                return CompletableFuture.completedFuture((JsonElement) outcome.immediateResult);
            }

            CompletableFuture<Void> readyToJoin;
            if (outcome.needLeave) {
                readyToJoin = ClientLeaveWorldTool.disconnectAndWaitAsync(ctx, 30000).thenApply(v -> null);
            } else {
                readyToJoin = CompletableFuture.completedFuture(null);
            }

            return readyToJoin.thenCompose(ignored -> ctx.scheduler().supplyClient(() -> {
                checkJoinAllowed(ctx, isSingleplayer);
                if (waitForReady && System.nanoTime() - deadline >= 0) {
                    throw BridgeException.timeout("World switch exceeded waitTimeoutMs.");
                }
                Minecraft mc = Minecraft.getInstance();
                if (isSingleplayer) {
                    BridgeConfig.resolveSafeGameSubdir(mc.getLevelSource().getBaseDir(), outcome.resolvedId);
                    mc.createWorldOpenFlows().openWorld(outcome.resolvedId, () -> mc.setScreen(new TitleScreen()));
                } else {
                    ServerData serverData = new ServerData(outcome.resolvedName, outcome.resolvedId, ServerData.Type.OTHER);
                    ServerAddress addr = ServerAddress.parseString(outcome.resolvedId);
                    ConnectScreen.startConnecting(new JoinMultiplayerScreen(new TitleScreen()), mc, addr, serverData, true, null);
                }
                return true;
            })).thenCompose(started -> {
                if (!waitForReady) {
                    JsonObject out = new JsonObject();
                    out.addProperty("entered", false);
                    out.addProperty("joining", true);
                    out.addProperty("mode", mode);
                    out.addProperty("worldId", outcome.resolvedId);
                    out.addProperty("worldName", outcome.resolvedName);
                    return CompletableFuture.completedFuture((JsonElement) out);
                }
                return pollUntilJoined(ctx, mode, outcome.resolvedId, outcome.resolvedName, autoConfirm, deadline, startMs);
            });
        });
    }

    private static CompletableFuture<JsonElement> pollUntilJoined(
            ToolContext ctx,
            String mode,
            String worldId,
            String worldName,
            boolean autoConfirm,
            long deadline,
            long startMs
    ) {
        Set<Screen> handledScreens = Collections.newSetFromMap(new IdentityHashMap<>());
        List<String> autoConfirmedScreens = new ArrayList<>();
        return ClientPolling.until(ctx, deadline, 250, "Timed out waiting to enter '" + worldId + "'.", () -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null && mc.player != null) {
                var server = mc.getSingleplayerServer();
                if (mode.equals("singleplayer") && (server == null
                        || !server.getWorldPath(LevelResource.ROOT).normalize().getFileName().toString().equals(worldId))) {
                    throw new BridgeException("JOIN_FAILED", 409, "The active save differs from the requested save.");
                }
                return buildInWorldPayload(
                        mc, mode, worldId, worldName, autoConfirmedScreens,
                        System.currentTimeMillis() - startMs, false
                );
            }

            Screen screen = mc.screen;
            if (screen != null) {
                if (screen instanceof DisconnectedScreen
                        || screen instanceof AlertScreen
                        || screen instanceof DatapackLoadFailureScreen
                        || screen instanceof RecoverWorldDataScreen) {
                    String detail = screen.getClass().getName() + " (" + screen.getTitle().getString() + ")";
                    throw new BridgeException("JOIN_FAILED", 409, "World join halted at screen: " + detail);
                }

                if (screen instanceof BackupConfirmScreen || screen instanceof ConfirmScreen) {
                    Button targetBtn = autoConfirm && screen instanceof BackupConfirmScreen ? findConfirmButton(screen) : null;
                    if (targetBtn == null) {
                        throw new BridgeException("CONFIRMATION_REQUIRED", 409,
                                "Join paused for manual confirmation. Check the client before sending any more actions.");
                    }
                    if (targetBtn.active && handledScreens.add(screen)) {
                        autoConfirmedScreens.add(screen.getClass().getSimpleName());
                        ctx.checkWriteAllowed();
                        targetBtn.onPress();
                    }
                }
            }
            return null;
        });
    }

    private static Button findConfirmButton(Screen screen) {
        for (GuiEventListener child : screen.children()) {
            if (child instanceof Button b
                    && b.getMessage().getContents() instanceof TranslatableContents tc
                    && "selectWorld.backupJoinSkipButton".equals(tc.getKey())) {
                return b;
            }
        }
        return null;
    }

    static boolean explicitFlag(JsonObject args, String field) {
        if (!args.has(field)) return false;
        var value = args.get(field);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw BridgeException.invalidArgument(field + " must be a boolean.");
        }
        return value.getAsBoolean();
    }

    private static void checkJoinAllowed(ToolContext ctx, boolean local) {
        ctx.checkWriteAllowed();
        if (!local && !ctx.currentSettings().security().enableMultiplayerJoin()) {
            throw BridgeException.toolDisabled("Multiplayer connections require security.enableMultiplayerJoin=true.");
        }
    }

    private static CompletableFuture<LevelResolution> resolveSingleplayerLevel(LevelStorageSource source, String query) {
        return ClientWorldsTool.summaries(source).thenApply(list -> {
            LevelResolution match = findWorld(list, query);
            // Never pass a path supplied by a tool caller to the world loader.
            BridgeConfig.resolveSafeGameSubdir(source.getBaseDir(), match.levelId());
            return match;
        });
    }

    private static LevelResolution findWorld(List<LevelSummary> list, String query) {
        List<LevelSummary> matches = new ArrayList<>();
        for (LevelSummary s : list) {
            if (s.getLevelId().equals(query)) {
                return new LevelResolution(s.getLevelId(), s.getLevelName());
            }
            if (s.getLevelName().equalsIgnoreCase(query) || s.getLevelId().equalsIgnoreCase(query)) {
                matches.add(s);
            }
        }
        if (matches.isEmpty()) {
            throw BridgeException.notFound("Singleplayer world not found: '" + query + "'. Call client.worlds to list available saves.");
        }
        if (matches.size() > 1) {
            StringBuilder ids = new StringBuilder();
            for (int i = 0; i < matches.size(); i++) {
                if (i > 0) ids.append(", ");
                ids.append(matches.get(i).getLevelId());
            }
            throw BridgeException.invalidArgument("Ambiguous world display name '" + query + "'. Specify levelId: " + ids);
        }
        return new LevelResolution(matches.get(0).getLevelId(), matches.get(0).getLevelName());
    }

    private static JsonObject buildInWorldPayload(
            Minecraft mc,
            String mode,
            String worldId,
            String worldName,
            List<String> autoConfirmedScreens,
            long waitedMs,
            boolean alreadyInWorld
    ) {
        JsonObject out = new JsonObject();
        out.addProperty("entered", true);
        out.addProperty("alreadyInWorld", alreadyInWorld);
        out.addProperty("mode", mode);
        out.addProperty("worldId", worldId);
        out.addProperty("worldName", worldName);
        out.addProperty("waitedMs", Math.max(0L, waitedMs));
        out.addProperty("serverAvailable", mc.getSingleplayerServer() != null);
        if (mc.level != null) {
            out.addProperty("dimension", mc.level.dimension().location().toString());
        }
        if (mc.player != null) {
            JsonArray pos = new JsonArray();
            pos.add(mc.player.getX());
            pos.add(mc.player.getY());
            pos.add(mc.player.getZ());
            out.add("playerPos", pos);
        }
        JsonArray confirmed = new JsonArray();
        for (String s : autoConfirmedScreens) {
            confirmed.add(s);
        }
        out.add("autoConfirmedScreens", confirmed);
        return out;
    }

    private static String trimToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }


    private record LevelResolution(String levelId, String levelName) {
    }

    private record StartOutcome(
            boolean alreadyInTarget,
            boolean needLeave,
            String resolvedId,
            String resolvedName,
            JsonObject immediateResult
    ) {
    }
}
