package com.xnfu.mc_dev_bridge.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

/** Waits for a conjunction of client-side conditions without holding a game thread. */
public final class ClientWaitTool implements BridgeTool {
    @Override public String canonicalName() { return "client.wait"; }
    @Override public String description() {
        return "Wait for client state, screen or player pose to match for a time and/or rendered frames.";
    }
    @Override public ToolAccessLevel accessLevel() { return ToolAccessLevel.READ; }

    @Override
    public JsonObject inputSchema() {
        return JsonParser.parseString("""
                {"type":"object","properties":{
                  "inWorld":{"type":"boolean"},
                  "screenClass":{"type":"string","description":"Full or short class name, or none."},
                  "dimension":{"type":"string"},
                  "pos":{"type":"array","minItems":3,"maxItems":3,"items":{"type":"number"}},
                  "yaw":{"type":"number"},"pitch":{"type":"number","minimum":-90,"maximum":90},
                  "positionTolerance":{"type":"number","minimum":0,"default":0.1},
                  "angleTolerance":{"type":"number","minimum":0,"maximum":180,"default":1},
                  "stableMs":{"type":"integer","minimum":0,"maximum":240000,"default":0},
                  "stableFrames":{"type":"integer","minimum":0,"maximum":1200,"default":0},
                  "waitTimeoutMs":{"type":"integer","minimum":100,"maximum":240000,"default":10000}
                },"anyOf":[{"required":["inWorld"]},{"required":["screenClass"]},{"required":["dimension"]},
                           {"required":["pos"]},{"required":["yaw"]},{"required":["pitch"]},
                           {"required":["stableMs"]},{"required":["stableFrames"]}]}
                """).getAsJsonObject();
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        Condition condition = Condition.parse(args);
        int stableMs = integer(args, "stableMs", 0, 0, 240000);
        int frames = integer(args, "stableFrames", 0, 0, 1200);
        int timeout = integer(args, "waitTimeoutMs", 10000, 100, 240000);
        if (stableMs >= timeout || (condition.empty() && stableMs == 0 && frames == 0)) {
            throw BridgeException.invalidArgument("Specify a condition or stable interval shorter than waitTimeoutMs.");
        }

        ClientPolling.Stability stable = new ClientPolling.Stability(stableMs, frames);
        long start = System.nanoTime();
        return ClientPolling.until(ctx, ClientPolling.deadline(timeout), 25,
                "Timed out waiting for client conditions.", () -> {
            Minecraft mc = Minecraft.getInstance();
            boolean inWorld = mc.level != null && mc.player != null;
            String screen = mc.screen == null ? "none" : mc.screen.getClass().getName();
            String dimension = inWorld ? mc.level.dimension().location().toString() : null;
            Vec3 pos = inWorld ? mc.player.position() : null;
            float yaw = inWorld ? mc.player.getYRot() : 0;
            float pitch = inWorld ? mc.player.getXRot() : 0;
            if (!stable.matches(condition.matches(inWorld, screen, dimension, pos, yaw, pitch))) {
                return null;
            }

            JsonObject out = new JsonObject();
            out.addProperty("matched", true);
            out.addProperty("waitedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            out.addProperty("inWorld", inWorld);
            out.addProperty("screenClass", screen);
            if (inWorld) {
                out.addProperty("dimension", dimension);
                JsonArray xyz = new JsonArray();
                xyz.add(pos.x);
                xyz.add(pos.y);
                xyz.add(pos.z);
                out.add("pos", xyz);
                out.addProperty("yaw", yaw);
                out.addProperty("pitch", pitch);
            }
            return out;
        });
    }

    record Condition(Boolean inWorld, String screenClass, String dimension, Vec3 pos, Double yaw, Double pitch,
                     double positionTolerance, double angleTolerance) {
        static Condition parse(JsonObject args) {
            Boolean world = args.has("inWorld") ? bool(args, "inWorld", false) : null;
            String screen = args.has("screenClass") ? string(args, "screenClass") : null;
            String dimension = args.has("dimension") ? string(args, "dimension") : null;
            Vec3 pos = position(args);
            Double yaw = args.has("yaw") ? number(args.get("yaw"), "yaw") : null;
            Double pitch = args.has("pitch") ? ClientWaitTool.pitch(args) : null;
            double distance = args.has("positionTolerance") ? number(args.get("positionTolerance"), "positionTolerance") : 0.1;
            double angle = args.has("angleTolerance") ? number(args.get("angleTolerance"), "angleTolerance") : 1;
            if (distance < 0 || angle < 0 || angle > 180) {
                throw BridgeException.invalidArgument("Invalid positionTolerance or angleTolerance.");
            }
            if (Boolean.FALSE.equals(world) && (dimension != null || pos != null || yaw != null || pitch != null)) {
                throw BridgeException.invalidArgument("Player conditions require a world.");
            }
            return new Condition(world, screen, dimension, pos, yaw, pitch, distance, angle);
        }

        boolean empty() {
            return inWorld == null && screenClass == null && dimension == null && pos == null && yaw == null && pitch == null;
        }

        boolean matches(boolean world, String screen, String dim, Vec3 current, float yRot, float xRot) {
            if (inWorld != null && world != inWorld) return false;
            if (screenClass != null && !screenClass.equals(screen)
                    && !(screenClass.indexOf('.') < 0 && screen.endsWith("." + screenClass))) return false;
            if (dimension != null && !dimension.equals(dim)) return false;
            if (pos != null && (current == null || current.distanceTo(pos) > positionTolerance)) return false;
            if (yaw != null && (!world || Math.abs(Math.IEEEremainder(yRot - yaw, 360)) > angleTolerance)) return false;
            return pitch == null || (world && Math.abs(xRot - pitch) <= angleTolerance);
        }
    }

    static Vec3 position(JsonObject args) {
        if (!args.has("pos")) return null;
        if (!args.get("pos").isJsonArray() || args.getAsJsonArray("pos").size() != 3) {
            throw BridgeException.invalidArgument("Expected pos=[x,y,z].");
        }
        JsonArray xyz = args.getAsJsonArray("pos");
        return new Vec3(number(xyz.get(0), "x"), number(xyz.get(1), "y"), number(xyz.get(2), "z"));
    }

    static double pitch(JsonObject args) {
        double pitch = number(args.get("pitch"), "pitch");
        if (Math.abs(pitch) > 90) throw BridgeException.invalidArgument("Expected pitch in [-90,90].");
        return pitch;
    }

    static boolean bool(JsonObject args, String name, boolean fallback) {
        if (!args.has(name)) return fallback;
        if (!args.get(name).isJsonPrimitive() || !args.getAsJsonPrimitive(name).isBoolean()) {
            throw BridgeException.invalidArgument("Expected boolean " + name);
        }
        return args.get(name).getAsBoolean();
    }

    static String string(JsonObject args, String name) {
        if (!args.has(name) || !args.get(name).isJsonPrimitive() || !args.getAsJsonPrimitive(name).isString()
                || args.get(name).getAsString().isBlank()) {
            throw BridgeException.invalidArgument("Expected nonempty string " + name);
        }
        return args.get(name).getAsString().trim();
    }

    static int integer(JsonObject args, String name, int fallback, int min, int max) {
        if (!args.has(name)) return fallback;
        double value = number(args.get(name), name);
        if (value < min || value > max || value != Math.rint(value)) {
            throw BridgeException.invalidArgument("Expected integer " + name + " in [" + min + "," + max + "].");
        }
        return (int) value;
    }

    static double number(JsonElement value, String name) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !Double.isFinite(value.getAsDouble())) {
            throw BridgeException.invalidArgument("Expected finite number " + name);
        }
        return value.getAsDouble();
    }
}
