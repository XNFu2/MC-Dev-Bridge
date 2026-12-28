package com.xnfu.mc_dev_bridge.tool;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xnfu.mc_dev_bridge.client.ClientJoinWorldTool;
import com.xnfu.mc_dev_bridge.tool.l1.WorldInspectTool;
import com.xnfu.mc_dev_bridge.tool.l2.CapMutateTool;
import com.xnfu.mc_dev_bridge.tool.l2.StructurePlaceTool;
import com.xnfu.mc_dev_bridge.tool.l2.WorldSetBlocksTool;
import com.xnfu.mc_dev_bridge.tool.l3.EvalJavaTool;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ToolSchemasTest {
    @Test
    void listBuildsOneIndependentSchemaAndCallsDoNotBuildSchemas() {
        JsonObject original = json("""
                {"type":"object","properties":{"custom":{"type":"integer"}},"required":["custom"]}
                """);
        var tool = new BridgeTool() {
            int builds;
            @Override public String canonicalName() { return "custom.test"; }
            @Override public String description() { return "Test"; }
            @Override public ToolAccessLevel accessLevel() { return ToolAccessLevel.READ; }
            @Override public JsonObject inputSchema() { builds++; return original; }
            @Override public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
                throw new AssertionError();
            }
        };
        JsonObject schema = tool.requestSchema();
        assertEquals(300000, schema.getAsJsonObject("properties").getAsJsonObject("timeoutMs").get("maximum").getAsInt());
        assertEquals(original.get("required"), schema.get("required"));
        assertFalse(original.getAsJsonObject("properties").has("timeoutMs"));
        tool.validateArguments(json("{\"custom\":1}"));
        assertEquals(1, tool.builds);
    }

    @Test
    void joinRequiresOneTargetAndPreservesExistingBlankHandling() {
        var join = new ClientJoinWorldTool();
        assertEquals(2, join.requestSchema().getAsJsonArray("oneOf").size());
        join.validateArguments(json("{\"world\":\"qa\",\"serverAddress\":\" \"}"));
        join.validateArguments(json("{\"serverAddress\":\"localhost\"}"));
        invalid(join, "{}");
        invalid(join, "{\"world\":\"qa\",\"serverAddress\":\"localhost\"}");
    }

    @Test
    void blockRequestsAcceptBothExistingAlternativesAndDescribeTheirShapes() {
        var inspect = new WorldInspectTool();
        invalid(inspect, "{\"pos\":null}");
        inspect.validateArguments(json("{\"pos\":[1,2,3],\"positions\":[{\"x\":1,\"y\":2,\"z\":3}]}"));
        assertEquals(2, inspect.requestSchema().getAsJsonArray("anyOf").size());
        var set = new WorldSetBlocksTool();
        invalid(set, "{}");
        set.validateArguments(json("""
                {"blocks":[{"pos":[1,2,3],"state":"minecraft:air"}],
                 "fill":{"from":[0,0,0],"to":[1,1,1],"state":"minecraft:stone"}}
                """));
        JsonObject fields = set.requestSchema().getAsJsonObject("properties");
        assertEquals(ToolSchemas.strings("from", "to", "state"), fields.getAsJsonObject("fill").get("required"));
        JsonObject entry = fields.getAsJsonObject("blocks").getAsJsonObject("items");
        assertEquals(ToolSchemas.strings("pos", "state"), entry.get("required"));
        var alternatives = entry.getAsJsonObject("properties").getAsJsonObject("pos").getAsJsonArray("oneOf");
        assertEquals(3, alternatives.get(0).getAsJsonObject().get("minItems").getAsInt());
        assertEquals(ToolSchemas.strings("x", "y", "z"), alternatives.get(1).getAsJsonObject().get("required"));
    }

    @Test
    void nullableSidesAliasesAndRequiredFieldsAreRetained() {
        var cap = new CapMutateTool();
        invalid(cap, "{\"pos\":[0,0,0],\"op\":\"get\"}");
        cap.validateArguments(json("{\"pos\":[0,0,0],\"op\":\"fill\",\"kind\":\"energy\",\"side\":null}"));
        JsonObject fields = cap.requestSchema().getAsJsonObject("properties");
        assertTrue(fields.getAsJsonObject("side").getAsJsonArray("enum").contains(JsonNull.INSTANCE));
        assertTrue(fields.getAsJsonObject("op").getAsJsonArray("enum").contains(JsonParser.parseString("\"fill\"")));
        JsonObject source = new StructurePlaceTool().requestSchema().getAsJsonObject("properties").getAsJsonObject("source");
        assertTrue(source.getAsJsonArray("enum").contains(JsonParser.parseString("\"vanilla\"")));
        var eval = new EvalJavaTool();
        invalid(eval, "{\"code\":\"   \"}");
        assertEquals(ToolSchemas.strings("code"), eval.requestSchema().get("required"));
        assertEquals("string", eval.requestSchema().getAsJsonObject("properties").getAsJsonObject("imports")
                .getAsJsonObject("items").get("type").getAsString());
    }

    private static JsonObject json(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    private static void invalid(BridgeTool tool, String raw) {
        BridgeException ex = assertThrows(BridgeException.class, () -> tool.validateArguments(json(raw)));
        assertEquals("INVALID_ARGUMENT", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
    }
}
