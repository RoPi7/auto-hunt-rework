package com.highwayscan.modules;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.highwayscan.pathing.Pathing;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import net.minecraft.client.MinecraftClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * A test condition: the problem being fixed, written down in a way the client can check for itself.
 *
 * Read from debug/test-condition.json, which whoever is fixing the problem writes before the client
 * is started again. The shape:
 *
 * <pre>
 * {
 *   "name": "walks up onto the highway",
 *   "withinSeconds": 600,
 *   "startWhen": {"moduleActive": "trail-follower"},
 *   "expect": [ {"minY": 119, "dimension": "Nether"} ],
 *   "never":  [ {"maxY": 40} ]
 * }
 * </pre>
 *
 * The clock starts at the first second in a real world (not the login queue), or when the startWhen
 * condition first holds if there is one. From then on, every second: a "never" condition that holds
 * fails the test at once; all the "expect" conditions holding at the same moment passes it; the
 * deadline passing with them not met fails it. No expect and no deadline means the test runs until
 * a never condition fires; a deadline with no expect passes when it is reached with nothing bad
 * having happened.
 *
 * Each condition object is an AND of its keys:
 *   minY, maxY          the account's block Y
 *   dimension           Overworld, Nether or End
 *   near                {"x":..,"z":..,"within":..} -- horizontal distance, blocks
 *   farFrom             {"x":..,"z":..,"atLeast":..}
 *   moduleActive        a Meteor module name ("trail-follower", "highway-scan", "addon-elytra-fly"...);
 *                       add "active": false to require it off
 *   followStatus        trail-follower's status (Following, Backtracking, Investigating, ExploreArea,
 *                       Lost, Stuck) while it is on, else highway-scan's (Following, Investigating,
 *                       Backtracking) while that is on
 *   onHighway           {"within": 3} -- within that many blocks of a nether highway's centre line
 *   onGround            true/false
 *   movedAtLeast        horizontal blocks from where the account was when the clock started
 *   traceContains       text that must appear in a trace line written since the clock started
 *   baritoneInControl   text contained in the name of the Baritone process in control
 *
 * Failing has the black box write the dump and the flag like a logoff trip does; the file becomes
 * test-condition.failed.json. Passing renames it to test-condition.passed.json, the result inside.
 */
final class BlackBoxTest {
    enum Outcome { Running, Passed, Failed }

    private static final Set<String> KEYS = Set.of(
        "minY", "maxY", "dimension", "near", "farFrom", "moduleActive", "active", "followStatus",
        "onGround", "movedAtLeast", "traceContains", "baritoneInControl", "onHighway"
    );

    final JsonObject spec;
    final String name;
    final int withinSeconds;
    final JsonObject startWhen;
    final JsonArray expect;
    final JsonArray never;

    private long startedAtMs;
    private double startX, startZ;
    private long traceCursor;

    //seconds the test has been judged for: one per evaluation, which is once a second in a real
    //world and never in the queue or out of a world -- a deadline is time the account had to act
    private long ranSeconds;

    private String failReason;
    private String lastUnmet;

    private BlackBoxTest(JsonObject spec) {
        this.spec = spec;
        this.name = spec.has("name") ? spec.get("name").getAsString() : "unnamed test";
        this.withinSeconds = spec.has("withinSeconds") ? spec.get("withinSeconds").getAsInt() : 0;
        this.startWhen = spec.has("startWhen") && spec.get("startWhen").isJsonObject() ? spec.getAsJsonObject("startWhen") : null;
        this.expect = spec.has("expect") && spec.get("expect").isJsonArray() ? spec.getAsJsonArray("expect") : new JsonArray();
        this.never = spec.has("never") && spec.get("never").isJsonArray() ? spec.getAsJsonArray("never") : new JsonArray();
    }

    /** Parses and checks the file; throws with a readable message when it cannot be used. */
    static BlackBoxTest load(Path file) throws Exception {
        JsonObject spec = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        BlackBoxTest test = new BlackBoxTest(spec);

        if (test.startWhen != null) validate(test.startWhen);
        for (JsonElement e : test.expect) validate(e.getAsJsonObject());
        for (JsonElement e : test.never) validate(e.getAsJsonObject());

        if (test.expect.isEmpty() && test.never.isEmpty()) {
            throw new IllegalArgumentException("a test needs at least one expect or never condition");
        }

        return test;
    }

    private static void validate(JsonObject cond) {
        for (String key : cond.keySet()) {
            if (!KEYS.contains(key)) throw new IllegalArgumentException("unknown condition key '" + key + "' in " + cond);
        }
    }

    String failReason() {
        return failReason;
    }

