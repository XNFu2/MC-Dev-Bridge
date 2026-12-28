package com.xnfu.mc_dev_bridge.tool.l2;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;

/**
 * L2 write tool: simulates player block interactions using NeoForge FakePlayerFactory.
 * Executes the full {@code onItemUseFirst -> useItemOn -> useWithoutItem -> useOn} chain by default
 * so tools such as Immersive Engineering Engineer's Hammer form multiblocks properly.
 */
public final class InteractFakePlayerTool implements BridgeTool {
    private static final GameProfile DEV_PROFILE = new GameProfile(
            UUID.fromString("87d1c6ab-16a3-4d9d-9f48-34f467c7e201"),
            "[MCDevBridge]"
    );

    @Override
    public String canonicalName() {
        return "interact.fake_player";
    }

    @Override
    public String description() {
        return "Simulate a FakePlayer interaction (full onItemUseFirst -> useItemOn -> useWithoutItem -> useOn chain).";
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
        props.add("pos", prop("array", "Target block position [x,y,z]."));
        props.add("side", prop("string", "Face to click (default up)."));
        props.add("hitOffset", prop("array", "Optional [dx,dy,dz] offset inside block (default [0.5,0.5,0.5])."));
        props.add("hand", prop("string", "main (default) or off."));
        props.add("item", prop("object", "Optional ItemStack JSON {id, count?, components?}."));
        props.add("action", prop("string", "auto (default), use_on_first, use_item_on, use_without_item, use_on, attack."));
        props.add("sneaking", prop("boolean", "Whether the fake player is sneaking (default false)."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String dimStr = WorldSerializeSupport.getStringOrNull(args, "dimension");
        BlockPos pos = WorldSerializeSupport.parseBlockPos(args.get("pos"), "pos");
        String sideStr = WorldSerializeSupport.getStringOrNull(args, "side");
        Direction side = sideStr != null ? WorldSerializeSupport.parseDirectionOrNull(sideStr) : Direction.UP;
        if (side == null) {
            side = Direction.UP;
        }
        Direction finalSide = side;
        String handStr = WorldSerializeSupport.getStringOrNull(args, "hand");
        InteractionHand hand = "off".equalsIgnoreCase(handStr) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        boolean sneaking = WorldSerializeSupport.getBoolean(args, "sneaking", false);
        String action = WorldSerializeSupport.getStringOrNull(args, "action");
        String normAction = (action == null || action.isBlank()) ? "auto" : action.trim().toLowerCase(Locale.ROOT);

        double ox = 0.5, oy = 0.5, oz = 0.5;
        if (args.has("hitOffset") && args.get("hitOffset").isJsonArray()) {
            JsonArray arr = args.getAsJsonArray("hitOffset");
            if (arr.size() == 3) {
                ox = arr.get(0).getAsDouble();
                oy = arr.get(1).getAsDouble();
                oz = arr.get(2).getAsDouble();
            }
        }
        Vec3 hitVec = new Vec3(pos.getX() + ox, pos.getY() + oy, pos.getZ() + oz);

        return ctx.scheduler().supplyServer(server -> {
            ctx.checkServerWrite();
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimStr);
            if (!level.isLoaded(pos)) {
                throw BridgeException.invalidArgument("Chunk is not loaded at " + pos);
            }

            FakePlayer fake = FakePlayerFactory.get(level, DEV_PROFILE);
            Vec3 standPos = Vec3.atCenterOf(pos).add(finalSide.getStepX() * 1.5, finalSide.getStepY() * 1.5 - 0.5, finalSide.getStepZ() * 1.5);
            fake.setPos(standPos.x, standPos.y, standPos.z);
            fake.setShiftKeyDown(sneaking);

            double dx = hitVec.x - standPos.x;
            double dy = hitVec.y - (standPos.y + fake.getEyeHeight());
            double dz = hitVec.z - standPos.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) (Math.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
            float pitch = (float) -(Math.atan2(dy, horiz) * (180.0 / Math.PI));
            fake.setYRot(yaw);
            fake.setXRot(pitch);
            fake.setYHeadRot(yaw);

            ItemStack held = ItemStack.EMPTY;
            if (args.has("item") && args.get("item").isJsonObject()) {
                held = WorldSerializeSupport.deserializeItemStack(args.getAsJsonObject("item"), level.registryAccess());
            }
            fake.setItemInHand(hand, held.copy());

            BlockHitResult hit = new BlockHitResult(hitVec, finalSide, pos, false);
            UseOnContext useOnCtx = new UseOnContext(fake, hand, hit);
            JsonObject before = WorldSerializeSupport.inspectBlock(level, pos, true, false);
            JsonArray stepsTrace = new JsonArray();
            String finalResult;

            try {
                BlockState state = level.getBlockState(pos);
                ItemStack activeStack = fake.getItemInHand(hand);

                if ("attack".equals(normAction)) {
                    state.attack(level, pos, fake);
                    stepsTrace.add("blockState.attack -> invoked");
                    finalResult = "SUCCESS";
                } else if ("use_on_first".equals(normAction)) {
                    InteractionResult r = activeStack.onItemUseFirst(useOnCtx);
                    stepsTrace.add("onItemUseFirst -> " + r.name());
                    finalResult = r.name();
                } else if ("use_item_on".equals(normAction)) {
                    ItemInteractionResult r = state.useItemOn(activeStack, level, fake, hand, hit);
                    stepsTrace.add("useItemOn -> " + r.name());
                    finalResult = r.name();
                } else if ("use_without_item".equals(normAction)) {
                    InteractionResult r = state.useWithoutItem(level, fake, hit);
                    stepsTrace.add("useWithoutItem -> " + r.name());
                    finalResult = r.name();
                } else if ("use_on".equals(normAction)) {
                    InteractionResult r = activeStack.useOn(useOnCtx);
                    stepsTrace.add("useOn -> " + r.name());
                    finalResult = r.name();
                } else if ("auto".equals(normAction)) {
                    InteractionResult r = activeStack.onItemUseFirst(useOnCtx);
                    stepsTrace.add("onItemUseFirst -> " + r.name());
                    if (r == InteractionResult.PASS) {
                        boolean bypass = fake.isSecondaryUseActive() && !activeStack.isEmpty();
                        if (!bypass) {
                            ItemInteractionResult itemRes = state.useItemOn(activeStack, level, fake, hand, hit);
                            stepsTrace.add("useItemOn -> " + itemRes.name());
                            if (itemRes.consumesAction()) {
                                r = itemRes.result();
                            } else if (itemRes == ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION && hand == InteractionHand.MAIN_HAND) {
                                r = state.useWithoutItem(level, fake, hit);
                                stepsTrace.add("useWithoutItem -> " + r.name());
                            }
                        }
                    }
                    if (r == InteractionResult.PASS && !fake.getItemInHand(hand).isEmpty()) {
                        r = fake.getItemInHand(hand).useOn(useOnCtx);
                        stepsTrace.add("useOn -> " + r.name());
                    }
                    finalResult = r.name();
                } else {
                    throw BridgeException.invalidArgument("Unsupported action: " + normAction);
                }

                ItemStack remaining = fake.getItemInHand(hand).copy();
                JsonObject after = WorldSerializeSupport.inspectBlock(level, pos, true, false);
                String beforeState = before.has("blockState") ? before.getAsJsonObject("blockState").get("stateString").getAsString() : "";
                String afterState = after.has("blockState") ? after.getAsJsonObject("blockState").get("stateString").getAsString() : "";

                JsonObject out = new JsonObject();
                out.addProperty("interactionResult", finalResult);
                out.add("chainTrace", stepsTrace);
                out.addProperty("blockStateChanged", !beforeState.equals(afterState));
                out.add("remainingItem", WorldSerializeSupport.serializeItemStack(remaining, level.registryAccess()));
                out.add("before", before);
                out.add("after", after);
                return out;
            } finally {
                fake.setItemInHand(hand, ItemStack.EMPTY);
                fake.setShiftKeyDown(false);
            }
        });
    }

}
