package com.xnfu.mc_dev_bridge.datasync;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;

/** Shared grammar for disk, network and local input. Never parse a tree before checking depth. */
final class DataJson {
    static final int LIMIT = 384 * 1024;
    private static final Pattern ID = Pattern.compile("[a-z0-9_-][a-z0-9_.-]*:[a-z0-9_][a-z0-9_./-]*");
    private int nodes;

    static JsonElement parse(byte[] bytes, int limit) throws IOException {
        require(bytes.length <= limit, "数据超出大小上限");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        try (var in = new JsonReader(new StringReader(text))) {
            DataJson parser = new DataJson();
            parser.nodes = limit > LIMIT ? 100_000 : 45_000;
            JsonElement result = parser.read(in, 0);
            require(in.peek() == JsonToken.END_DOCUMENT, "JSON 尾部存在多余内容");
            return result;
        }
    }

    private JsonElement read(JsonReader in, int depth) throws IOException {
        require(--nodes >= 0 && depth <= 18, "JSON 节点过多或嵌套过深");
        return switch (in.peek()) {
            case BEGIN_OBJECT -> {
                in.beginObject();
                JsonObject o = new JsonObject();
                while (in.hasNext()) {
                    String key = in.nextName();
                    require(key.length() <= 200 && !o.has(key), "JSON 键重复或过长");
                    o.add(key, read(in, depth + 1));
                }
                in.endObject();
                yield o;
            }
            case BEGIN_ARRAY -> {
                in.beginArray();
                JsonArray a = new JsonArray();
                while (in.hasNext()) a.add(read(in, depth + 1));
                in.endArray();
                yield a;
            }
            case STRING -> {
                String value = in.nextString();
                require(value.length() <= 512 && value.codePoints().noneMatch(c -> c >= 0xD800 && c <= 0xDFFF), "字符串过长或包含不支持的字符");
                yield new JsonPrimitive(value);
            }
            case NUMBER -> {
                String raw = in.nextString();
                require(raw.length() <= 24, "数值过长");
                BigDecimal n = new BigDecimal(raw);
                require(n.scale() >= -12 && n.scale() <= 12 && n.precision() <= 18, "数值精度超限");
                yield new JsonPrimitive(n);
            }
            case BOOLEAN -> new JsonPrimitive(in.nextBoolean());
            default -> throw new IllegalArgumentException("不支持空值或无效 JSON");
        };
    }

    static byte[] bytes(JsonElement value) {
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }

    static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    static JsonObject object(JsonElement e, String... fields) {
        require(e != null && e.isJsonObject(), "需要 JSON 对象");
        JsonObject o = e.getAsJsonObject();
        require(Set.of(fields).containsAll(o.keySet()), "存在未允许的字段，允许 " + String.join(", ", fields));
        return o;
    }

    static JsonArray array(JsonElement e, int min, int max) {
        require(e != null && e.isJsonArray(), "需要 JSON 数组");
        JsonArray a = e.getAsJsonArray();
        require(a.size() >= min && a.size() <= max, "数组大小应在 " + min + " 至 " + max + " 之间");
        return a;
    }

    static String string(JsonElement e) {
        require(e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString(), "需要字符串");
        return e.getAsString();
    }

    static String id(String s) {
        require(s.length() <= 180 && ID.matcher(s).matches() && !s.contains("..") && !s.contains("//")
                && !s.contains("/.") && !s.endsWith("/") && !s.endsWith("."), "需要 namespace:path 格式的资源位置");
        return s;
    }

    static boolean bool(JsonElement e) {
        require(e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean(), "需要布尔值");
        return e.getAsBoolean();
    }

    static double number(JsonElement e, double min, double max, boolean integer) {
        require(e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber(), "需要数值");
        double n = e.getAsDouble();
        require(Double.isFinite(n) && n >= min && n <= max && (!integer || e.getAsBigDecimal().stripTrailingZeros().scale() <= 0),
                "数值范围或精度无效");
        return n;
    }

    static void optionalInt(JsonObject o, String field, int min, int max) {
        if (o.has(field)) number(o.get(field), min, max, true);
    }
}
