package com.xnfu.mc_dev_bridge.client;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;

/**
 * L2 client session tool: safely disconnects from the current world/server and returns to the title screen.
 */
public final class ClientLeaveWorldTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "client.leave_world";
    }

    @Override
    public String description() {
        return "Safely save/disconnect from the current singleplayer world or multiplayer server and return to TitleScreen.";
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
        props.add("waitForTitle", prop("boolean", "Wait asynchronously until client level and integrated server are stopped (default true)."));
        props.add("waitTimeoutMs", prop("integer", "Max wait time in milliseconds (default 30000, range 5000..120000)."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        boolean waitForTitle = WorldSerializeSupport.getBoolean(args, "waitForTitle", true);
        int waitTimeoutMs = Math.max(5000, Math.min(WorldSerializeSupport.getInt(args, "waitTimeoutMs", 30000), 120000));
        long startMs = System.currentTimeMillis();

        return ctx.scheduler().supplyClient(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null) {
                JsonObject out = new JsonObject();
                out.addProperty("left", true);
                out.addProperty("alreadyAtTitle", true);
                if (mc.screen != null) {
                    out.addProperty("screenClass", mc.screen.getClass().getName());
                }
                return out;
            }
            return null;
        }).thenCompose(already -> {
            if (already != null) {
                return CompletableFuture.completedFuture((JsonElement) already);
            }
            if (!waitForTitle) {
                return triggerDisconnect(ctx).thenApply(ignored -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("left", false);
                    out.addProperty("disconnecting", true);
                    return (JsonElement) out;
                });
            }
            return disconnectAndWaitAsync(ctx, waitTimeoutMs).thenApply(screenClass -> {
                JsonObject out = new JsonObject();
                out.addProperty("left", true);
                out.addProperty("alreadyAtTitle", false);
                out.addProperty("waitedMs", Math.max(0L, System.currentTimeMillis() - startMs));
                out.addProperty("screenClass", screenClass);
                return (JsonElement) out;
            });
        });
    }

    static CompletableFuture<String> disconnectAndWaitAsync(ToolContext ctx, int waitTimeoutMs) {
        long deadline = ClientPolling.deadline(waitTimeoutMs);
        return triggerDisconnect(ctx).thenCompose(ignored -> ClientPolling.until(ctx, deadline, 200,
                "Timed out waiting to return to the title screen.", () -> {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc.level == null && !ctx.scheduler().isServerAvailable()) {
                        return mc.screen != null ? mc.screen.getClass().getName() : "none";
                    }
                    return null;
                }));
    }

    private static CompletableFuture<Boolean> triggerDisconnect(ToolContext ctx) {
        return ctx.scheduler().supplyClient(() -> {
            ctx.checkWriteAllowed();
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null) {
                return true;
            }
            boolean local = mc.isLocalServer();
            mc.level.disconnect();
            if (local) {
                mc.disconnect(new GenericMessageScreen(Component.translatable("menu.savingLevel")));
            } else {
                mc.disconnect();
            }
            mc.setScreen(new TitleScreen());
            return true;
        });
    }

}
