package com.xnfu.mc_dev_bridge.tool.l1;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;
import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.strings;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;

/** Exact IDs only, with one snapshot of the appropriate registry per call. */
public final class RegistryBatchTool implements BridgeTool {
    static final int MAX_IDS = 256;

    @Override
    public String canonicalName() {
        return "registry.batch";
    }

    @Override
    public String description() {
        return "Check 1-256 exact IDs in order. For tags, optionally test a member against each full tag.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject type = prop("string", "Registry or data type to check.");
        type.add("enum", strings("item", "block", "fluid", "entity_type", "recipe", "loot_table", "tag"));
        props.add("type", type);
        JsonObject ids = prop("array", "Exact IDs, e.g. minecraft:stone. Duplicates are preserved.");
        ids.add("items", prop("string", "Resource location."));
        ids.addProperty("minItems", 1);
        ids.addProperty("maxItems", MAX_IDS);
        props.add("ids", ids);
        RegistryQueryTool.addTagProperties(props);
        schema.add("properties", props);
        schema.add("required", strings("type", "ids"));
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String type = text(args.get("type"), "type").toLowerCase(Locale.ROOT);
        if (!args.has("ids") || !args.get("ids").isJsonArray()) {
            throw BridgeException.invalidArgument("ids must be an array.");
        }
        JsonArray input = args.getAsJsonArray("ids");
        if (input.isEmpty() || input.size() > MAX_IDS) {
            throw BridgeException.invalidArgument("ids must contain 1 to " + MAX_IDS + " elements.");
        }
        List<ResourceLocation> ids = new ArrayList<>(input.size());
        for (int i = 0; i < input.size(); i++) {
            ids.add(id(input.get(i), "ids[" + i + "]"));
        }
        if (!type.equals("tag") && (args.has("registry") || args.has("member"))) {
            throw BridgeException.invalidArgument("registry and member are only supported for type=tag.");
        }
        return switch (type) {
            case "recipe" -> ctx.scheduler().supplyServer(server -> {
                ctx.checkActive();
                var manager = server.getRecipeManager();
                return check(type, ids, (id, entry) -> manager.byKey(id).isPresent());
            });
            case "loot_table" -> ctx.scheduler().supplyServer(server -> {
                ctx.checkActive();
                var registry = server.reloadableRegistries().get().registryOrThrow(Registries.LOOT_TABLE);
                return check(type, ids, (id, entry) -> registry.containsKey(id));
            });
            case "tag" -> {
                String name = args.has("registry")
                        ? text(args.get("registry"), "registry").toLowerCase(Locale.ROOT) : "item";
                ResourceLocation member = args.has("member") ? id(args.get("member"), "member") : null;
                yield readTags(ctx, () -> checkTags(ids, name, registry(name), member));
            }
            case "item", "block", "fluid", "entity_type" -> {
                Registry<?> registry = registry(type);
                yield CompletableFuture.completedFuture(check(type, ids, (id, entry) -> registry.containsKey(id)));
            }
            default -> throw BridgeException.invalidArgument("Unsupported registry batch type: " + type);
        };
    }

    static Registry<?> registry(String name) {
        return switch (name) {
            case "item" -> BuiltInRegistries.ITEM;
            case "block" -> BuiltInRegistries.BLOCK;
            case "fluid" -> BuiltInRegistries.FLUID;
            case "entity_type" -> BuiltInRegistries.ENTITY_TYPE;
            default -> throw BridgeException.invalidArgument("Unsupported tag registry: " + name);
        };
    }

    // Tags can be rebound on reload. Prefer the active server or client thread.
    static CompletableFuture<JsonElement> readTags(ToolContext ctx, Supplier<JsonObject> action) {
        if (ctx.scheduler().isServerAvailable()) {
            return ctx.scheduler().supplyServer(server -> {
                ctx.checkActive();
                return action.get();
            });
        }
        return ctx.scheduler().supplyClient(() -> {
            ctx.checkActive();
            return action.get();
        });
    }

    static ResourceLocation id(JsonElement raw, String field) {
        String value = text(raw, field);
        ResourceLocation id = ResourceLocation.tryParse(value);
        if (id == null || id.getPath().isEmpty() || value.startsWith(":")) {
            throw BridgeException.invalidArgument("Invalid resource location in " + field + ": " + value);
        }
        return id;
    }

    private static String text(JsonElement value, String field) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                || value.getAsString().isBlank()) {
            throw BridgeException.invalidArgument(field + " must be a non-empty string.");
        }
        return value.getAsString().trim();
    }

    private static <T> JsonObject checkTags(List<ResourceLocation> ids, String name, Registry<T> registry,
                                             ResourceLocation member) {
        var holder = member == null ? null : registry.getHolder(member).orElse(null);
        JsonObject out = check("tag", ids, (id, entry) -> {
            var tag = registry.getTag(TagKey.create(registry.key(), id)).orElse(null);
            if (tag == null) {
                return false;
            }
            entry.addProperty("size", tag.size());
            if (member != null) {
                entry.addProperty("containsMember", holder != null && tag.contains(holder));
            }
            return true;
        });
        out.addProperty("registry", name);
        if (member != null) {
            out.addProperty("member", member.toString());
            out.addProperty("memberExists", holder != null);
        }
        return out;
    }

    static JsonObject check(String type, List<ResourceLocation> ids, BiPredicate<ResourceLocation, JsonObject> lookup) {
        JsonArray entries = new JsonArray();
        JsonArray missing = new JsonArray();
        for (ResourceLocation id : ids) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", id.toString());
            boolean exists = lookup.test(id, entry);
            entry.addProperty("exists", exists);
            if (!exists) {
                missing.add(id.toString());
            }
            entries.add(entry);
        }
        JsonObject out = new JsonObject();
        out.addProperty("type", type);
        out.addProperty("count", ids.size());
        out.addProperty("allFound", missing.isEmpty());
        out.add("missing", missing);
        out.add("entries", entries);
        return out;
    }
}
