package com.xnfu.mc_dev_bridge.datasync;

import static com.xnfu.mc_dev_bridge.datasync.DataJson.*;

import com.google.gson.*;
import java.util.*;
import java.util.function.BiPredicate;

/** No mod codecs run on untrusted input. Each accepted tree is closed down to its leaves. */
final class DataRules {
    private static final Set<String> COOKING = Set.of("smelting", "blasting", "smoking", "campfire_cooking");
    private final BiPredicate<String, String> exists;
    private final Set<String> defined = new HashSet<>();

    DataRules(BiPredicate<String, String> exists) {
        this.exists = exists;
    }

    record Key(String kind, String id) {
        static Key parse(String key) {
            DataJson.id(key);
            int start = key.indexOf(':') + 1;
            for (String kind : List.of("recipe", "tags/item", "tags/block", "loot_table", "advancement")) {
                if (key.startsWith(kind + "/", start)) {
                    return new Key(kind, DataJson.id(key.substring(0, start) + key.substring(start + kind.length() + 1)));
                }
            }
            throw new IllegalArgumentException("不支持该数据类型");
        }
    }

    static JsonObject empty() {
        JsonObject o = new JsonObject();
        o.add("data", new JsonObject());
        o.add("recipes", new JsonArray());
        return o;
    }

    JsonObject merge(JsonObject base, JsonElement input) {
        JsonObject batch = object(input, "data", "recipes", "drop");
        JsonObject next = base.deepCopy();
        JsonObject data = next.getAsJsonObject("data");
        if (batch.has("drop")) {
            for (var key : array(batch.get("drop"), 1, 256)) {
                String name = string(key);
                Key.parse(name);
                require(data.remove(name) != null, "要撤销的覆盖不存在或重复");
            }
        }
        if (batch.has("data")) {
            require(batch.get("data").isJsonObject(), "data 需要资源映射");
            for (var e : batch.getAsJsonObject("data").entrySet()) {
                require(!base.getAsJsonObject("data").has(e.getKey()) || data.has(e.getKey()), "同时删除和更新了同一资源");
                data.add(e.getKey(), e.getValue());
            }
        }
        if (batch.has("recipes")) next.add("recipes", batch.get("recipes"));
        validate(next);
        return next;
    }

    void validate(JsonObject snapshot) {
        object(snapshot, "data", "recipes");
        defined.clear();
        require(bytes(snapshot).length <= LIMIT, "合并后的数据超过 384 KiB");
        require(snapshot.has("data") && snapshot.get("data").isJsonObject(), "缺少数据映射");
        JsonObject data = snapshot.getAsJsonObject("data");
        require(data.size() <= 256, "最多允许 256 个资源");
        for (var e : data.entrySet()) {
            Key k = Key.parse(e.getKey());
            try {
                switch (k.kind) {
                    case "recipe" -> {
                        define(k.id);
                        recipe(e.getValue());
                    }
                    case "tags/item", "tags/block" -> tag(k.kind.substring(5), e.getValue());
                    case "loot_table" -> loot(e.getValue());
                    case "advancement" -> advancement(e.getValue());
                    default -> throw new IllegalArgumentException("不支持的数据类型");
                }
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(e.getKey() + " " + ex.getMessage());
            }
        }
        int index = 0;
        int scans = 0;
        for (var op : array(snapshot.get("recipes"), 0, 256)) {
            index++;
            try {
                operation(op);
                var filter = op.getAsJsonObject().getAsJsonObject("filter");
                if (filter != null && !filter.has("id")) require(++scans <= 32, "每版最多 32 条未指定配方 ID 的过滤操作");
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("配方操作 #" + index + " " + ex.getMessage());
            }
        }
    }

    private void define(String name) {
        require(defined.add(id(name)), "重复的配方 ID");
    }

    private void registered(String kind, String name) {
        require(exists.test(kind, id(name)) && !name.equals("minecraft:air"), "未注册的 " + kind + " " + name);
    }

    private void item(JsonElement value) {
        registered("item", string(value));
    }

    private void ingredient(JsonElement value, boolean kube) {
        if (kube) {
            String s = string(value);
            if (s.startsWith("#")) id(s.substring(1));
            else item(value);
        } else {
            JsonObject o = object(value, "item", "tag");
            require(o.size() == 1, "原料需要 item 或 tag");
            if (o.has("item")) item(o.get("item"));
            else id(string(o.get("tag")));
        }
    }

