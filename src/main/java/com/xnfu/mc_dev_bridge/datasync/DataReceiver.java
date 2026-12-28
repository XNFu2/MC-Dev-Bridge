package com.xnfu.mc_dev_bridge.datasync;

import static com.xnfu.mc_dev_bridge.datasync.DataJson.require;
import static com.xnfu.mc_dev_bridge.datasync.DataWire.*;

import com.mojang.logging.LogUtils;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** Access only from the logical server thread, including the default NeoForge payload handlers. */
public final class DataReceiver {
    private final Map<UUID, Upload> uploads = new HashMap<>();
    private final Map<UUID, Long> requests = new HashMap<>();
    private final Map<UUID, Long> denials = new HashMap<>();
    private DataServer server;

    public DataReceiver(IEventBus bus) {
        bus.addListener(OverlayPack::find);
        bus.addListener((RegisterPayloadHandlersEvent event) -> DataWire.register(event, this::receive, (p, ctx) -> {}));
        NeoForge.EVENT_BUS.addListener((ServerStartingEvent event) -> {
            server = new DataServer(event.getServer());
            server.start();
        });
        NeoForge.EVENT_BUS.addListener((PlayerEvent.PlayerLoggedOutEvent event) -> {
            uploads.remove(event.getEntity().getUUID());
            requests.remove(event.getEntity().getUUID());
            denials.remove(event.getEntity().getUUID());
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppedEvent event) -> {
            uploads.clear();
            requests.clear();
            denials.clear();
            RecipeBridge.stop();
            server = null;
        });
    }

    private static boolean allowed(ServerPlayer p) {
        var list = p.server.getPlayerList();
        return p.server.usesAuthentication() && p.server.isDedicatedServer() && !p.hasDisconnected() && !p.isFakePlayer()
                && list.getPlayer(p.getUUID()) == p && list.getOps().get(p.getGameProfile()) != null && p.hasPermissions(2);
    }

    private void receive(Request packet, IPayloadContext ctx) {
        if (!(ctx.player() instanceof ServerPlayer p) || server == null) return;
        UUID player = p.getUUID();
        long now = System.nanoTime();
        if (!allowed(p)) {
            uploads.remove(player);
            Long last = denials.get(player);
            if (last == null || now - last > 3_000_000_000L) {
                denials.put(player, now);
                ctx.reply(new Reply(UNBOUND, -1, "需要在线验证和至少 2 级 OP 权限"));
            }
            return;
        }
        denials.remove(player);
        uploads.values().removeIf(u -> now - u.start > 15_000_000_000L);
        try {
            if (packet.index() == 0) {
                Long last = requests.get(player);
                if (last != null && now - last < 500_000_000L) {
                    uploads.remove(player);
                    if (now - last > 0) {
                        requests.put(player, now + 500_000_000L);
                        ctx.reply(new Reply(UNBOUND, -1, "请求过于频繁，请稍后重试"));
                    }
                    return;
                }
                requests.put(player, now);
                require(uploads.size() < 4, "正在上传的玩家过多");
                uploads.put(player, new Upload(packet, now));
            }
            Upload upload = uploads.get(player);
            if (upload == null) return;
            byte[] data = upload.accept(packet);
            if (data == null) return;
            uploads.remove(player);
            if (packet.action() == Action.APPLY || packet.action() == Action.UNDO) {
                require(server.session.equals(packet.session()) && server.revision() == packet.revision(),
                        "存档会话或版本已变化，请重新 check 或 status");
            }
            String text = server.request(player.toString(), packet.action().name().toLowerCase(Locale.ROOT), data, () -> allowed(p));
            if (allowed(p)) ctx.reply(new Reply(server.session, server.revision(), text));
        } catch (Exception ex) {
            uploads.remove(player);
            String message = ex instanceof IllegalArgumentException && ex.getClass() == IllegalArgumentException.class
                    ? ex.getMessage() : "无效请求或数据解析失败";
            LogUtils.getLogger().warn("MCDB Data rejected {} {} {}", player, packet.action(), message);
            ctx.reply(new Reply(UNBOUND, -1, message));
        }
    }

    static final class Upload {
        private final Request first;
        private final long start;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private int next;

        Upload(Request first, long start) {
            this.first = first;
            this.start = start;
        }

        byte[] accept(Request p) throws IOException {
            require(p.total() >= 1 && p.total() <= DataJson.LIMIT / CHUNK && p.index() == next
                            && p.index() < p.total() && p.action() == first.action() && p.total() == first.total()
                            && p.revision() == first.revision() && p.session().equals(first.session()),
                    "分片顺序或版本错误");
            boolean body = p.action() == Action.APPLY || p.action() == Action.CHECK;
            require(body ? p.data().length > 0 && p.data().length <= CHUNK
                    : p.total() == 1 && p.data().length == 0, "请求大小不符合要求");
            bytes.write(p.data());
            return ++next == p.total() ? bytes.toByteArray() : null;
        }
    }
}
