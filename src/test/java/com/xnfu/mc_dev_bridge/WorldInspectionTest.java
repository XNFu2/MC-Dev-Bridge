package com.xnfu.mc_dev_bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.l1.WorldInspectTool;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.Inspection;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

final class WorldInspectionTest {
    private static Inspection parse(String json) {
        return Inspection.fromArgs(JsonParser.parseString(json).getAsJsonObject());
    }

    @Test
    void defaultsPreserveTheFullSnapshotAndLegacyFlags() {
        Inspection full = parse("{}");
        assertTrue(full.blockState() && full.blockEntity() && full.nbt() && full.snbt());
        assertEquals(List.of("energy", "fluid", "item"), full.capabilities());
        assertEquals(7, full.sides().size());
        assertNull(full.sides().getFirst());
        assertEquals(Integer.MAX_VALUE, full.slotLimit());
        assertFalse(full.skipEmptySlots());
        Inspection oldLean = parse("""
                {"includeCapabilities":false,"includeNbt":false}
                """);
        assertEquals(oldLean, parse("""
                {"fields":["blockState","blockEntity"]}
                """));
        assertTrue(oldLean.capabilities().isEmpty());
        assertFalse(oldLean.nbt() || oldLean.snbt());
    }

    @Test
    void projectionsSelectOnlyRequestedContent() {
        Inspection selected = parse("""
                {"fields":["nbt","capabilities"],"nbtFormat":"json","capabilities":["item"],
                 "sides":["east",null],"slotOffset":4,"slotLimit":12,"skipEmptySlots":true}
                """);
        assertFalse(selected.blockState() || selected.blockEntity() || selected.snbt());
        assertTrue(selected.nbt());
        assertEquals(List.of("item"), selected.capabilities());
        assertEquals(2, selected.sides().size());
        assertEquals(Direction.EAST, selected.sides().getFirst());
        assertNull(selected.sides().getLast());
        assertEquals(4, selected.slotOffset());
        assertEquals(12, selected.slotLimit());
        assertTrue(selected.skipEmptySlots());
        Inspection snbt = parse("""
                {"fields":["nbt","capabilities"],"nbtFormat":"snbt","includeCapabilities":false}
                """);
        assertTrue(snbt.snbt());
        assertFalse(snbt.nbt());
        assertTrue(snbt.capabilities().isEmpty());
    }

    @Test
    void assertionsAreScopedToRequiredDataAndOneExactFace() {
        Inspection state = Inspection.forCheck("block_is", null);
        assertTrue(state.blockState());
        assertFalse(state.blockEntity() || state.nbt() || state.snbt());
        assertTrue(state.capabilities().isEmpty());
        assertTrue(Inspection.forCheck("blocks_match", null).blockEntity());
        assertTrue(Inspection.forCheck("nbt_contains", null).snbt());
        Inspection items = Inspection.forCheck("item_count_min", Direction.UP);
        assertEquals(List.of(Direction.UP), items.sides());
        assertEquals(List.of("item"), items.capabilities());
        assertTrue(items.skipEmptySlots());
        assertEquals(Integer.MAX_VALUE, items.slotLimit());
        Inspection energy = Inspection.forCheck("energy_equals", null);
        assertEquals(1, energy.sides().size());
        assertNull(energy.sides().getFirst());
        assertEquals(List.of("energy"), energy.capabilities());
    }

    @Test
    void invalidSelectorsAndSlotPagesAreRejected() {
        for (String json : List.of(
                "{\"fields\":[]}", "{\"fields\":[\"unknown\"]}", "{\"fields\":\"blockState\"}",
                "{\"capabilities\":[\"item\",\"item\"]}", "{\"capabilities\":[\"items\"]}",
                "{\"sides\":[\"down\",42]}", "{\"sides\":[null,\"null\"]}", "{\"sides\":[\"left\"]}",
                "{\"nbtFormat\":null}", "{\"nbtFormat\":\"nbt\"}", "{\"skipEmptySlots\":\"false\"}",
                "{\"includeNbt\":[]}", "{\"includeCapabilities\":42}",
                "{\"slotOffset\":-1}", "{\"slotLimit\":0}", "{\"slotLimit\":1025}",
                "{\"slotLimit\":\"1\"}", "{\"slotLimit\":1.5}", "{\"slotOffset\":2147483648}")) {
            BridgeException ex = assertThrows(BridgeException.class, () -> parse(json), json);
            assertEquals("INVALID_ARGUMENT", ex.getCode());
        }
    }

    @Test
    void positionValuesMustBeRepresentableWithoutRoundingOrOverflow() {
        assertEquals(new BlockPos(-5, 65, 1),
                WorldSerializeSupport.parseBlockPos(JsonParser.parseString("[-5,\"65\",1.0]"), "pos"));
        for (String json : List.of("[0,1.2,2]", "[2147483648,0,1]", "[1,null,3]",
                "{\"x\":0,\"y\":3,\"z\":\"-2147483649\"}", "[0,true,0]", "[0,[0],0]")) {
            BridgeException ex = assertThrows(BridgeException.class,
                    () -> WorldSerializeSupport.parseBlockPos(JsonParser.parseString(json), "pos"));
            assertTrue(ex.getMessage().contains("pos"));
        }
    }

    @Test
    void oversizedBatchesAreRejectedBeforeScheduling() {
        var tool = new WorldInspectTool();
        JsonObject props = tool.inputSchema().getAsJsonObject("properties");
        assertEquals(64, props.getAsJsonObject("positions").get("maxItems").getAsInt());
        assertEquals(Inspection.MAX_SLOT_LIMIT, props.getAsJsonObject("slotLimit").get("maximum").getAsInt());
        JsonArray batch = new JsonArray();
        JsonObject args = new JsonObject();
        args.add("positions", batch);
        for (int i = 0; i < 65; i++) batch.add(JsonParser.parseString("[0,0,0]"));
        assertThrows(BridgeException.class, () -> tool.execute(args, null));
    }
}