    /** Evaluates one step. Only to be called in a real world, on the render thread. */
    Outcome evaluate(BlackBox box, long nowMs) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.world == null) return Outcome.Running;

        if (startedAtMs == 0) {
            if (startWhen != null && !holds(startWhen, box)) return Outcome.Running;

            startedAtMs = nowMs;
            startX = mc.player.getX();
            startZ = mc.player.getZ();
            traceCursor = box.traceTotal();
            box.trace("TEST", "clock started for '" + name + "'" + (withinSeconds > 0 ? ", " + withinSeconds + " s to go" : ""));
        }

        ranSeconds++;

        for (JsonElement e : never) {
            JsonObject cond = e.getAsJsonObject();
            if (holds(cond, box)) {
                failReason = "never-condition met: " + cond;
                return Outcome.Failed;
            }
        }

        boolean allMet = true;
        lastUnmet = null;

        for (JsonElement e : expect) {
            JsonObject cond = e.getAsJsonObject();
            if (!holds(cond, box)) {
                allMet = false;
                lastUnmet = cond.toString();
                break;
            }
        }

        if (!expect.isEmpty() && allMet) return Outcome.Passed;

        if (withinSeconds > 0 && ranSeconds > withinSeconds) {
            if (expect.isEmpty()) return Outcome.Passed;

            failReason = "deadline of " + withinSeconds + " s passed, not met: " + lastUnmet;
            return Outcome.Failed;
        }

        return Outcome.Running;
    }

    /** The spec with the outcome written into it, for the renamed file and the flag. */
    JsonObject result(Outcome outcome, long nowMs) {
        JsonObject o = spec.deepCopy();
        o.addProperty("result", outcome.name().toLowerCase());
        o.addProperty("resultAt", nowMs);
        o.addProperty("startedAt", startedAtMs);
        o.addProperty("ranSeconds", ranSeconds);
        o.addProperty("wallSeconds", startedAtMs == 0 ? 0 : (nowMs - startedAtMs) / 1000);
        if (failReason != null) o.addProperty("failReason", failReason);
        return o;
    }

    private boolean holds(JsonObject cond, BlackBox box) {
        MinecraftClient mc = MinecraftClient.getInstance();
        int y = mc.player.getBlockY();

        if (cond.has("minY") && y < cond.get("minY").getAsInt()) return false;
        if (cond.has("maxY") && y > cond.get("maxY").getAsInt()) return false;

        if (cond.has("dimension") && !PlayerUtils.getDimension().name().equalsIgnoreCase(cond.get("dimension").getAsString())) return false;

        if (cond.has("near")) {
            JsonObject n = cond.getAsJsonObject("near");
            double d = Math.hypot(mc.player.getX() - n.get("x").getAsDouble(), mc.player.getZ() - n.get("z").getAsDouble());
            if (d > n.get("within").getAsDouble()) return false;
        }

        if (cond.has("farFrom")) {
            JsonObject n = cond.getAsJsonObject("farFrom");
            double d = Math.hypot(mc.player.getX() - n.get("x").getAsDouble(), mc.player.getZ() - n.get("z").getAsDouble());
            if (d < n.get("atLeast").getAsDouble()) return false;
        }

        if (cond.has("moduleActive")) {
            Module m = Modules.get().get(cond.get("moduleActive").getAsString());
            boolean wanted = !cond.has("active") || cond.get("active").getAsBoolean();
            if (m == null || m.isActive() != wanted) return false;
        }

        if (cond.has("followStatus") && !followStatus().equalsIgnoreCase(cond.get("followStatus").getAsString())) return false;

        if (cond.has("onGround") && mc.player.isOnGround() != cond.get("onGround").getAsBoolean()) return false;

        if (cond.has("onHighway")) {
            JsonObject h = cond.getAsJsonObject("onHighway");
            NetherHighways.Nearest road = NetherHighways.nearest(mc.player.getX(), mc.player.getZ());
            if (road == null || road.distance > h.get("within").getAsDouble()) return false;
        }

        if (cond.has("movedAtLeast")) {
            if (startedAtMs == 0) return false;
            double moved = Math.hypot(mc.player.getX() - startX, mc.player.getZ() - startZ);
            if (moved < cond.get("movedAtLeast").getAsDouble()) return false;
        }

        if (cond.has("traceContains") && !box.traceContainsSince(cond.get("traceContains").getAsString(), traceCursor)) return false;

        if (cond.has("baritoneInControl")
            && !Pathing.inControl().toLowerCase().contains(cond.get("baritoneInControl").getAsString().toLowerCase())) return false;

        return true;
    }

    private static String followStatus() {
        TrailFollower follower = TrailFollower.get();
        if (follower != null && follower.isActive()) return follower.status.name();

        HighwayScan hunt = HighwayScan.get();
        if (hunt != null && hunt.isActive()) return hunt.status.name();

        return "off";
    }
}