    private void crafting(JsonObject o, boolean shaped, boolean kube) {
        if (!shaped) {
            for (var value : array(o.get("ingredients"), 1, 9)) ingredient(value, kube);
            return;
        }
        Set<String> symbols = new HashSet<>();
        int width = 0;
        for (var line : array(o.get("pattern"), 1, 3)) {
            String s = string(line);
            require(s.matches("[A-Za-z0-9 ]{1,3}") && (width == 0 || s.length() == width), "合成图案不合法");
            width = s.length();
            for (char c : s.toCharArray()) if (c != ' ') symbols.add(String.valueOf(c));
        }
        require(!symbols.isEmpty() && o.has("key") && o.get("key").isJsonObject()
                && symbols.equals(o.getAsJsonObject("key").keySet()), "合成图案与 key 不匹配");
        for (String c : symbols) ingredient(o.getAsJsonObject("key").get(c), kube);
    }

    private void recipe(JsonElement value) {
        require(value.isJsonObject(), "需要配方对象");
        JsonObject o = value.getAsJsonObject();
        String type = string(o.get("type"));
        require(type.startsWith("minecraft:"), "未支持的配方类型");
        String kind = type.substring(10);
        switch (kind) {
            case "crafting_shaped", "crafting_shapeless" -> {
                boolean shaped = kind.equals("crafting_shaped");
                if (shaped) object(o, "type", "group", "category", "result", "pattern", "key", "show_notification");
                else object(o, "type", "group", "category", "result", "ingredients");
                if (o.has("show_notification")) bool(o.get("show_notification"));
                crafting(o, shaped, false);
            }
            case "stonecutting" -> {
                object(o, "type", "group", "ingredient", "result");
                ingredient(o.get("ingredient"), false);
            }
            default -> {
                require(COOKING.contains(kind), "未支持的配方类型");
                object(o, "type", "group", "category", "ingredient", "experience", "cookingtime", "result");
                ingredient(o.get("ingredient"), false);
                optionalInt(o, "cookingtime", 1, 72000);
                if (o.has("experience")) number(o.get("experience"), 0, 100, false);
            }
        }
        if (o.has("category")) {
            Set<String> categories = COOKING.contains(kind) ? Set.of("food","blocks","misc")
                    : Set.of("building","redstone","equipment","misc");
            require(categories.contains(string(o.get("category"))), "未知配方分类");
        }
        if (o.has("group")) require(string(o.get("group")).matches("[a-z0-9_./:-]{0,100}"), "无效的配方组");
        JsonObject result = object(o.get("result"), "id", "count");
        item(result.get("id"));
        optionalInt(result, "count", 1, 64);
    }

    private void operation(JsonElement value) {
        require(value.isJsonObject(), "需要操作对象");
        JsonObject o = value.getAsJsonObject();
        String op = string(o.get("op"));
        switch (op) {
            case "remove", "replaceInput", "replaceOutput" -> {
                if (op.equals("remove")) object(o, "op", "filter");
                else {
                    object(o, "op", "filter", "from", "to");
                    ingredient(o.get("from"), true);
                    if (op.equals("replaceInput")) ingredient(o.get("to"), true);
                    else item(o.get("to"));
                    require(!o.get("from").equals(o.get("to")), "替换前后不能相同");
                }
                JsonObject f = object(o.get("filter"), "id", "type", "mod", "input", "output");
                require(!f.isEmpty(), "禁止空过滤器");
                for (var e : f.entrySet()) {
                    switch (e.getKey()) {
                        case "mod" -> require(string(e.getValue()).matches("[a-z0-9_-]{1,64}"), "无效模组 ID");
                        case "type", "id" -> id(string(e.getValue()));
                        default -> ingredient(e.getValue(), true);
                    }
                }
                return;
            }
            case "custom" -> {
                object(o, "op", "id", "recipe");
                recipe(o.get("recipe"));
                define(string(o.get("id")));
                return;
            }
            case "shaped", "shapeless" -> {
                boolean shaped = op.equals("shaped");
                if (shaped) object(o,"op","id","output","pattern","key");
                else object(o,"op","id","output","ingredients");
                crafting(o, shaped, true);
            }
            case "stonecutting", "smelting", "blasting", "smoking", "campfireCooking" -> {
                if (op.equals("stonecutting")) object(o, "op", "id", "output", "input");
                else object(o, "op", "id", "output", "input", "xp", "cookingTime");
                ingredient(o.get("input"), true);
                if (o.has("xp")) number(o.get("xp"), 0, 100, false);
                optionalInt(o, "cookingTime", 1, 72000);
            }
            default -> throw new IllegalArgumentException("未支持的 KubeJS 操作");
        }
        define(string(o.get("id")));
        String output = string(o.get("output"));
        registered("item", output.replaceFirst("^(?:[1-9]|[1-5][0-9]|6[0-4])x ", ""));
    }

