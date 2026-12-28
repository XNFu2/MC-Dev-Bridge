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
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;

/** Bounded display information. Custom recipes need not expose all inputs or a static output. */
public final class RecipeInspectTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "recipe.inspect";
    }

    @Override
    public String description() {
        return "Inspect one exact recipe ID, its result preview and bounded ingredient examples. Custom recipes may omit details.";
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
        props.add("id", prop("string", "Exact recipe ID, e.g. minecraft:stick."));
        props.add("maxInputs", bound("Maximum ingredient slots to describe.", 32, 64));
        props.add("maxAlternatives", bound("Maximum sample stacks per slot.", 8, 32));
        schema.add("properties", props);
        schema.add("required", strings("id"));
        return schema;
    }

    private static JsonObject bound(String description, int fallback, int max) {
        JsonObject spec = prop("integer", description);
        spec.addProperty("minimum", 1);
        spec.addProperty("maximum", max);
        spec.addProperty("default", fallback);
        return spec;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        ResourceLocation id = RegistryBatchTool.id(args.get("id"), "id");
        int maxInputs = limit(args, "maxInputs", 32, 64);
        int maxAlternatives = limit(args, "maxAlternatives", 8, 32);
        return ctx.scheduler().supplyServer(server -> {
            ctx.checkActive();
            RecipeHolder<?> holder = server.getRecipeManager().byKey(id)
                    .orElseThrow(() -> BridgeException.notFound("Unknown recipe: " + id));
            Recipe<?> recipe = holder.value();
            JsonObject out = describe(server, holder, preview(server, recipe));
            out.addProperty("resultAvailable", out.has("result"));
            if (recipe instanceof ShapedRecipe shaped) {
                out.addProperty("width", shaped.getWidth());
                out.addProperty("height", shaped.getHeight());
            }
            JsonArray ingredients = new JsonArray();
            out.add("ingredients", ingredients);
            List<Ingredient> inputs;
            try {
                inputs = recipe.getIngredients();
            } catch (RuntimeException | LinkageError unavailable) {
                inputs = null;
            }
            // Recipe#getIngredients defaults to an empty list, even for recipes with custom inputs.
            out.addProperty("ingredientsAvailable", inputs != null && !inputs.isEmpty());
            if (inputs != null) {
                out.addProperty("ingredientCount", inputs.size());
                out.addProperty("ingredientsTruncated", inputs.size() > maxInputs);
                for (int i = 0; i < Math.min(inputs.size(), maxInputs); i++) {
                    ctx.checkActive();
                    ingredients.add(ingredient(server, inputs.get(i), i, maxAlternatives));
                }
            }
            return out;
        });
    }

    static int limit(JsonObject args, String name, int fallback, int max) {
        if (!args.has(name)) {
            return fallback;
        }
        JsonElement value = args.get(name);
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int n = value.getAsBigDecimal().intValueExact();
                if (n >= 1 && n <= max) {
                    return n;
                }
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Reject fractional values and integer overflow.
            }
        }
        throw BridgeException.invalidArgument(name + " must be an integer between 1 and " + max + ".");
    }

    private static JsonObject ingredient(MinecraftServer server, Ingredient input, int index, int maxAlternatives) {
        JsonObject slot = new JsonObject();
        slot.addProperty("index", index);
        try {
            boolean empty = input.isEmpty();
            slot.addProperty("empty", empty);
            slot.addProperty("custom", input.isCustom());
            if (!input.isCustom()) {
                JsonArray tags = new JsonArray();
                for (Ingredient.Value value : input.getValues()) {
                    if (value instanceof Ingredient.TagValue tag) {
                        if (tags.size() == maxAlternatives) {
                            slot.addProperty("tagsTruncated", true);
                            break;
                        }
                        tags.add(tag.tag().location().toString());
                    }
                }
                if (!tags.isEmpty()) slot.add("tags", tags);
            }
            // NeoForge can supply a named barrier as a placeholder for an empty tag.
            ItemStack[] stacks = input.hasNoItems() ? new ItemStack[0] : input.getItems();
            JsonArray alternatives = new JsonArray();
            for (int i = 0; i < Math.min(stacks.length, maxAlternatives); i++) {
                alternatives.add(WorldSerializeSupport.serializeItemStack(stacks[i], server.registryAccess()));
            }
            slot.addProperty("alternativeCount", stacks.length);
            slot.addProperty("alternativesTruncated", stacks.length > maxAlternatives);
            slot.add("alternatives", alternatives);
            slot.addProperty("available", empty || stacks.length > 0);
        } catch (RuntimeException | LinkageError unavailable) {
            slot.addProperty("available", false);
        }
        return slot;
    }

    static String typeId(Recipe<?> recipe) {
        var type = recipe.getType();
        ResourceLocation id = BuiltInRegistries.RECIPE_TYPE.getKey(type);
        return id != null ? id.toString() : String.valueOf(type);
    }

    static ItemStack preview(MinecraftServer server, Recipe<?> recipe) {
        try {
            ItemStack stack = recipe.getResultItem(server.registryAccess());
            return stack == null ? ItemStack.EMPTY : stack;
        } catch (RuntimeException | LinkageError unavailable) {
            // A dynamic recipe may require actual input stacks.
            return ItemStack.EMPTY;
        }
    }

    static JsonObject describe(MinecraftServer server, RecipeHolder<?> holder, ItemStack result) {
        Recipe<?> recipe = holder.value();
        JsonObject obj = new JsonObject();
        obj.addProperty("id", holder.id().toString());
        obj.addProperty("recipeType", typeId(recipe));
        ResourceLocation serializer = BuiltInRegistries.RECIPE_SERIALIZER.getKey(recipe.getSerializer());
        if (serializer != null) {
            obj.addProperty("serializer", serializer.toString());
        }
        if (!result.isEmpty()) {
            try {
                obj.add("result", WorldSerializeSupport.serializeItemStack(result, server.registryAccess()));
            } catch (RuntimeException | LinkageError unavailable) {
                // Keep recipe metadata even for custom stacks without an encodable display result.
            }
        }
        return obj;
    }
}
