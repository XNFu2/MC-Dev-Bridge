package com.xnfu.mc_dev_bridge.datasync;

import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadHandler;

final class DataWire {
    static final int CHUNK = 24 * 1024;
    static final UUID UNBOUND = new UUID(0, 0);
    enum Action { STATUS, CHECK, APPLY, UNDO }

    record Request(Action action, UUID session, int revision, int index, int total, byte[] data) implements CustomPacketPayload {
        static final Type<Request> TYPE = new Type<>(ResourceLocation.parse("mc_dev_bridge_data:request"));
        static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of((b, p) -> {
            b.writeEnum(p.action);
            b.writeUUID(p.session);
            b.writeInt(p.revision);
            b.writeByte(p.index);
            b.writeByte(p.total);
            b.writeByteArray(p.data);
        }, b -> new Request(b.readEnum(Action.class), b.readUUID(), b.readInt(), b.readUnsignedByte(),
                b.readUnsignedByte(), b.readByteArray(CHUNK)));
        @Override public Type<Request> type() { return TYPE; }
    }

    record Reply(UUID session, int revision, String text) implements CustomPacketPayload {
        static final Type<Reply> TYPE = new Type<>(ResourceLocation.parse("mc_dev_bridge_data:reply"));
        static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of((b, p) -> {
            b.writeUUID(p.session);
            b.writeInt(p.revision);
            b.writeUtf(p.text, 512);
        }, b -> new Reply(b.readUUID(), b.readInt(), b.readUtf(512)));
        @Override public Type<Reply> type() { return TYPE; }
    }

    static void register(RegisterPayloadHandlersEvent event, IPayloadHandler<Request> request, IPayloadHandler<Reply> reply) {
        event.registrar("1").optional().playToServer(Request.TYPE, Request.CODEC, request)
                .playToClient(Reply.TYPE, Reply.CODEC, reply);
    }
}
