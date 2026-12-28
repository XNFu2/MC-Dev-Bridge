package com.xnfu.mc_dev_bridge.tool.l1;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.function.Function;

/**
 * Count every match, but retain only the smallest offset + limit names.
 * ResourceLocation natural order is path-first, while this API orders by the complete ID.
 */
final class RegistryPage<T> {
    private record Entry<T>(String id, T value) {}

    private final int offset;
    private final int limit;
    private final long end;
    private final PriorityQueue<Entry<T>> first = new PriorityQueue<>(
            Comparator.comparing((Entry<T> e) -> e.id()).reversed());
    private int total;

    RegistryPage(int offset, int limit) {
        this.offset = offset;
        this.limit = limit;
        this.end = (long) offset + limit;
    }

    void add(String id, T value) {
        total++;
        if (first.size() >= end) {
            if (id.compareTo(first.element().id()) >= 0) {
                return;
            }
            first.remove();
        }
        first.add(new Entry<>(id, value));
    }

    JsonObject render(String type, Function<T, JsonElement> project) {
        JsonArray entries = new JsonArray();
        if (total > offset) {
            first.stream().sorted(Comparator.comparing(Entry::id))
                    .skip(offset).forEachOrdered(entry -> entries.add(project.apply(entry.value())));
        }
        JsonObject out = new JsonObject();
        out.addProperty("type", type);
        out.addProperty("totalMatched", total);
        out.addProperty("offset", offset);
        out.addProperty("limit", limit);
        out.addProperty("count", entries.size());
        out.add("entries", entries);
        return out;
    }
}
