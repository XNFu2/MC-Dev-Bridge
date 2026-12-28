package com.xnfu.mc_dev_bridge.datasync;

import static com.xnfu.mc_dev_bridge.datasync.DataWire.*;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

public final class DataClient {
    private static UUID session = UNBOUND;
    private static int revision = -1;

    public static void register(IEventBus bus) {
        bus.addListener((RegisterPayloadHandlersEvent event) -> DataWire.register(event, (p, ctx) -> {}, (reply, ctx) -> {
            if (ctx.player() != Minecraft.getInstance().player) return;
            session = reply.session();
            revision = reply.revision();
            message(reply.text());
        }));
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> {
            session = UNBOUND;
            revision = -1;
        });
        NeoForge.EVENT_BUS.addListener((RegisterClientCommandsEvent event) -> {
            var command = LiteralArgumentBuilder.<CommandSourceStack>literal("dbdata");
            for (Action action : Action.values()) {
                command.then(LiteralArgumentBuilder.<CommandSourceStack>literal(action.name().toLowerCase(Locale.ROOT))
                        .executes(ctx -> run(action)));
            }
            event.getDispatcher().register(command);
        });
    }

    private static int run(Action action) {
        var connection = Minecraft.getInstance().getConnection();
        if (connection == null || !connection.hasChannel(Request.TYPE) || !connection.hasChannel(Reply.TYPE)) {
            message("当前连接没有兼容的数据接收端");
            return 0;
        }
        if ((action == Action.APPLY || action == Action.UNDO) && session.equals(UNBOUND)) {
            message("本次连接请先执行 /dbdata check 或 /dbdata status");
            return 0;
        }
        try {
            byte[] data = action == Action.CHECK || action == Action.APPLY
                    ? new Workspace().collect(FMLPaths.GAMEDIR.get()) : new byte[0];
            int total = Math.max(1, (data.length + CHUNK - 1) / CHUNK);
            for (int i = 0; i < total; i++) {
                PacketDistributor.sendToServer(new Request(action, session, revision, i, total,
                        Arrays.copyOfRange(data, i * CHUNK, Math.min(data.length, (i + 1) * CHUNK))));
            }
            message("已发送至 " + connection.getConnection().getRemoteAddress() + "，等待服务端回复");
            return 1;
        } catch (Exception failure) {
            message("无法读取或发送工作区，" + failure.getMessage());
            return 0;
        }
    }

    private static void message(String text) {
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("[dbdata] " + text));
    }
}
