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
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;

/**
 * L1 observation tool: live paginated queries across items, blocks, fluids, tags, recipes, and loot tables.
 */
public final class RegistryQueryTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "registry.query";
    }

    @Override
    public String description() {
        return "Query items, blocks, fluids, tags, recipes, and loot tables with filtering and pagination.";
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
        JsonObject type = prop("string", "Query target.");
        type.add("enum", strings("item", "block", "fluid", "tag", "recipe", "loot_table"));
        props.add("type", type);
        props.add("query", prop("string", "Case-insensitive substring filter."));
        props.add("namespace", prop("string", "Exact namespace (modId) filter."));
        addTagProperties(props);
        props.add("includeEntries", prop("boolean", "For type=tag: include up to 32 member IDs per tag."));
        props.add("recipeType", prop("string", "For type=recipe: filter by RecipeType ID."));
        props.add("output", prop("string", "For type=recipe: filter by output item ID substring."));
        props.add("limit", prop("integer", "Maximum entries to return (default 50, max 500)."));
        props.add("offset", prop("integer", "Pagination offset (default 0)."));
        schema.add("properties", props);
        schema.add("required", strings("type"));
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String type = WorldSerializeSupport.getStringOrNull(args, "type");
        if (type == null || type.isBlank()) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Missing required field: type"));
        }
        String normType = type.trim().toLowerCase(Locale.ROOT);
        String query = lowerOrNull(WorldSerializeSupport.getStringOrNull(args, "query"));
        String namespace = lowerOrNull(WorldSerializeSupport.getStringOrNull(args, "namespace"));
        int limit = Math.max(1, Math.min(WorldSerializeSupport.getInt(args, "limit", 50), 500));
        int offset = Math.max(0, WorldSerializeSupport.getInt(args, "offset", 0));

        return switch (normType) {
            case "item", "block", "fluid" -> CompletableFuture.completedFuture(queryIds(
                    normType, RegistryBatchTool.registry(normType).keySet(), query, namespace, limit, offset, ctx));
            case "tag" -> {
                String regName = lowerOrNull(WorldSerializeSupport.getStringOrNull(args, "registry"));
                String label = regName == null ? "item" : regName;
                boolean includeEntries = WorldSerializeSupport.getBoolean(args, "includeEntries", false);
                ResourceLocation member = args.has("member") ? RegistryBatchTool.id(args.get("member"), "member") : null;
                yield RegistryBatchTool.readTags(ctx, () -> collectTags(label, RegistryBatchTool.registry(label),
                        query, namespace, includeEntries, member, limit, offset, ctx));
            }
            case "recipe" -> {
                String recipeTypeFilter = lowerOrNull(WorldSerializeSupport.getStringOrNull(args, "recipeType"));
                String outputFilter = lowerOrNull(WorldSerializeSupport.getStringOrNull(args, "output"));
                yield ctx.scheduler().supplyServer(server ->
                        queryRecipes(server, query, namespace, recipeTypeFilter, outputFilter, limit, offset, ctx));
            }
            case "loot_table" -> ctx.scheduler().supplyServer(server -> queryIds(normType,
                    server.reloadableRegistries().get().registryOrThrow(Registries.LOOT_TABLE).keySet(),
                    query, namespace, limit, offset, ctx));
            default -> CompletableFuture.failedFuture(
                    BridgeException.invalidArgument("Unsupported registry query type: " + type + " (expected item|block|fluid|tag|recipe|loot_table)")
            );
        };
    }

    private static JsonObject queryIds(
            String type, Collection<ResourceLocation> ids, String query, String namespace, int limit, int offset, ToolContext ctx
    ) {
        RegistryPage<String> page = new RegistryPage<>(offset, limit);
        int scanned = 0;
        for (ResourceLocation id : ids) {
            if ((scanned++ & 127) == 0) ctx.checkActive();
            if (namespace != null && !id.getNamespace().equals(namespace)) continue;
            String key = id.toString();
            if (query == null || key.contains(query)) {
                page.add(key, key);
            }
        }
        return page.render(type, key -> {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", key);
            return obj;
        });
    }

    private static <T> JsonObject collectTags(
            String registryLabel, Registry<T> registry, String query, String namespace, boolean includeEntries,
            ResourceLocation member, int limit, int offset, ToolContext ctx
    ) {
        RegistryPage<TagKey<T>> page = new RegistryPage<>(offset, limit);
        registry.getTagNames().forEach(tag -> {
            ctx.checkActive();
            if (namespace != null && !tag.location().getNamespace().equals(namespace)) return;
            String key = tag.location().toString();
            if (query == null || key.contains(query)) {
                page.add(key, tag);
            }
        });
        var selected = member == null ? null : registry.getHolder(member).orElse(null);
        JsonObject out = page.render("tag", tag -> {
            ctx.checkActive();
            JsonObject obj = new JsonObject();
            obj.addProperty("id", tag.location().toString());
            obj.addProperty("registry", registryLabel);
            registry.getTag(tag).ifPresent(named -> {
                obj.addProperty("size", named.size());
                if (member != null) {
                    obj.addProperty("containsMember", selected != null && named.contains(selected));
                }
                if (includeEntries) {
                    JsonArray members = new JsonArray();
                    int cap = Math.min(named.size(), 32);
                    for (int m = 0; m < cap; m++) {
                        Holder<T> holder = named.get(m);
                        holder.unwrapKey().ifPresent(k -> members.add(k.location().toString()));
                    }
                    obj.add("members", members);
                    obj.addProperty("membersTruncated", named.size() > members.size());
                }
            });
            return obj;
        });
        out.addProperty("registry", registryLabel);
        if (member != null) {
            out.addProperty("member", member.toString());
            out.addProperty("memberExists", selected != null);
        }
        return out;
    }

    // A null preview means the filter was satisfied by metadata alone.
    private record RecipeMatch(RecipeHolder<?> holder, ItemStack preview) {}

    private static JsonObject queryRecipes(
            MinecraftServer server, String query, String namespace, String recipeTypeFilter, String outputFilter,
            int limit, int offset, ToolContext ctx
    ) {
        RegistryPage<RecipeMatch> page = new RegistryPage<>(offset, limit);
        int scanned = 0;
        for (RecipeHolder<?> holder : server.getRecipeManager().getRecipes()) {
            if ((scanned++ & 127) == 0) ctx.checkActive();
            if (namespace != null && !holder.id().getNamespace().equals(namespace)) continue;

            String id = holder.id().toString();
            boolean queryPending = query != null && !id.contains(query);
            if (queryPending || recipeTypeFilter != null) {
                String type = RecipeInspectTool.typeId(holder.value()).toLowerCase(Locale.ROOT);
                if (recipeTypeFilter != null && !type.contains(recipeTypeFilter)) continue;
                queryPending = queryPending && !type.contains(query);
            }
            ItemStack preview = null;
            if (outputFilter != null || queryPending) {
                ctx.checkActive();
                preview = RecipeInspectTool.preview(server, holder.value());
                if (preview.isEmpty()) continue;
                ResourceLocation output = BuiltInRegistries.ITEM.getKey(preview.getItem());
                if (output == null) continue;
                String key = output.toString();
                if (outputFilter != null && !key.contains(outputFilter)) continue;
                if (queryPending && !key.contains(query)) continue;
            }
            page.add(id, new RecipeMatch(holder, preview));
        }
        return page.render("recipe", match -> {
            ctx.checkActive();
            ItemStack result = match.preview() != null ? match.preview()
                    : RecipeInspectTool.preview(server, match.holder().value());
            return RecipeInspectTool.describe(server, match.holder(), result);
        });
    }

    static void addTagProperties(JsonObject props) {
        JsonObject registry = prop("string", "For type=tag: registry of the tag and optional member (default item).");
        registry.add("enum", strings("item", "block", "fluid", "entity_type"));
        props.add("registry", registry);
        props.add("member", prop("string", "For type=tag: test this exact ID against all members, including beyond the preview."));
    }

    private static String lowerOrNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
