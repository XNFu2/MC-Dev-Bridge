package com.xnfu.mc_dev_bridge.tool.l1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

final class RegistryToolsTest {
    @Test
    void pagesMatchSortedFullIdsAndProjectOnlyTheRequestedSlice() {
        Random random = new Random(17);
        List<String> ids = new ArrayList<>(List.of("a:b", "a-b:b", "aa:a", "z:a"));
        for (int i = 0; i < 2_000; i++) {
            ids.add("test:" + random.nextInt(20) + "_" + i);
        }
        for (int offset : new int[]{0, 1, 15, 1999, ids.size(), Integer.MAX_VALUE}) {
            RegistryPage<String> page = new RegistryPage<>(offset, 10);
            for (String id : ids) {
                page.add(id, id);
            }
            List<String> expected = ids.stream().sorted().skip(offset).limit(10).toList();
            AtomicInteger projected = new AtomicInteger();
            JsonObject response = page.render("recipe", id -> {
                projected.incrementAndGet();
                return new JsonPrimitive(id);
            });
            assertEquals(expected.size(), projected.get());
            assertEquals(ids.size(), response.get("totalMatched").getAsInt());
            assertEquals(expected.size(), response.get("count").getAsInt());
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i), response.getAsJsonArray("entries").get(i).getAsString());
            }
        }
    }

    @Test
    void batchPreservesInputOrderAndReportsMissingExplicitly() {
        ResourceLocation found = RegistryBatchTool.id(new JsonPrimitive("stone"), "id");
        ResourceLocation absent = RegistryBatchTool.id(new JsonPrimitive("test:bogus"), "id");
        JsonObject response = RegistryBatchTool.check("item", List.of(found, absent, found),
                (id, entry) -> id.equals(found));
        JsonArray entries = response.getAsJsonArray("entries");
        assertEquals(3, entries.size());
        assertEquals("minecraft:stone", entries.get(0).getAsJsonObject().get("id").getAsString());
        assertFalse(entries.get(1).getAsJsonObject().get("exists").getAsBoolean());
        assertEquals(entries.get(0), entries.get(2));
        assertFalse(response.get("allFound").getAsBoolean());
        assertEquals(JsonParser.parseString("[\"test:bogus\"]"), response.get("missing"));
    }

    @Test
    void batchRejectsMalformedIdsAndOutOfRangeCountsBeforeLookup() {
        RegistryBatchTool batch = new RegistryBatchTool();
        for (String bad : List.of("a:b:c", ":path", "test:", "UPPER", "#tag", " ")) {
            assertThrows(BridgeException.class, () -> RegistryBatchTool.id(new JsonPrimitive(bad), "id"));
        }
        JsonObject args = new JsonObject();
        args.addProperty("type", "item");
        JsonArray ids = new JsonArray();
        args.add("ids", ids);
        assertThrows(BridgeException.class, () -> batch.execute(args, null));
        for (int i = 0; i <= 256; i++) ids.add("minecraft:stone");
        assertThrows(BridgeException.class, () -> batch.execute(args, null));
    }

    @Test
    void ingredientLimitsRejectOverflowAndFractions() {
        JsonObject args = new JsonObject();
        assertEquals(8, RecipeInspectTool.limit(args, "maxAlternatives", 8, 32));
        args.addProperty("maxAlternatives", 32);
        assertEquals(32, RecipeInspectTool.limit(args, "maxAlternatives", 8, 32));
        for (Number bad : List.of(0, 33, -1, 2.3, 4_294_967_297L)) {
            args.addProperty("maxAlternatives", bad);
            assertThrows(BridgeException.class, () -> RecipeInspectTool.limit(args, "maxAlternatives", 8, 32));
        }
    }

    @Test
    void readOnlyToolsDescribeRequiredFieldsAndMembership() {
        RegistryBatchTool batch = new RegistryBatchTool();
        RecipeInspectTool recipe = new RecipeInspectTool();
        assertEquals(ToolAccessLevel.READ, batch.accessLevel());
        assertEquals(ToolAccessLevel.READ, recipe.accessLevel());
        assertTrue(batch.inputSchema().getAsJsonObject("properties").has("member"));
        assertEquals(JsonParser.parseString("[\"type\",\"ids\"]"), batch.inputSchema().get("required"));
        assertEquals(JsonParser.parseString("[\"id\"]"), recipe.inputSchema().get("required"));
    }
}
