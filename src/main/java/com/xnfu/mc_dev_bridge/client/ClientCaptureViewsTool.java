package com.xnfu.mc_dev_bridge.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Local QA world only. Moves the real player, then restores the saved pose on the same server. */
public final class ClientCaptureViewsTool implements BridgeTool {
    private final AtomicBoolean busy = new AtomicBoolean();

    @Override public String canonicalName() { return "client.capture_views"; }
    @Override public ToolAccessLevel accessLevel() { return ToolAccessLevel.WRITE; }
    @Override public String description() {
        return "Photograph 1-32 views in a private singleplayer world. Requires level 2 permissions, " +
                "creative flight or spectator mode and loaded destinations. Restores player pose and HUD.";
    }

    @Override
    public JsonObject inputSchema() {
        return JsonParser.parseString("""
                {"type":"object","required":["views"],"properties":{
                  "views":{"type":"array","minItems":1,"maxItems":32,"items":{
                    "type":"object","required":["fileName","yaw","pitch"],"properties":{
                      "fileName":{"type":"string","minLength":1},
                      "pos":{"type":"array","minItems":3,"maxItems":3,"items":{"type":"number"},
                             "description":"Player feet [x,y,z]. Defaults to starting position."},
                      "yaw":{"type":"number"},"pitch":{"type":"number","minimum":-90,"maximum":90}
                    }}},
                  "hideGui":{"type":"boolean","default":true},
                  "stableMs":{"type":"integer","minimum":0,"maximum":10000,"default":250},
                  "stableFrames":{"type":"integer","minimum":1,"maximum":120,"default":2},
                  "waitTimeoutMs":{"type":"integer","minimum":100,"maximum":240000,"default":60000}
                }}
                """).getAsJsonObject();
    }

    record View(Path path, Vec3 pos, float yaw, float pitch) {}

    static List<View> views(JsonObject args, ToolContext ctx) {
        if (!args.has("views") || !args.get("views").isJsonArray()
                || args.getAsJsonArray("views").isEmpty() || args.getAsJsonArray("views").size() > 32) {
            throw BridgeException.invalidArgument("views must have 1-32 entries.");
        }
        var views = new ArrayList<View>();
        var paths = new HashSet<Path>();
        for (JsonElement entry : args.getAsJsonArray("views")) {
            if (!entry.isJsonObject()) throw BridgeException.invalidArgument("Expected a view object.");
            JsonObject view = entry.getAsJsonObject();
            Path path = ClientScreenshotTool.resolve(ctx, ClientWaitTool.string(view, "fileName"));
            if (!paths.add(path)) throw BridgeException.invalidArgument("Duplicate view fileName.");
            double yaw = ClientWaitTool.number(view.get("yaw"), "yaw");
            views.add(new View(path, ClientWaitTool.position(view), (float) Math.IEEEremainder(yaw, 360),
                    (float) ClientWaitTool.pitch(view)));
        }
        return views;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        List<View> views = views(args, ctx);
        boolean hideGui = ClientWaitTool.bool(args, "hideGui", true);
        int stableMs = ClientWaitTool.integer(args, "stableMs", 250, 0, 10000);
        int frames = ClientWaitTool.integer(args, "stableFrames", 2, 1, 120);
        int timeout = ClientWaitTool.integer(args, "waitTimeoutMs", 60000, 100, 240000);
        if (stableMs * views.size() >= timeout) {
            throw BridgeException.invalidArgument("waitTimeoutMs must exceed the total stableMs for all views.");
        }
        if (!busy.compareAndSet(false, true)) throw BridgeException.tooManyRequests("View capture already in progress.");

        long deadline = ClientPolling.deadline(timeout);
        try {
            var work = ctx.scheduler().supplyClient(() -> {
                ctx.checkWriteAllowed();
                Minecraft mc = Minecraft.getInstance();
                if (!mc.isSingleplayer() || mc.player == null || mc.level == null) {
                    throw BridgeException.clientUnavailable("Capture requires a private singleplayer world.");
                }
                return new Session(ctx, mc.getSingleplayerServer(), mc.level, mc.player,
                        mc.options.hideGui, deadline);
            }).thenCompose(session -> session.run(views, hideGui, stableMs, frames));
            work.whenComplete((result, error) -> busy.set(false));
            return work;
        } catch (Throwable failure) {
            busy.set(false);
            throw failure;
        }
    }

    private static BridgeException unavailable() {
        return BridgeException.clientUnavailable("Capture requires unchanged, unpaused local gameplay with no screen, " +
                "level 2 permissions and a single flying creative player or spectator.");
    }

