package com.xnfu.mc_dev_bridge.datasync;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashSet;
import java.util.Set;
import net.neoforged.fml.ModList;

/** Only this read/ack API is needed by the fixed, server-installed KubeJS adapter. */
public final class RecipeBridge {
    private RecipeBridge() {}
    private static volatile JsonObject active = DataRules.empty();
    static volatile JsonObject resources = new JsonObject();
    static volatile boolean dataReady;
    static volatile boolean recipesReady;
    static final Set<String> removed = new LinkedHashSet<>();
    static final Set<String> changed = new LinkedHashSet<>();

    static boolean kube() {
        return ModList.get().isLoaded("kubejs");
    }

    static void stage(JsonObject snapshot) {
        dataReady = recipesReady = false;
        removed.clear();
        changed.clear();
        resources = forReload(active, snapshot);
        active = snapshot;
    }

    // 1.21.1 keeps the previous Named holder set for a tag missing from bindTags.
    // Emit an empty additive contribution for a retired tag. This rebuilds the set
    // from lower packs (or clears it) without persisting a synthetic override.
    static JsonObject forReload(JsonObject before, JsonObject after) {
        var data = after.getAsJsonObject("data").deepCopy();
        for (String key : before.getAsJsonObject("data").keySet()) {
            if (data.has(key) || !DataRules.Key.parse(key).kind().startsWith("tags/")) continue;
            var empty = new JsonObject();
            empty.add("values", new JsonArray());
            data.add(key, empty);
        }
        return data;
    }

    static void stop() {
        stage(DataRules.empty());
        resources = new JsonObject();
    }

    public static String dataJson() { return resources.toString(); }
    public static String recipesJson() {
        recipesReady = false;
        removed.clear();
        changed.clear();
        return active.get("recipes").toString();
    }
    public static void dataApplied() { dataReady = true; }
    public static void recipesApplied() { recipesReady = true; }
    public static void recordMatch(String id, boolean remove) {
        if (remove) removed.add(id);
        else changed.add(id);
        DataJson.require(removed.size() + changed.size() <= 1024, "KubeJS 匹配过多配方");
    }
}
