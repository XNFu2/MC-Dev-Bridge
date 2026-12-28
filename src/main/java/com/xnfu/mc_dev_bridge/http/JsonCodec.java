package com.xnfu.mc_dev_bridge.http;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Shared JSON and HTTP I/O helpers built strictly on Gson and JDK HttpServer.
 */
public final class JsonCodec {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final TypeAdapter<JsonElement> SCALAR = GSON.getAdapter(JsonElement.class);
    static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    static final int MAX_DEPTH = 64;
    static final int MAX_VALUES = 262_144;

    private JsonCodec() {
    }

    static final class BodyTooLargeException extends IOException {
    }

    public static String readBodyUtf8(HttpExchange exchange) throws IOException {
        String declared = GuardedHttpHandler.single(exchange.getRequestHeaders(), "Content-Length");
        return readBodyUtf8(exchange.getRequestBody(), declared == null ? -1 : Long.parseLong(declared));
    }

    static String readBodyUtf8(InputStream body, long declared) throws IOException {
        if (declared > MAX_BODY_BYTES) {
            throw new BodyTooLargeException();
        }
        // Enforce the same limit on the actual bytes, including transfer-encoded bodies.
        byte[] bytes = body.readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new BodyTooLargeException();
        }
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    public static JsonObject parseObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return new JsonObject();
        }
        try (JsonReader reader = new JsonReader(new StringReader(raw))) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                throw new IllegalArgumentException("Expected a JSON object body.");
            }
            JsonObject result = new BoundedParser(reader).read(0).getAsJsonObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Unexpected content after JSON object.");
            }
            return result;
        } catch (IOException | IllegalStateException ex) {
            throw new IllegalArgumentException("Invalid JSON syntax.", ex);
        }
    }

    /** Check limits as tokens are read, before allocating a deeper subtree. */
    private static final class BoundedParser {
        private final JsonReader reader;
        private int remaining = MAX_VALUES;

        BoundedParser(JsonReader reader) {
            this.reader = reader;
        }

        JsonElement read(int depth) throws IOException {
            if (--remaining < 0) {
                throw new IllegalArgumentException("Too many JSON values.");
            }
            JsonToken token = reader.peek();
            if (token != JsonToken.BEGIN_OBJECT && token != JsonToken.BEGIN_ARRAY) {
                return SCALAR.read(reader);
            }
            if (depth >= MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting limit exceeded.");
            }
            if (token == JsonToken.BEGIN_ARRAY) {
                JsonArray array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    array.add(read(depth + 1));
                }
                reader.endArray();
                return array;
            }
            JsonObject object = new JsonObject();
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if (object.has(name)) {
                    throw new IllegalArgumentException("Duplicate JSON object key.");
                }
                object.add(name, read(depth + 1));
            }
            reader.endObject();
            return object;
        }
    }

    public static void sendJson(HttpExchange exchange, int statusCode, JsonElement body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    public static void sendEmpty(HttpExchange exchange, int statusCode) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(statusCode, -1);
        exchange.close();
    }

    public static JsonObject simpleError(String code, String message) {
        JsonObject root = new JsonObject();
        root.addProperty("ok", false);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        root.add("error", err);
        return root;
    }
}