    private record Session(ToolContext ctx, IntegratedServer server, ClientLevel level, LocalPlayer player,
                           boolean originalHud, long deadline) {
        private void checkActive() {
            ctx.checkWriteAllowed();
            if (System.nanoTime() - deadline >= 0) throw BridgeException.timeout("View capture timed out.");
        }

        private Minecraft checkClient() {
            checkActive();
            Minecraft mc = Minecraft.getInstance();
            if (mc.getSingleplayerServer() != server || !mc.isSingleplayer() || mc.level != level
                    || mc.player != player || mc.getCameraEntity() != player || mc.isPaused()
                    || mc.screen != null || mc.getOverlay() != null) {
                throw unavailable();
            }
            return mc;
        }

        private CompletableFuture<JsonElement> run(List<View> views, boolean hideGui, int stableMs, int frames) {
            return ctx.scheduler().supplyClient(() -> {
                checkClient();
                return player.getUUID();
            }).thenCompose(uuid -> ctx.scheduler().supplyServer(current -> {
                checkActive();
                if (current != server) throw unavailable();
                ServerPlayer owner = server.getPlayerList().getPlayer(uuid);
                if (owner == null || !owner.level().dimension().equals(level.dimension())) throw unavailable();
                var original = new Pose(owner, owner.serverLevel(), owner.position(), owner.getYRot(), owner.getXRot());
                original.verify(current, server);
                for (View view : views) original.destination(view);
                return original;
            })).thenCompose(original -> {
                JsonArray shots = new JsonArray();
                CompletableFuture<Void> chain = ctx.scheduler().supplyClient(() -> {
                    checkClient().options.hideGui = hideGui;
                    return null;
                });
                for (View view : views) {
                    chain = chain.thenCompose(ignored -> photograph(original, view, stableMs, frames))
                            .thenAccept(shots::add);
                }
                // Complete cleanup even after the request deadline. Do not dispatch into another session.
                return chain.handle((unused, failure) -> restore(original).thenCompose(restored -> {
                    if (failure != null) throw new CompletionException(failure);
                    return confirmRestored(original, shots);
                })).thenCompose(f -> f);
            });
        }

        private CompletableFuture<JsonElement> photograph(Pose original, View view, int stableMs, int frames) {
            return ctx.scheduler().supplyClient(this::checkClient).thenCompose(mc ->
                    ctx.scheduler().supplyServer(current -> {
                        checkActive();
                        original.verify(current, server);
                        Vec3 pos = original.destination(view);
                        original.move(pos, view.yaw, view.pitch);
                        return pos;
                    })).thenCompose(pos -> {
                var target = new ClientWaitTool.Condition(true, "none", null, pos,
                        (double) view.yaw, (double) view.pitch, 0.1, 1);
                var stable = new ClientPolling.Stability(stableMs, frames);
                return ClientPolling.until(ctx, deadline, 25, "Timed out waiting for capture pose.", () -> {
                    checkClient();
                    boolean ready = level.isLoaded(BlockPos.containing(pos)) && target.matches(true, "none",
                            null, player.position(), player.getYRot(), player.getXRot());
                    return stable.matches(ready) ? ClientScreenshotTool.capture(ctx, view.path, false) : null;
                }).thenCompose(future -> future);
            });
        }

        private CompletableFuture<Void> restore(Pose original) {
            var hud = ctx.scheduler().supplyClient(() -> {
                Minecraft.getInstance().options.hideGui = originalHud;
                return true;
            });
            var pose = ctx.scheduler().supplyServer(current -> {
                if (current != server || !original.samePlayer(server)) {
                    throw BridgeException.clientUnavailable("Session changed. Could not restore original pose.");
                }
                original.move(original.pos, original.yaw, original.pitch);
                return true;
            });
            return CompletableFuture.allOf(hud, pose);
        }

        private CompletableFuture<JsonElement> confirmRestored(Pose original, JsonArray shots) {
            var start = new ClientWaitTool.Condition(true, "none", null, original.pos,
                    (double) original.yaw, (double) original.pitch, 0.1, 1);
            return ClientPolling.until(ctx, deadline, 25, "Could not confirm restored pose.", () -> {
                Minecraft mc = checkClient();
                if (mc.options.hideGui != originalHud || !start.matches(true, "none", null,
                        player.position(), player.getYRot(), player.getXRot())) return null;
                JsonObject result = new JsonObject();
                result.addProperty("restored", true);
                result.addProperty("count", shots.size());
                result.add("views", shots);
                return result;
            });
        }
    }

    /** Fields below are inspected only on the owning integrated server's thread. */
    private record Pose(ServerPlayer player, ServerLevel level, Vec3 pos, float yaw, float pitch) {
        boolean samePlayer(IntegratedServer server) {
            return !server.isPublished() && server.getPlayerCount() == 1
                    && server.getPlayerList().getPlayer(player.getUUID()) == player
                    && player.serverLevel() == level && player.isAlive();
        }

        void verify(MinecraftServer current, IntegratedServer expected) {
            if (current != expected || !samePlayer(expected) || !player.hasPermissions(2)
                    || player.getCamera() != player || player.isPassenger()
                    || !(player.isSpectator() || (player.isCreative() && player.getAbilities().flying))) {
                throw unavailable();
            }
        }

        Vec3 destination(View view) {
            Vec3 target = view.pos != null ? view.pos : pos;
            BlockPos block = BlockPos.containing(target);
            if (!level.isInWorldBounds(block) || !level.getWorldBorder().isWithinBounds(block) || !level.isLoaded(block)) {
                throw BridgeException.invalidArgument("View must be within the world border and in a loaded chunk.");
            }
            if (!player.isSpectator() && !level.noCollision(player, player.getBoundingBox().move(target.subtract(player.position())))) {
                throw BridgeException.invalidArgument("View intersects an obstacle.");
            }
            return target;
        }

        void move(Vec3 target, float yaw, float pitch) {
            player.connection.teleport(target.x, target.y, target.z, yaw, pitch);
        }
    }
}
