package com.xnfu.mc_dev_bridge.datasync;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DataSyncTest {
    private final DataRules rules = new DataRules((kind, id) -> !id.equals("test:missing"));
    @TempDir Path root;

    private static JsonElement parse(String text) throws IOException {
        return DataJson.parse(text.getBytes(StandardCharsets.UTF_8), DataJson.LIMIT);
    }

    private JsonObject merge(String text) throws IOException {
        return rules.merge(DataRules.empty(), parse(text));
    }

    @Test void strictJson() {
        for (String input : List.of("{\"a\":0,\"a\":1}","{\"a\":null}","{\"a\":NaN}", "{}[]",
                "{a:1}", "[1e999999]", "[".repeat(22)+"0"+"]".repeat(22), "[\""+"a".repeat(513)+"\"]")) {
            assertThrows(Exception.class, () -> parse(input), input);
        }
        assertThrows(IOException.class, () -> DataJson.parse(new byte[]{(byte) 0xff}, 100));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"data\":{\"minecraft:function/tick\":{}}}",
        "{\"data\":{\"test:tags/function/load\":{\"values\":[]}}}",
        "{\"data\":{\"test:tags/item/../x\":{\"values\":[]}}}",
        "{\"data\":{\"test:tags/item/x\":{\"values\":[\"#test:x\"]}}}",
        "{\"data\":{\"test:tags/item/x\":{\"values\":[\"test:missing\"]}}}",
        "{\"data\":{\"test:tags/item/x\":{\"values\":[\"test:y\"],\"remove\":[\"test:y\"]}}}",
        "{\"data\":{\"test:advancement/x\":{\"criteria\":{\"x\":{\"trigger\":\"minecraft:location\"}},\"rewards\":{\"function\":\"test:x\"}}}}",
        "{\"data\":{\"test:loot_table/x\":{\"pools\":[{\"rolls\":1,\"entries\":[{\"type\":\"minecraft:loot_table\",\"name\":\"test:x\"}]}]}}}",
        "{\"data\":{\"test:recipe/x\":{\"type\":\"minecraft:crafting_shapeless\",\"ingredients\":[{\"item\":\"test:x\"}],\"result\":{\"id\":\"test:y\",\"components\":{}}}}}",
        "{\"recipes\":[{\"op\":\"eval\"}]}",
        "{\"recipes\":[{\"op\":\"remove\",\"filter\":{}}]}",
        "{\"recipes\":[{\"op\":\"remove\",\"filter\":{\"id\":\"/regex/\"}}]}",
        "{\"recipes\":[{\"op\":\"replaceInput\",\"filter\":{\"id\":\"test:x\"},\"from\":\"test:a\",\"to\":\"test:b[foo]\"}]}",
        "{\"recipes\":[{\"op\":\"custom\",\"id\":\"test:x\",\"recipe\":{\"type\":\"test:arbitrary\"}}]}",
        "{\"recipes\":[{\"op\":\"smelting\",\"id\":\"test:x\",\"input\":\"test:b\",\"output\":\"999x test:c\"}]}",
        "{\"recipes\":[{\"op\":\"smelting\",\"id\":\"test:x\",\"input\":\"test:b\",\"output\":\"test:c\",\"xp\":-1}]}",
        "{\"recipes\":[{\"op\":\"shaped\",\"id\":\"test:x\",\"output\":\"test:a\",\"pattern\":[\"X\"],\"key\":{\"Z\":\"test:a\"}}]}",
        "{\"data\":{},\"path\":\"test\"}"
    })
    void rejectsUnsupportedContent(String json) {
        assertThrows(IllegalArgumentException.class, () -> merge(json));
    }

    @Test void mergeDropAndEventPlanReplacement() throws IOException {
        var base = merge("""
                {"data":{"test:tags/item/examples":{"values":["minecraft:coal"]}},
                 "recipes":[{"op":"shapeless","id":"test:coal","ingredients":["#test:examples"],"output":"2x minecraft:coal"}]}
                """);
        var next = rules.merge(base, parse("""
                {"data":{"test:tags/block/rocks":{"replace":true,"values":["minecraft:stone"]}}}
                """));
        assertEquals(2, next.getAsJsonObject("data").size());
        assertEquals(base.get("recipes"), next.get("recipes"));
        var removed = rules.merge(next, parse("""
                {"drop":["test:tags/item/examples"],"recipes":[]}
                """));
        assertTrue(removed.getAsJsonArray("recipes").isEmpty());
        assertEquals(1, removed.getAsJsonObject("data").size());
        assertEquals(1, base.getAsJsonArray("recipes").size());
        assertThrows(IllegalArgumentException.class, () -> rules.merge(base, parse("""
                {"data":{"test:recipe/coal":{"type":"minecraft:smelting","ingredient":{"item":"minecraft:stone"},
                  "result":{"id":"minecraft:coal"}}}}
                """)));
    }

    @Test void retiredTagsContributeNoValuesAndDoNotReplaceLowerPacks() throws IOException {
        var before = merge("""
                {"data":{"test:tags/item/fuel":{"replace":true,"values":["minecraft:coal"]},
                         "test:tags/block/rock":{"values":["minecraft:stone"]},
                         "test:loot_table/demo":{"pools":[]}}}
                """);
        var after = DataRules.empty();
        var data = RecipeBridge.forReload(before, after);
        assertEquals(Set.of("test:tags/item/fuel", "test:tags/block/rock"), data.keySet());
        for (var entry : data.entrySet()) assertEquals(parse("{\"values\":[]}"), entry.getValue());
        assertEquals(DataRules.empty(), after);
        assertEquals(before.get("data"), RecipeBridge.forReload(after, before));
    }

    @Test void diskRoundTripAndUndoAcrossReboot() throws IOException {
        var state = Snapshots.load(root, rules);
        assertEquals(0, state.revision());
        var next = state.next(merge("""
                {"recipes":[{"op":"remove","filter":{"id":"minecraft:torch"}}]}
                """));
        next.save(root);
        var reloaded = Snapshots.load(root, rules);
        assertEquals(next, reloaded);
        reloaded.next(reloaded.previous()).save(root);
        var undo = Snapshots.load(root, rules);
        assertEquals(2, undo.revision());
        assertEquals(DataRules.empty(), undo.active());
        assertEquals(next.active(), undo.previous());
        var path = root.resolve("mc_dev_bridge_data/state.json");
        Files.writeString(path, Files.readString(path).replace("remove", "unknown"));
        assertThrows(IllegalArgumentException.class, () -> Snapshots.load(root, rules));
        assertTrue(Files.readString(path).contains("unknown"));
    }

    @Test void workspaceProducesOnlyLogicalResourceIds() throws IOException {
        var workspace = root.resolve("mc_dev_bridge/overrides");
        var tags = Files.createDirectories(workspace.resolve("data/test/tags/item"));
        Files.writeString(tags.resolve("coal.json"), "{\"values\":[\"minecraft:coal\"]}");
        var request = DataJson.parse(new Workspace().collect(root), DataJson.LIMIT);
        assertTrue(request.getAsJsonObject().getAsJsonObject("data").has("test:tags/item/coal"));
        Files.writeString(workspace.resolve("script.js"), "{}");
        assertThrows(IllegalArgumentException.class, () -> new Workspace().collect(root));
    }

    @Test void uploadBoundsOrderAndVersion() throws Exception {
        UUID uuid = UUID.randomUUID();
        var first = new DataWire.Request(DataWire.Action.APPLY, uuid, 2, 0, 2, new byte[]{1});
        var upload = new DataReceiver.Upload(first, 1);
        assertNull(upload.accept(first));
        assertThrows(IllegalArgumentException.class, () -> upload.accept(first));
        assertThrows(IllegalArgumentException.class, () -> upload.accept(
                new DataWire.Request(DataWire.Action.APPLY, uuid, 3, 1, 2, new byte[]{2})));
        assertThrows(IllegalArgumentException.class, () -> upload.accept(
                new DataWire.Request(DataWire.Action.APPLY, uuid, 2, 1, 17, new byte[]{2})));
        assertArrayEquals(new byte[]{1, 2}, upload.accept(
                new DataWire.Request(DataWire.Action.APPLY, uuid, 2, 1, 2, new byte[]{2})));
    }

    @Test void networkCodecRoundTripAndPacketBudget() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var session = UUID.randomUUID();
            var packet = new DataWire.Request(DataWire.Action.CHECK, session, 13, 0, 2, new byte[DataWire.CHUNK]);
            DataWire.Request.CODEC.encode(buf, packet);
            assertTrue(buf.readableBytes() < 32767);
            var decoded = DataWire.Request.CODEC.decode(buf);
            assertEquals(packet.session(), decoded.session());
            assertEquals(packet.revision(), decoded.revision());
            assertArrayEquals(packet.data(), decoded.data());
            assertFalse(buf.isReadable());
            var response = new DataWire.Reply(session, 13, "预检通过");
            DataWire.Reply.CODEC.encode(buf, response);
            assertEquals(response, DataWire.Reply.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }
}
