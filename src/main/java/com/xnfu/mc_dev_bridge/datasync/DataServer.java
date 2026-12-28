package com.xnfu.mc_dev_bridge.datasync;

import static com.xnfu.mc_dev_bridge.datasync.DataJson.*;

import com.google.gson.*;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;
import net.minecraft.advancements.Advancement;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.loot.LootTable;
import org.slf4j.Logger;

final class DataServer {
    private static final Logger LOG = LogUtils.getLogger();
    private final MinecraftServer server;
    private final Path world;
    private final DataRules rules = new DataRules((kind, id) -> (kind.equals("item")
            ? BuiltInRegistries.ITEM : BuiltInRegistries.BLOCK).containsKey(ResourceLocation.parse(id)));
    final UUID session = UUID.randomUUID();
    private Snapshots state = new Snapshots(0, DataRules.empty(), null);
    private boolean busy;
    private boolean locked;
    private long lastChange;
    private String result = "未发布";

    DataServer(MinecraftServer server) {
        this.server = server;
        world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    int revision() { return state.revision(); }

    String status() {
        return "v" + revision() + "，" + summary(state.active()) + "，" + result
                + (busy ? "，重载中" : "") + (locked ? "，已锁定，请服主检查日志" : "");
    }

    private static String summary(JsonObject snapshot) {
        return snapshot.getAsJsonObject("data").size() + " 个资源，" + snapshot.getAsJsonArray("recipes").size() + " 个配方操作";
    }

    void start() {
        busy = true;
        try {
            state = Snapshots.load(world, rules);
            if (revision() > 0) {
                preflight(state.active());
                reload(state.active());
                result = "已从存档恢复";
            }
        } catch (Exception failure) {
            locked = true;
            result = "磁盘版本未通过恢复验证";
            LOG.error("MCDB Data startup failed. Preserving state.json and locking updates", failure);
            recover(DataRules.empty());
        } finally {
            busy = false;
        }
        LOG.info("MCDB Data {}", status());
    }

    String request(String actor, String action, byte[] bytes, BooleanSupplier authorized) throws IOException {
        require(authorized.getAsBoolean(), "当前连接无发布权限");
        if (action.equals("status")) return status();
        require(!busy && !locked, "重载中或已锁定");
        boolean undo = action.equals("undo");
        require(undo || action.equals("check") || action.equals("apply"), "未知操作");
        JsonObject next = undo ? state.previous() : rules.merge(state.active(), parse(bytes, LIMIT));
        require(next != null, "没有上一版");
        preflight(next);
        if (action.equals("check")) return "预检通过，基于 v" + revision() + "，合并后 " + summary(next)
                + (next.equals(state.active()) ? "，无变化" : "，尚未重载");
        require(!next.equals(state.active()), "数据未变化");
        require(lastChange == 0 || System.nanoTime() - lastChange >= 10_000_000_000L, "全服重载冷却 10 秒");
        require(authorized.getAsBoolean(), "玩家已离线或权限已撤销");
        Snapshots candidate = state.next(next);
        busy = true;
        LOG.info("MCDB Data {} {} v{} -> v{} resources={} recipes={}", actor, action, revision(),
                candidate.revision(), next.getAsJsonObject("data").keySet(), next.getAsJsonArray("recipes").size());
        try {
            reload(next);
            require(authorized.getAsBoolean(), "重载中玩家离线或权限已撤销");
            candidate.save(world);
            state = candidate;
            result = undo ? "已撤销并落盘" : "已重载并落盘";
            if (!next.getAsJsonArray("recipes").isEmpty()) {
                result += "，移除过滤器匹配 " + RecipeBridge.removed.size() + " 条，替换过滤器匹配 "
                        + RecipeBridge.changed.size() + " 条";
            }
            LOG.info("MCDB Data committed v{} removed={} matched={}", revision(), RecipeBridge.removed, RecipeBridge.changed);
        } catch (Exception failure) {
            LOG.error("MCDB Data candidate failed; restoring v{}", revision(), failure);
            result = "发布失败";
            recover(state.active());
        } finally {
            busy = false;
            lastChange = System.nanoTime();
        }
        return status();
    }

    private void recover(JsonObject snapshot) {
        try {
            reload(snapshot);
            result += "，已恢复" + (locked ? "底包" : "上一状态");
        } catch (Exception recovery) {
            locked = true;
            result += "，回退未确认";
            LOG.error("MCDB Data rollback failed. Check server state before restarting", recovery);
        }
    }

    private void preflight(JsonObject snapshot) {
        if (RecipeBridge.kube()) {
            require(RecipeBridge.dataReady && RecipeBridge.recipesReady,
                    "KubeJS 适配器未就绪，请服主检查 mcdb_recipes.js");
        } else {
            require(snapshot.getAsJsonArray("recipes").isEmpty(), "配方事件需要 KubeJS");
        }
        var ops = server.registryAccess().createSerializationContext(JsonOps.INSTANCE);
        for (var e : snapshot.getAsJsonObject("data").entrySet()) {
            boolean ok = switch (DataRules.Key.parse(e.getKey()).kind()) {
                case "recipe" -> Recipe.CODEC.parse(ops, e.getValue()).result().isPresent();
                case "advancement" -> Advancement.CODEC.parse(ops, e.getValue()).result().isPresent();
                case "loot_table" -> LootTable.DIRECT_CODEC.parse(ops, e.getValue()).result().isPresent();
                default -> true;
            };
            require(ok, e.getKey() + " 未通过 Minecraft 解码");
        }
    }

    private void reload(JsonObject snapshot) throws IOException {
        RecipeBridge.stage(snapshot);
        var order = new ArrayList<>(server.getPackRepository().getSelectedIds());
        if (!RecipeBridge.kube()) {
            order.remove(OverlayPack.ID);
            order.add(OverlayPack.ID);
        }
        server.reloadResources(order).join();
        var data = RecipeBridge.resources;
        if (RecipeBridge.kube() && !data.isEmpty()) require(RecipeBridge.dataReady, "KubeJS 数据适配器未响应");
        for (var e : data.entrySet()) {
            var key = DataRules.Key.parse(e.getKey());
            var id = ResourceLocation.parse(key.id());
            JsonObject value = e.getValue().getAsJsonObject();
            var resource = server.getResourceManager().getResource(ResourceLocation.parse(e.getKey() + ".json")).orElseThrow();
            try (var input = resource.open()) {
                require(value.equals(parse(input.readNBytes(LIMIT + 1), LIMIT)), "资源被其他数据包覆盖 " + id);
            }
            switch (key.kind()) {
                case "recipe" -> verifyRecipe(id, value);
                case "tags/item" -> verifyTag(BuiltInRegistries.ITEM, id, value);
                case "tags/block" -> verifyTag(BuiltInRegistries.BLOCK, id, value);
                case "loot_table" -> require(server.reloadableRegistries().get().registryOrThrow(Registries.LOOT_TABLE)
                        .containsKey(id), "战利品表未加载 " + id);
                case "advancement" -> require(server.getAdvancements().get(id) != null, "进度未加载 " + id);
            }
        }
        var plan = snapshot.getAsJsonArray("recipes");
        require(plan.isEmpty() || RecipeBridge.recipesReady, "KubeJS 配方适配器未响应或执行失败");
        Set<String> added = new HashSet<>();
        for (var element : plan) {
            JsonObject op = element.getAsJsonObject();
            if (!op.has("id")) continue;
            String name = string(op.get("id"));
            added.add(name);
            var id = ResourceLocation.parse(name);
            if (op.has("recipe")) verifyRecipe(id, op.getAsJsonObject("recipe"));
            else {
                String[] parts = string(op.get("output")).split("x ", 2);
                verifyOutput(id, parts[parts.length - 1], parts.length == 1 ? 1 : Integer.parseInt(parts[0]));
            }
        }
        for (var name : RecipeBridge.removed) if (!added.contains(name))
            require(server.getRecipeManager().byKey(ResourceLocation.parse(name)).isEmpty(), "配方未移除 " + name);
        for (var name : RecipeBridge.changed) if (!RecipeBridge.removed.contains(name))
            require(server.getRecipeManager().byKey(ResourceLocation.parse(name)).isPresent(), "替换后配方丢失 " + name);
    }

    private void verifyRecipe(ResourceLocation id, JsonObject value) {
        JsonObject result = value.getAsJsonObject("result");
        verifyOutput(id, string(result.get("id")), result.has("count") ? result.get("count").getAsInt() : 1);
    }

    private void verifyOutput(ResourceLocation id, String output, int count) {
        var stack = server.getRecipeManager().byKey(id).orElseThrow().value().getResultItem(server.registryAccess());
        require(stack.getCount() == count && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(output),
                "配方产物不符 " + id);
    }

    private static <T> void verifyTag(Registry<T> registry, ResourceLocation id, JsonObject value) {
        var key = TagKey.create(registry.key(), id);
        var members = registry.getTag(key).orElseThrow();
        var keys = new HashSet<String>();
        for (var holder : members) {
            require(holder.is(key), "标签仍含已移除的成员 " + id);
            keys.add(holder.unwrapKey().orElseThrow().location().toString());
        }
        for (var e : value.getAsJsonArray("values")) require(keys.contains(string(e)), "标签成员缺失 " + id);
        if (value.has("remove")) for (var e : value.getAsJsonArray("remove"))
            require(!keys.contains(string(e)), "标签成员未移除 " + id);
        if (value.has("replace") && bool(value.get("replace")))
            require(keys.size() == value.getAsJsonArray("values").size(), "标签未替换 " + id);
    }
}
