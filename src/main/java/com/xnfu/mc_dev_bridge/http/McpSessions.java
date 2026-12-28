package com.xnfu.mc_dev_bridge.http;

import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Small, per-listener access-ordered cache. Session IDs never replace Bearer authentication. */
final class McpSessions {
    static final int MAX_SESSIONS = 256;
    static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(30);
    private final LinkedHashMap<String, Entry> sessions = new LinkedHashMap<>(16, 0.75f, true);
    private final LongSupplier clock;

    McpSessions(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized String create(BooleanSupplier authorization) {
        long now = clock.getAsLong();
        sessions.values().removeIf(entry -> !entry.valid(now));
        if (sessions.size() >= MAX_SESSIONS) {
            sessions.pollFirstEntry();
        }
        String id = UUID.randomUUID().toString();
        sessions.put(id, new Entry(authorization, now));
        return id;
    }

    synchronized boolean accept(String id, boolean close) {
        Entry entry = sessions.remove(id);
        long now = clock.getAsLong();
        if (entry == null || !entry.valid(now)) {
            return false;
        }
        if (!close) {
            sessions.put(id, new Entry(entry.authorization(), now));
        }
        return true;
    }

    private record Entry(BooleanSupplier authorization, long lastAccess) {
        boolean valid(long now) {
            return now - lastAccess < IDLE_NANOS && authorization.getAsBoolean();
        }
    }
}
