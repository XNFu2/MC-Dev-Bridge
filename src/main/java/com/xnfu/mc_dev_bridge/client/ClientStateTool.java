package com.xnfu.mc_dev_bridge.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * L1 client observation tool: crosshair raycast, current GUI screen class, FPS, and player state.
 */
public final class ClientStateTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "client.state";
    }

    @Override
    public String description() {
        return "Inspect client state including active GUI Screen class, crosshair raycast, FPS, and local player info.";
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
        return ctx.scheduler().supplyClient(() -> {
            Minecraft mc = Minecraft.getInstance();
            JsonObject out = new JsonObject();
            out.addProperty("fps", mc.getFps());
            out.addProperty("inWorld", mc.level != null && mc.player != null);
            out.addProperty("isPaused", mc.isPaused());
            out.addProperty("windowWidth", mc.getWindow().getWidth());
            out.addProperty("windowHeight", mc.getWindow().getHeight());
            out.addProperty("guiScale", mc.getWindow().getGuiScale());
            out.addProperty("hideGui", mc.options.hideGui);

            if (mc.screen != null) {
                JsonObject screen = new JsonObject();
                screen.addProperty("className", mc.screen.getClass().getName());
                screen.addProperty("title", mc.screen.getTitle().getString());
                out.add("screen", screen);
            }

            LocalPlayer player = mc.player;
            if (player != null && mc.level != null) {
                JsonObject p = new JsonObject();
                p.addProperty("name", player.getGameProfile().getName());
                p.addProperty("dimension", mc.level.dimension().location().toString());
                JsonArray pos = new JsonArray();
                pos.add(player.getX());
                pos.add(player.getY());
                pos.add(player.getZ());
                p.add("pos", pos);
                p.addProperty("yaw", player.getYRot());
                p.addProperty("pitch", player.getXRot());
                p.addProperty("health", player.getHealth());
                p.addProperty("mainHandItem", BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()).toString());
                p.add("mainHand", WorldSerializeSupport.serializeItemStack(player.getMainHandItem(), mc.level.registryAccess()));
                p.add("offHand", WorldSerializeSupport.serializeItemStack(player.getOffhandItem(), mc.level.registryAccess()));
                if (player.containerMenu != null) {
                    p.addProperty("containerMenuClass", player.containerMenu.getClass().getName());
                }
                out.add("player", p);
            }

            HitResult hit = mc.hitResult;
            if (hit != null) {
                JsonObject h = new JsonObject();
                h.addProperty("type", hit.getType().name());
                JsonArray loc = new JsonArray();
                loc.add(hit.getLocation().x);
                loc.add(hit.getLocation().y);
                loc.add(hit.getLocation().z);
                h.add("location", loc);
                if (hit instanceof BlockHitResult bhr && mc.level != null) {
                    h.add("blockPos", WorldSerializeSupport.posToJson(bhr.getBlockPos()));
                    h.addProperty("side", bhr.getDirection().getSerializedName());
                    h.addProperty("inside", bhr.isInside());
                    h.add("blockState", WorldSerializeSupport.serializeBlockState(mc.level.getBlockState(bhr.getBlockPos())));
                } else if (hit instanceof EntityHitResult ehr) {
                    h.addProperty("entityClass", ehr.getEntity().getClass().getName());
                    h.addProperty("entityType", BuiltInRegistries.ENTITY_TYPE.getKey(ehr.getEntity().getType()).toString());
                    h.addProperty("entityUuid", ehr.getEntity().getStringUUID());
                    h.addProperty("entityName", ehr.getEntity().getName().getString());
                }
                out.add("hitResult", h);
            }
            return out;
        });
    }
}
