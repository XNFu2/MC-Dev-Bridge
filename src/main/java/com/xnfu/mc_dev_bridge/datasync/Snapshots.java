package com.xnfu.mc_dev_bridge.datasync;

import static com.xnfu.mc_dev_bridge.datasync.DataJson.*;

import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.security.SafeGamePaths;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;

/** World-scoped commit point. Never derive a filesystem path from a resource ID. */
record Snapshots(int revision, JsonObject active, JsonObject previous) {
    private static final int MAX = LIMIT * 2 + 256;
    private static Path file(Path world) {
        return SafeGamePaths.resolveSafeChildFile(world, "mc_dev_bridge_data/state.json");
    }

    static Snapshots load(Path world, DataRules rules) throws IOException {
        Path file = file(world);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return new Snapshots(0, DataRules.empty(), null);
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var state = object(parse(input.readNBytes(MAX + 1), MAX), "format", "revision", "active", "previous");
            number(state.get("format"), 1, 1, true);
            int revision = (int) number(state.get("revision"), 1, Integer.MAX_VALUE, true);
            var current = object(state.get("active"), "data", "recipes");
            var previous = object(state.get("previous"), "data", "recipes");
            rules.validate(current);
            rules.validate(previous);
            return new Snapshots(revision, current, previous);
        }
    }

    Snapshots next(JsonObject candidate) {
        return new Snapshots(Math.incrementExact(revision), candidate, active);
    }

    void save(Path world) throws IOException {
        var state = new JsonObject();
        state.addProperty("format", 1);
        state.addProperty("revision", revision);
        state.add("active", active);
        state.add("previous", previous);
        byte[] bytes = bytes(state);
        // Ensure the persisted tree can be read with the same budgets on next boot.
        parse(bytes, MAX);
        Path target = file(world);
        Files.createDirectories(target.getParent());
        file(world);
        Path temp = target.resolveSibling(".pending-" + UUID.randomUUID());
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temp, file(world), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
