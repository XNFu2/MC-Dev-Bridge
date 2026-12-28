package com.xnfu.mc_dev_bridge.tool.l2;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.IItemHandlerModifiable;

/**
 * L2 write tool: mutates NeoForge Energy / Fluid / Item capabilities with full 1.21.1 Data Components support.
 */
public final class CapMutateTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "cap.mutate";
    }

    @Override
    public String description() {
        return "Read or mutate NeoForge Energy, Fluid, or Item capabilities (supports 1.21.1 Data Components).";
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
        props.add("pos", prop("array", "Block position [x,y,z]."));
        props.add("side", prop("string", "Capability side: north/south/east/west/up/down/null."));
        props.add("kind", prop("string", "energy, fluid, or item."));
        props.add("op", prop("string", "energy: get|receive|extract; fluid: get|fill|drain; item: get|insert|extract|set_slot|clear."));
        props.add("payload", prop("object", "Operation arguments (amount, simulate, fluid, item, slot, count)."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String dimStr = WorldSerializeSupport.getStringOrNull(args, "dimension");
        BlockPos pos = WorldSerializeSupport.parseBlockPos(args.get("pos"), "pos");
        Direction side = WorldSerializeSupport.parseDirectionOrNull(WorldSerializeSupport.getStringOrNull(args, "side"));
        String kind = WorldSerializeSupport.getStringOrNull(args, "kind");
        String op = WorldSerializeSupport.getStringOrNull(args, "op");
        if (kind == null || kind.isBlank()) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Missing required field: kind"));
        }
        if (op == null || op.isBlank()) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Missing required field: op"));
        }
        JsonObject payload = args.has("payload") && args.get("payload").isJsonObject()
                ? args.getAsJsonObject("payload")
                : new JsonObject();

        String normKind = kind.trim().toLowerCase(Locale.ROOT);
        String normOp = op.trim().toLowerCase(Locale.ROOT);

        return ctx.scheduler().supplyServer(server -> {
            ctx.checkServerWrite();
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimStr);
            if (!level.isLoaded(pos)) {
                throw BridgeException.invalidArgument("Chunk is not loaded at " + pos);
            }
            return switch (normKind) {
                case "energy" -> handleEnergy(level, pos, side, normOp, payload);
                case "fluid" -> handleFluid(level, pos, side, normOp, payload);
                case "item" -> handleItem(level, pos, side, normOp, payload);
                default -> throw BridgeException.invalidArgument("Unsupported capability kind: " + kind);
            };
        });
    }

    private static JsonObject handleEnergy(ServerLevel level, BlockPos pos, Direction side, String op, JsonObject payload) {
        IEnergyStorage storage = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
        if (storage == null) {
            throw BridgeException.notFound("No IEnergyStorage capability at " + pos + " side=" + WorldSerializeSupport.sideKey(side));
        }
        boolean simulate = WorldSerializeSupport.getBoolean(payload, "simulate", false);
        int amount = WorldSerializeSupport.getInt(payload, "amount", 0);
        JsonObject before = WorldSerializeSupport.inspectEnergy(storage);
        JsonObject out = new JsonObject();
        out.addProperty("kind", "energy");
        out.addProperty("op", op);
        out.addProperty("simulate", simulate);
        out.add("before", before);

        switch (op) {
            case "get" -> out.addProperty("transferred", 0);
            case "receive", "insert", "fill" -> out.addProperty("transferred", storage.receiveEnergy(amount, simulate));
            case "extract", "drain" -> out.addProperty("transferred", storage.extractEnergy(amount, simulate));
            default -> throw BridgeException.invalidArgument("Unsupported energy op: " + op);
        }
        out.add("after", WorldSerializeSupport.inspectEnergy(storage));
        return out;
    }

    private static JsonObject handleFluid(ServerLevel level, BlockPos pos, Direction side, String op, JsonObject payload) {
        IFluidHandler handler = level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
        if (handler == null) {
            throw BridgeException.notFound("No IFluidHandler capability at " + pos + " side=" + WorldSerializeSupport.sideKey(side));
        }
        boolean simulate = WorldSerializeSupport.getBoolean(payload, "simulate", false);
        IFluidHandler.FluidAction action = simulate ? IFluidHandler.FluidAction.SIMULATE : IFluidHandler.FluidAction.EXECUTE;

        JsonObject out = new JsonObject();
        out.addProperty("kind", "fluid");
        out.addProperty("op", op);
        out.addProperty("simulate", simulate);
        out.add("before", WorldSerializeSupport.inspectFluid(handler, level.registryAccess()));

        switch (op) {
            case "get" -> out.addProperty("transferred", 0);
            case "fill", "insert" -> {
                JsonObject fluidObj = payload.has("fluid") && payload.get("fluid").isJsonObject()
                        ? payload.getAsJsonObject("fluid")
                        : payload;
                FluidStack stack = WorldSerializeSupport.deserializeFluidStack(fluidObj, level.registryAccess());
                out.addProperty("transferred", handler.fill(stack, action));
            }
            case "drain", "extract" -> {
                FluidStack drained;
                if (payload.has("fluid") && payload.get("fluid").isJsonObject()) {
                    FluidStack target = WorldSerializeSupport.deserializeFluidStack(payload.getAsJsonObject("fluid"), level.registryAccess());
                    drained = handler.drain(target, action);
                } else {
                    int maxDrain = WorldSerializeSupport.getInt(payload, "amount", 1000);
                    drained = handler.drain(maxDrain, action);
                }
                out.addProperty("transferred", drained.getAmount());
                out.add("drainedFluid", WorldSerializeSupport.serializeFluidStack(drained, level.registryAccess()));
            }
            default -> throw BridgeException.invalidArgument("Unsupported fluid op: " + op);
        }
        out.add("after", WorldSerializeSupport.inspectFluid(handler, level.registryAccess()));
        return out;
    }

    private static JsonObject handleItem(ServerLevel level, BlockPos pos, Direction side, String op, JsonObject payload) {
        IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
        if (handler == null) {
            throw BridgeException.notFound("No IItemHandler capability at " + pos + " side=" + WorldSerializeSupport.sideKey(side));
        }
        boolean simulate = WorldSerializeSupport.getBoolean(payload, "simulate", false);

        JsonObject out = new JsonObject();
        out.addProperty("kind", "item");
        out.addProperty("op", op);
        out.addProperty("simulate", simulate);
        out.add("before", WorldSerializeSupport.inspectItems(handler, level.registryAccess()));

        switch (op) {
            case "get" -> {}
            case "insert" -> {
                JsonObject itemObj = payload.has("item") && payload.get("item").isJsonObject()
                        ? payload.getAsJsonObject("item")
                        : payload;
                ItemStack toInsert = WorldSerializeSupport.deserializeItemStack(itemObj, level.registryAccess());
                ItemStack remaining;
                if (payload.has("slot") && payload.get("slot").isJsonPrimitive()) {
                    int slot = payload.get("slot").getAsInt();
                    remaining = handler.insertItem(slot, toInsert, simulate);
                } else {
                    remaining = toInsert.copy();
                    for (int s = 0; s < handler.getSlots() && !remaining.isEmpty(); s++) {
                        remaining = handler.insertItem(s, remaining, simulate);
                    }
                }
                out.addProperty("inserted", toInsert.getCount() - remaining.getCount());
                out.add("remainder", WorldSerializeSupport.serializeItemStack(remaining, level.registryAccess()));
            }
            case "extract" -> {
                int slot = WorldSerializeSupport.getInt(payload, "slot", 0);
                int amount = WorldSerializeSupport.getInt(payload, "amount", 64);
                ItemStack extracted = handler.extractItem(slot, amount, simulate);
                out.addProperty("extractedCount", extracted.getCount());
                out.add("extracted", WorldSerializeSupport.serializeItemStack(extracted, level.registryAccess()));
            }
            case "set_slot" -> {
                if (!(handler instanceof IItemHandlerModifiable modifiable)) {
                    throw BridgeException.invalidArgument("Target IItemHandler does not implement IItemHandlerModifiable.");
                }
                int slot = WorldSerializeSupport.getInt(payload, "slot", 0);
                JsonObject itemObj = payload.has("item") && payload.get("item").isJsonObject()
                        ? payload.getAsJsonObject("item")
                        : payload;
                ItemStack stack = WorldSerializeSupport.deserializeItemStack(itemObj, level.registryAccess());
                if (!simulate) {
                    modifiable.setStackInSlot(slot, stack);
                }
                out.addProperty("slot", slot);
            }
            case "clear" -> {
                if (!simulate) {
                    for (int s = 0; s < handler.getSlots(); s++) {
                        if (handler instanceof IItemHandlerModifiable modifiable) {
                            modifiable.setStackInSlot(s, ItemStack.EMPTY);
                        } else {
                            handler.extractItem(s, handler.getSlotLimit(s), false);
                        }
                    }
                }
            }
            default -> throw BridgeException.invalidArgument("Unsupported item op: " + op);
        }
        out.add("after", WorldSerializeSupport.inspectItems(handler, level.registryAccess()));
        return out;
    }

}
