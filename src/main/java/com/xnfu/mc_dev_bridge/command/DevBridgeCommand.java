package com.xnfu.mc_dev_bridge.command;

import com.mojang.brigadier.CommandDispatcher;
import com.xnfu.mc_dev_bridge.McDevBridgeMod;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * Status for operators. Only the server console or the integrated world's owner can manage the bridge.
 */
public final class DevBridgeCommand {
    private DevBridgeCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, McDevBridgeMod bridge) {
        dispatcher.register(Commands.literal("devbridge")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("status").executes(ctx -> {
                    BridgeConfig.BridgeSettings s = BridgeConfig.snapshot();
                    boolean running = bridge.getHttpServer().isRunning();
                    int port = bridge.getHttpServer().getActualPort();

                    ctx.getSource().sendSuccess(() -> Component.translatable("mc_dev_bridge.command.status.header"), false);
                    ctx.getSource().sendSuccess(() -> Component.literal("State: ")
                            .append(running
                                    ? Component.translatable("mc_dev_bridge.command.status.running")
                                    : Component.translatable("mc_dev_bridge.command.status.stopped")), false);
                    if (running) {
                        ctx.getSource().sendSuccess(() -> Component.literal("MCP:  http://127.0.0.1:" + port + "/mcp")
                                .withStyle(ChatFormatting.AQUA), false);
                        ctx.getSource().sendSuccess(() -> Component.literal("REST: http://127.0.0.1:" + port + "/api")
                                .withStyle(ChatFormatting.AQUA), false);
                    }
                    ctx.getSource().sendSuccess(() -> Component.literal(
                            "Flags: enableBridge=" + s.enableBridge()
                                    + ", enableWriteTools=" + s.enableWriteTools()
                                    + ", enableEval=" + s.enableEval()
                    ).withStyle(ChatFormatting.GRAY), false);
                    ctx.getSource().sendSuccess(() -> Component.literal(
                            "Tools: " + bridge.getToolRegistry().size()
                                    + " | Logs: " + bridge.getLogBuffer().bufferedCount() + "/" + bridge.getLogBuffer().capacity()
                                    + " | ServerTick: " + bridge.getScheduler().getTickDelayScheduler().getCurrentTick()
                    ).withStyle(ChatFormatting.GRAY), false);
                    return 1;
                }))
                .then(Commands.literal("token")
                        .requires(DevBridgeCommand::isLocalAdministrator)
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.translatable("mc_dev_bridge.command.token.discovery"), false);
                            return 1;
                        })
                        .then(Commands.literal("rotate").executes(ctx -> {
                            if (!bridge.rotateTokenAndUpdateDiscovery()) return failed(ctx.getSource());
                            ctx.getSource().sendSuccess(() -> Component.translatable("mc_dev_bridge.command.token.rotated"), false);
                            return 1;
                        })))
                .then(Commands.literal("reload").requires(DevBridgeCommand::isLocalAdministrator).executes(ctx -> {
                    if (!bridge.reloadFromDiskAndSync()) return failed(ctx.getSource());
                    ctx.getSource().sendSuccess(() -> Component.translatable("mc_dev_bridge.command.reload.done"), false);
                    return 1;
                }))
        );
    }

    private static boolean isLocalAdministrator(CommandSourceStack source) {
        var server = source.getServer();
        if (source.source == server && source.getEntity() == null) return true;
        var player = source.getPlayer();
        var owner = server.getSingleplayerProfile();
        return !server.isDedicatedServer() && player != null && source.source == player
                && owner != null && player.getUUID().equals(owner.getId());
    }

    private static int failed(CommandSourceStack source) {
        source.sendFailure(Component.translatable("mc_dev_bridge.command.management.failed"));
        return 0;
    }
}
