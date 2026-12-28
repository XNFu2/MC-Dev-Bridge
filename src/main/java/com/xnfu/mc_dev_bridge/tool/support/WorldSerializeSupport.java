package com.xnfu.mc_dev_bridge.tool.support;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

/**
 * Shared serialization and world-inspection helpers with full MC 1.21.1 Data Components support.
 */
public final class WorldSerializeSupport {
    private WorldSerializeSupport() {
    }

    public static ServerLevel resolveDimension(MinecraftServer server, String dimStr) {
        if (dimStr == null || dimStr.isBlank()) {
            ServerLevel overworld = server.overworld();
            if (overworld == null) {
                throw BridgeException.serverUnavailable("Overworld dimension is not loaded.");
            }
            return overworld;
        }
        ResourceLocation id = ResourceLocation.tryParse(dimStr.trim());
        if (id == null) {
            throw BridgeException.invalidArgument("Invalid dimension ResourceLocation: " + dimStr);
        }
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        ServerLevel level = server.getLevel(key);
        if (level == null) {
            throw BridgeException.notFound("Dimension not loaded: " + dimStr);
        }
        return level;
    }

    public static BlockPos parseBlockPos(JsonElement el, String fieldName) {
        if (el == null || el.isJsonNull()) {
            throw BridgeException.invalidArgument("Missing required BlockPos field: " + fieldName);
        }
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            if (arr.size() != 3) {
                throw BridgeException.invalidArgument(fieldName + " array must have exactly 3 integers [x,y,z].");
            }
            return new BlockPos(exactInt(arr.get(0), fieldName + "[0]"), exactInt(arr.get(1), fieldName + "[1]"),
                    exactInt(arr.get(2), fieldName + "[2]"));
        }
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            if (!obj.has("x") || !obj.has("y") || !obj.has("z")) {
                throw BridgeException.invalidArgument(fieldName + " object must contain x, y, z.");
            }
            return new BlockPos(exactInt(obj.get("x"), fieldName + ".x"), exactInt(obj.get("y"), fieldName + ".y"),
                    exactInt(obj.get("z"), fieldName + ".z"));
        }
        throw BridgeException.invalidArgument("Invalid BlockPos format for " + fieldName);
    }

    // Preserve legacy integral text coordinates without silently truncating decimal or out-of-range numbers.
    private static int exactInt(JsonElement value, String fieldName) {
        if (value != null && value.isJsonPrimitive()) {
            try {
                return value.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Report the field rather than leaking an implementation-specific conversion error.
            }
        }
        throw BridgeException.invalidArgument(fieldName + " must be a 32-bit integer.");
    }

    public static Direction parseDirectionOrNull(String value) {
        if (value == null || value.isBlank() || "null".equalsIgnoreCase(value.trim()) || "none".equalsIgnoreCase(value.trim())) {
            return null;
        }
        Direction dir = Direction.byName(value.trim().toLowerCase(Locale.ROOT));
        if (dir == null) {
            throw BridgeException.invalidArgument("Invalid Direction: " + value + " (expected north/south/east/west/up/down/null)");
        }
        return dir;
    }

    public static String sideKey(Direction dir) {
        return dir == null ? "null" : dir.getSerializedName();
    }

    public static JsonArray posToJson(BlockPos pos) {
        JsonArray arr = new JsonArray();
        arr.add(pos.getX());
        arr.add(pos.getY());
        arr.add(pos.getZ());
        return arr;
    }

    public static JsonObject serializeBlockState(BlockState state) {
        JsonObject obj = new JsonObject();
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        obj.addProperty("id", id.toString());
        JsonObject props = new JsonObject();
        obj.addProperty("stateString", formatBlockStateString(state, id, props));
        obj.add("properties", props);
        return obj;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static String propertyValueName(Property property, Comparable value) {
        return property.getName(value);
    }

    public static String formatBlockStateString(BlockState state) {
        return formatBlockStateString(state, BuiltInRegistries.BLOCK.getKey(state.getBlock()), null);
    }

    private static String formatBlockStateString(BlockState state, ResourceLocation id, JsonObject properties) {
        if (state.getValues().isEmpty()) {
            return id.toString();
        }
        StringBuilder sb = new StringBuilder(id.toString()).append('[');
        boolean first = true;
        for (Map.Entry<Property<?>, Comparable<?>> entry : state.getValues().entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            String key = entry.getKey().getName();
            String value = propertyValueName(entry.getKey(), entry.getValue());
            if (properties != null) properties.addProperty(key, value);
            sb.append(key).append('=').append(value);
        }
        sb.append(']');
        return sb.toString();
    }

    public static JsonElement serializeTagToJson(Tag tag) {
        return NbtOps.INSTANCE.convertTo(JsonOps.INSTANCE, tag);
    }

    public static JsonObject serializeItemStack(ItemStack stack, HolderLookup.Provider registries) {
        JsonObject obj = new JsonObject();
        if (stack.isEmpty()) {
            obj.addProperty("empty", true);
            obj.addProperty("id", "minecraft:air");
            obj.addProperty("count", 0);
            return obj;
        }
        obj.addProperty("empty", false);
        obj.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        obj.addProperty("count", stack.getCount());
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        DataResult<JsonElement> encoded = ItemStack.CODEC.encodeStart(ops, stack);
        encoded.result().ifPresent(el -> {
            if (el.isJsonObject()) {
                JsonObject eo = el.getAsJsonObject();
                if (eo.has("components")) {
                    obj.add("components", eo.get("components"));
                }
            }
        });
        return obj;
    }

    public static ItemStack deserializeItemStack(JsonObject obj, HolderLookup.Provider registries) {
        if (obj == null || !obj.has("id")) {
            throw BridgeException.invalidArgument("Item object must include 'id'.");
        }
        JsonObject normalized = obj.deepCopy();
        if (!normalized.has("count")) {
            normalized.addProperty("count", 1);
        }
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        return ItemStack.CODEC.parse(ops, normalized)
                .getOrThrow(err -> BridgeException.invalidArgument("Invalid ItemStack JSON: " + err));
    }

    public static JsonObject serializeFluidStack(FluidStack stack, HolderLookup.Provider registries) {
        JsonObject obj = new JsonObject();
        if (stack.isEmpty()) {
            obj.addProperty("empty", true);
            obj.addProperty("id", "minecraft:empty");
            obj.addProperty("amount", 0);
            return obj;
        }
        obj.addProperty("empty", false);
        obj.addProperty("id", BuiltInRegistries.FLUID.getKey(stack.getFluid()).toString());
        obj.addProperty("amount", stack.getAmount());
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        FluidStack.CODEC.encodeStart(ops, stack).result().ifPresent(el -> {
            if (el.isJsonObject()) {
                JsonObject eo = el.getAsJsonObject();
                if (eo.has("components")) {
                    obj.add("components", eo.get("components"));
                }
            }
        });
        return obj;
    }

    public static FluidStack deserializeFluidStack(JsonObject obj, HolderLookup.Provider registries) {
        if (obj == null || !obj.has("id")) {
            throw BridgeException.invalidArgument("Fluid object must include 'id'.");
        }
        JsonObject normalized = obj.deepCopy();
        if (!normalized.has("amount")) {
            normalized.addProperty("amount", 1000);
        }
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        return FluidStack.CODEC.parse(ops, normalized)
                .getOrThrow(err -> BridgeException.invalidArgument("Invalid FluidStack JSON: " + err));
    }

    public static JsonObject inspectEnergy(IEnergyStorage energy) {
        JsonObject obj = new JsonObject();
        obj.addProperty("stored", energy.getEnergyStored());
        obj.addProperty("capacity", energy.getMaxEnergyStored());
        obj.addProperty("canReceive", energy.canReceive());
        obj.addProperty("canExtract", energy.canExtract());
        return obj;
    }

    public static JsonObject inspectFluid(IFluidHandler handler, HolderLookup.Provider registries) {
        JsonObject obj = new JsonObject();
        int tanks = handler.getTanks();
        obj.addProperty("tanks", tanks);
        JsonArray arr = new JsonArray();
        for (int i = 0; i < tanks; i++) {
            JsonObject tank = new JsonObject();
            tank.addProperty("index", i);
            tank.addProperty("capacity", handler.getTankCapacity(i));
            tank.add("fluid", serializeFluidStack(handler.getFluidInTank(i), registries));
            arr.add(tank);
        }
        obj.add("contents", arr);
        return obj;
    }

    public static JsonObject inspectItems(IItemHandler handler, HolderLookup.Provider registries) {
        return inspectItems(handler, registries, 0, Integer.MAX_VALUE, false);
    }

    private static JsonObject inspectItems(IItemHandler handler, HolderLookup.Provider registries,
                                           int offset, int limit, boolean skipEmpty) {
        JsonObject obj = new JsonObject();
        int slots = handler.getSlots();
        obj.addProperty("slots", slots);
        int end = (int) Math.min(slots, (long) offset + limit);
        if (end < slots) obj.addProperty("nextSlotOffset", end);
        JsonArray arr = new JsonArray();
        // The page covers physical slots, so an empty page can still have a nextSlotOffset.
        for (int i = offset; i < end; i++) {
            ItemStack stack = handler.getStackInSlot(i);
            if (skipEmpty && stack.isEmpty()) continue;
            JsonObject slotObj = new JsonObject();
            slotObj.addProperty("slot", i);
            slotObj.addProperty("slotLimit", handler.getSlotLimit(i));
            slotObj.add("stack", serializeItemStack(stack, registries));
            arr.add(slotObj);
        }
        obj.add("contents", arr);
        return obj;
    }

    /**
     * Parsed once per batch. The side list uses Java null for the unsided NeoForge capability.
     * Defaults retain the original snapshot shape, including all physical slots.
     */
    public record Inspection(
            boolean blockState, boolean blockEntity, boolean snbt, boolean nbt,
            List<String> capabilities, List<Direction> sides,
            int slotOffset, int slotLimit, boolean skipEmptySlots
    ) {
        public static final List<String> FIELDS = List.of("blockState", "blockEntity", "nbt", "capabilities");
        public static final List<String> CAPABILITIES = List.of("energy", "fluid", "item");
        public static final List<String> SIDES = List.of("null", "down", "up", "north", "south", "west", "east");
        public static final List<String> NBT_FORMATS = List.of("both", "json", "snbt");
        public static final int MAX_SLOT_LIMIT = 1024;
        private static final List<Direction> ALL_SIDES = SIDES.stream()
                .map(WorldSerializeSupport::parseDirectionOrNull).toList();

        private static Inspection legacy(boolean nbt, boolean capabilities) {
            return new Inspection(true, true, nbt, nbt, capabilities ? CAPABILITIES : List.of(),
                    ALL_SIDES, 0, Integer.MAX_VALUE, false);
        }

        public static Inspection fromArgs(JsonObject args) {
            List<String> fields = selected(args, "fields", FIELDS);
            List<String> caps = selected(args, "capabilities", CAPABILITIES);
            List<Direction> sides = args.has("sides")
                    ? selected(args, "sides", SIDES).stream().map(WorldSerializeSupport::parseDirectionOrNull).toList()
                    : ALL_SIDES;
            String format = args.has("nbtFormat") ? getStringOrNull(args, "nbtFormat") : "both";
            if (format == null || !NBT_FORMATS.contains(format)) {
                throw BridgeException.invalidArgument("nbtFormat must be one of " + NBT_FORMATS);
            }
            boolean nbt = flag(args, "includeNbt", true) && fields.contains("nbt");
            boolean includeCaps = flag(args, "includeCapabilities", true) && fields.contains("capabilities");
            int offset = slotArg(args, "slotOffset", 0, Integer.MAX_VALUE, 0);
            int limit = slotArg(args, "slotLimit", 1, MAX_SLOT_LIMIT, Integer.MAX_VALUE);
            return new Inspection(fields.contains("blockState"), fields.contains("blockEntity"),
                    nbt && !"json".equals(format), nbt && !"snbt".equals(format),
                    includeCaps ? caps : List.of(), sides, offset, limit, flag(args, "skipEmptySlots", false));
        }

        private static boolean flag(JsonObject args, String key, boolean fallback) {
            JsonElement value = args.get(key);
            if (value == null) return fallback;
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
                throw BridgeException.invalidArgument(key + " must be a boolean.");
            }
            return value.getAsBoolean();
        }

        /** A live assertion needs only the value under test, on the requested face. */
        public static Inspection forCheck(String check, Direction side) {
            List<String> caps = switch (check) {
                case "energy_min", "energy_max", "energy_equals" -> List.of("energy");
                case "fluid_min", "fluid_equals" -> List.of("fluid");
                case "item_count_min" -> List.of("item");
                default -> List.of();
            };
            return new Inspection(check.equals("block_is") || check.equals("block_not") || check.equals("blocks_match"),
                    check.equals("has_block_entity") || check.equals("blocks_match"), check.equals("nbt_contains"),
                    false, caps, Collections.singletonList(side), 0, Integer.MAX_VALUE, true);
        }

        private static int slotArg(JsonObject args, String key, int min, int max, int fallback) {
            if (!args.has(key)) return fallback;
            JsonElement arg = args.get(key);
            int n = exactInt(arg, key);
            if (!arg.getAsJsonPrimitive().isNumber() || n < min || n > max) {
                throw BridgeException.invalidArgument(key + " must be an integer in [" + min + ", " + max + "].");
            }
            return n;
        }

        private static List<String> selected(JsonObject args, String key, List<String> available) {
            if (!args.has(key)) return available;
            JsonElement input = args.get(key);
            if (!input.isJsonArray() || input.getAsJsonArray().isEmpty() || input.getAsJsonArray().size() > available.size()) {
                throw BridgeException.invalidArgument(key + " must contain 1.." + available.size() + " entries.");
            }
            var values = new LinkedHashSet<String>();
            for (JsonElement item : input.getAsJsonArray()) {
                String value;
                if (key.equals("sides") && item.isJsonNull()) {
                    value = "null";
                } else if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
                    value = item.getAsString();
                } else {
                    throw BridgeException.invalidArgument(key + " must be selected from " + available);
                }
                if (!available.contains(value) || !values.add(value)) {
                    throw BridgeException.invalidArgument(key + " must be unique entries from " + available);
                }
            }
            return List.copyOf(values);
        }
    }

    public static JsonObject inspectBlock(
            ServerLevel level,
            BlockPos pos,
            boolean includeNbt,
            boolean includeCapabilities
    ) {
        return inspectBlock(level, pos, Inspection.legacy(includeNbt, includeCapabilities));
    }

    public static JsonObject inspectBlock(ServerLevel level, BlockPos pos, Inspection options) {
        JsonObject result = new JsonObject();
        result.addProperty("dimension", level.dimension().location().toString());
        result.add("pos", posToJson(pos));

        boolean loaded = level.isLoaded(pos);
        result.addProperty("chunkLoaded", loaded);
        if (!loaded) {
            return result;
        }

        if (options.blockState()) {
            result.add("blockState", serializeBlockState(level.getBlockState(pos)));
        }

        if (options.blockEntity() || options.snbt() || options.nbt()) {
            BlockEntity be = level.getBlockEntity(pos);
            if (options.blockEntity()) {
                result.addProperty("hasBlockEntity", be != null);
                if (be != null) {
                    result.addProperty("blockEntityClass", be.getClass().getName());
                    ResourceLocation beType = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
                    if (beType != null) result.addProperty("blockEntityType", beType.toString());
                }
            }
            if (be != null && (options.snbt() || options.nbt())) {
                CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                if (options.snbt()) result.addProperty("snbt", tag.toString());
                if (options.nbt()) result.add("nbt", serializeTagToJson(tag));
            }
        }

        if (!options.capabilities().isEmpty()) {
            JsonObject caps = new JsonObject();
            boolean energyEnabled = options.capabilities().contains("energy");
            boolean fluidEnabled = options.capabilities().contains("fluid");
            boolean itemEnabled = options.capabilities().contains("item");
            for (Direction side : options.sides()) {
                IEnergyStorage energy = energyEnabled ? level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side) : null;
                IFluidHandler fluid = fluidEnabled ? level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side) : null;
                IItemHandler items = itemEnabled ? level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side) : null;
                if (energy == null && fluid == null && items == null) {
                    continue;
                }
                JsonObject sideObj = new JsonObject();
                if (energy != null) {
                    sideObj.add("energy", inspectEnergy(energy));
                }
                if (fluid != null) {
                    sideObj.add("fluid", inspectFluid(fluid, level.registryAccess()));
                }
                if (items != null) {
                    sideObj.add("item", inspectItems(items, level.registryAccess(), options.slotOffset(),
                            options.slotLimit(), options.skipEmptySlots()));
                }
                caps.add(sideKey(side), sideObj);
            }
            result.add("capabilities", caps);
        }
        return result;
    }

    public static JsonObject emptyObjectSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        return schema;
    }

    public static String getStringOrNull(JsonObject obj, String key) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsString();
        }
        return null;
    }

    public static boolean getBoolean(JsonObject obj, String key, boolean fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsBoolean();
        }
        return fallback;
    }

    public static int getInt(JsonObject obj, String key, int fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsInt();
        }
        return fallback;
    }

    public static long getLong(JsonObject obj, String key, long fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsLong();
        }
        return fallback;
    }
}
