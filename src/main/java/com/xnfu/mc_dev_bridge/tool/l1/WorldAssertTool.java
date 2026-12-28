package com.xnfu.mc_dev_bridge.tool.l1;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.l2.WorldAssertions;
import java.util.concurrent.CompletableFuture;

/** Standalone read-only checks, with no access to scenario step dispatch. */
public final class WorldAssertTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "world.assert";
    }

    @Override
    public String description() {
        return "Check live blocks or capabilities. Returns data.passed and only mismatches. Supply timeoutTicks to wait for a match.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        return WorldAssertions.schema(false);
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        return WorldAssertions.live(args, ctx).thenApply(result -> result);
    }
}
