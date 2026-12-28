package com.xnfu.mc_dev_bridge.tool.l2;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.ParseResults;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.logging.LogRedactor;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * L2 write tool: executes a Minecraft command on the server thread and captures structured output and return value.
 */
public final class CommandRunTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "command.run";
    }

    @Override
    public String description() {
        return "Execute a server command within the configured permission cap. Requires enableWriteTools and enableCommandTool.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.WRITE;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("command", prop("string", "Command string (leading '/' optional)."));
        props.add("permissionLevel", permissionSchema());
        props.add("dimension", prop("string", "Execution dimension."));
        props.add("pos", prop("array", "Optional execution origin [x,y,z]."));
        schema.add("properties", props);
        return schema;
    }

    static JsonObject permissionSchema() {
        var level = prop("integer", "Must not exceed maxCommandPermissionLevel. Omit to use the lower of 2 and the configured cap.");
        level.addProperty("minimum", 0);
        level.addProperty("maximum", 4);
        return level;
    }

    static int permissionLevel(JsonObject args, BridgeConfig.BridgeSettings settings) {
        if (!settings.enableBridge() || !settings.enableWriteTools() || !settings.security().enableCommandTool()) {
            throw BridgeException.toolDisabled("Commands require enableWriteTools and security.enableCommandTool.");
        }
        int cap = settings.security().maxCommandPermissionLevel();
        if (!args.has("permissionLevel")) return Math.min(2, cap);
        JsonElement value = args.get("permissionLevel");
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !value.getAsString().matches("[0-4]")) {
            throw BridgeException.invalidArgument("permissionLevel must be an integer from 0 to 4.");
        }
        int level = value.getAsInt();
        if (level > cap) throw BridgeException.toolDisabled("Requested level exceeds security.maxCommandPermissionLevel=" + cap + ".");
        return level;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String rawCommand = WorldSerializeSupport.getStringOrNull(args, "command");
        if (rawCommand == null || rawCommand.isBlank()) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Missing required field: command"));
        }
        String command = rawCommand.startsWith("/") ? rawCommand.substring(1) : rawCommand;
        int permLevel = permissionLevel(args, ctx.currentSettings());
        String dimStr = WorldSerializeSupport.getStringOrNull(args, "dimension");
        BlockPos origin = args.has("pos") && !args.get("pos").isJsonNull()
                ? WorldSerializeSupport.parseBlockPos(args.get("pos"), "pos")
                : null;

        return ctx.scheduler().supplyServer(server -> {
            ctx.checkServerWrite();
            if (permLevel > permissionLevel(args, ctx.currentSettings())) {
                throw BridgeException.toolDisabled("Command permission level changed before execution.");
            }
            ServerLevel level = WorldSerializeSupport.resolveDimension(server, dimStr);
            Vec3 posVec = origin != null ? Vec3.atCenterOf(origin) : Vec3.atLowerCornerOf(level.getSharedSpawnPos());

            JsonArray messages = new JsonArray();
            JsonArray errorMessages = new JsonArray();
            boolean[] failed = new boolean[]{false};

            CommandSource capturingSource = new CommandSource() {
                @Override
                public void sendSystemMessage(Component component) {
                    messages.add(LogRedactor.redact(component.getString()));
                }

                @Override
                public boolean acceptsSuccess() {
                    return true;
                }

                @Override
                public boolean acceptsFailure() {
                    return true;
                }

                @Override
                public boolean shouldInformAdmins() {
                    return false;
                }
            };

            CommandSourceStack stack = new CommandSourceStack(
                    capturingSource,
                    posVec,
                    Vec2.ZERO,
                    level,
                    permLevel,
                    "MCDevBridge",
                    Component.literal("MCDevBridge"),
                    server,
                    null
            ).withCallback((success, result) -> {
                if (!success) {
                    failed[0] = true;
                }
            });

            int returnValue = 0;
            try {
                ParseResults<CommandSourceStack> parsed = server.getCommands().getDispatcher().parse(command, stack);
                returnValue = server.getCommands().getDispatcher().execute(parsed);
            } catch (Throwable ex) {
                failed[0] = true;
                errorMessages.add(LogRedactor.redact(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
            }

            JsonObject out = new JsonObject();
            out.addProperty("command", LogRedactor.redact(command));
            out.addProperty("permissionLevel", permLevel);
            out.addProperty("succeeded", !failed[0] && errorMessages.isEmpty());
            out.addProperty("returnValue", returnValue);
            out.add("messages", messages);
            out.add("errorMessages", errorMessages);
            return out;
        });
    }

}