    private void tag(String kind, JsonElement value) {
        JsonObject o = object(value, "replace", "values", "remove");
        if (o.has("replace")) bool(o.get("replace"));
        Set<String> names = new HashSet<>();
        for (String field : List.of("values", "remove")) {
            if (field.equals("remove") && !o.has(field)) continue;
            for (var e : array(o.get(field), 0, 256)) {
                registered(kind, string(e));
                require(names.add(string(e)), "标签成员重复或冲突");
            }
        }
    }

    private void loot(JsonElement value) {
        JsonObject o = object(value, "type", "pools");
        if (o.has("type")) require(Set.of("minecraft:chest","minecraft:block","minecraft:entity","minecraft:generic")
                .contains(string(o.get("type"))), "不支持该战利品类型");
        for (var p : array(o.get("pools"), 0, 8)) {
            JsonObject pool = object(p, "rolls", "entries", "conditions");
            number(pool.get("rolls"), 1, 16, true);
            if (pool.has("conditions")) for (var c : array(pool.get("conditions"), 0, 4)) {
                JsonObject condition = object(c, "condition", "chance");
                require(string(condition.get("condition")).equals("minecraft:random_chance"), "未支持的战利品条件");
                number(condition.get("chance"), 0, 1, false);
            }
            for (var e : array(pool.get("entries"), 1, 32)) {
                JsonObject entry = object(e, "type", "name", "weight", "functions");
                require(string(entry.get("type")).equals("minecraft:item"), "仅支持物品条目");
                item(entry.get("name"));
                optionalInt(entry, "weight", 1, 1000);
                if (entry.has("functions")) for (var f : array(entry.get("functions"), 0, 1)) {
                    JsonObject fn = object(f, "function", "count");
                    require(string(fn.get("function")).equals("minecraft:set_count"), "未支持的战利品函数");
                    number(fn.get("count"), 1, 64, true);
                }
            }
        }
    }

    private void advancement(JsonElement value) {
        JsonObject o = object(value, "criteria", "display", "rewards", "sends_telemetry_event");
        if (o.has("sends_telemetry_event")) require(!bool(o.get("sends_telemetry_event")), "不允许启用遥测");
        if (o.has("display")) {
            JsonObject d = object(o.get("display"), "title", "description", "icon", "frame", "show_toast", "announce_to_chat", "hidden");
            for (String key : List.of("title", "description")) require(string(d.get(key)).chars().noneMatch(Character::isISOControl), "需要纯文本");
            for (String key : List.of("show_toast", "announce_to_chat", "hidden")) if (d.has(key)) bool(d.get(key));
            if (d.has("frame")) require(Set.of("task","goal","challenge").contains(string(d.get("frame"))), "无效进度类型");
            item(object(d.get("icon"), "id").get("id"));
        }
        if (o.has("rewards")) optionalInt(object(o.get("rewards"), "experience"), "experience", 0, 1000);
        require(o.has("criteria") && o.get("criteria").isJsonObject(), "需要进度条件");
        var criteria = o.getAsJsonObject("criteria");
        require(criteria.size() >= 1 && criteria.size() <= 8, "需要 1 到 8 个进度条件");
        for (var e : criteria.entrySet()) {
            require(e.getKey().matches("[a-z0-9_-]{1,64}"), "无效的条件名称");
            JsonObject criterion = object(e.getValue(), "trigger", "conditions");
            switch (string(criterion.get("trigger"))) {
                case "minecraft:impossible", "minecraft:location", "minecraft:slept_in_bed" -> object(criterion, "trigger");
                case "minecraft:inventory_changed" -> {
                    var conditions = object(criterion.get("conditions"), "items");
                    for (var pred : array(conditions.get("items"), 1, 8)) item(object(pred, "items").get("items"));
                }
                default -> throw new IllegalArgumentException("未支持的进度触发器");
            }
        }
    }
}
