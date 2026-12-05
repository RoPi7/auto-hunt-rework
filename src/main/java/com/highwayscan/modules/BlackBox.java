package com.highwayscan.modules;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.modules.elytrafly.AddonElytraFly;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.LavaEscape;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.game.ReceiveMessageEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.util.math.ChunkPos;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * The flight recorder, the old black box less its shutdown and its resume: what the account was
 * doing, kept so a run nobody watched can be looked into afterwards.
 *
 * Everything lives in the instance's debug folder:
 *
 *  - trace.log: the decision trace. Every prefixed chat line (the addon's, Meteor's, Baritone's),
 *    every change of state the modules go through -- the follower's and the hunt's status, mode and
 *    goal, the website's goal, regear, portal, lava escape, the portal errand, the flight, which
 *    Baritone process is in control -- and the position every few seconds. See BlackBoxTrace.
 *  - stuck-<time>.json.gz: a dump of the whole situation, written when a module logs the account
 *    off (logoff-trips) or a test fails: the blocks and entities around the account, its inventory,
 *    every module's settings and internal state, Baritone's state, what the chunk data holds for the
 *    chunks around, and the recent trace. See BlackBoxDump. Old dumps are swept by age and by count.
 *  - HARDSTUCK.json: the flag, beside the dump, pointing at it, the trace and the game log. A restart
 *    script can wait while it exists; whoever has looked into it deletes it.
 *  - test-condition.json: a check written by whoever is fixing a problem, run every second, that
 *    trips when the account does not do what the fix was for. See BlackBoxTest.
 *
 * The client is never stopped from here, and nothing is put back after a restart: that is
 * PersistentState's. The hardstuck guard is trail-follower's (Stuck group); its logoff is a logoff
 * trip here like any other a module decides on.
 *
 * Switched on with trail-follower and highway-scan (their toggle-black-box), and runs in the menus
 * too, so a client sitting at a disconnect screen still traces.
 */
public class BlackBox extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgDump = settings.createGroup("Dumps");

    private final ChatLog chat = ChatLog.importantOnly(this);

    private final Setting<Boolean> traceChat = sgGeneral.add(new BoolSetting.Builder()
        .name("trace-chat")
        .description("Write every prefixed chat line -- the addon's, Meteor's and Baritone's messages -- to the trace.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> tracePositionSeconds = sgGeneral.add(new IntSetting.Builder()
        .name("trace-position-seconds")
        .description("How often the account's position goes into the trace, in seconds.")
        .defaultValue(5)
        .min(1)
        .sliderRange(1, 60)
        .build()
    );

    private final Setting<Boolean> tests = sgGeneral.add(new BoolSetting.Builder()
        .name("test-conditions")
        .description("Run the check in debug/test-condition.json while in a world; failing it writes the dump and the flag.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> logoffTrips = sgGeneral.add(new BoolSetting.Builder()
        .name("logoff-trips")
        .description("Write the dump and the flag when a module logs the account off (better-auto-log, the follower and its hardstuck guard, the hunt, the regear, a find). A logoff or restart asked for over the website is not one.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> dumpRadius = sgDump.add(new IntSetting.Builder()
        .name("dump-radius-chunks")
        .description("How many chunks either way of the account a dump's blocks and entities cover.")
        .defaultValue(3)
        .min(1)
        .sliderRange(1, 6)
        .build()
    );

    private final Setting<Integer> chunkDataRadius = sgDump.add(new IntSetting.Builder()
        .name("chunk-data-radius-chunks")
        .description("How many chunks either way of the account the dump's chunk data (goals, old chunks, ages, the analysis readings) covers. Small per chunk, so it can reach further than the blocks do.")
        .defaultValue(12)
        .min(1)
        .sliderRange(1, 32)
        .build()
    );

    private final Setting<Integer> dumpYRangeSetting = sgDump.add(new IntSetting.Builder()
        .name("dump-y-range")
        .description("How far up and down from the account a dump's blocks reach.")
        .defaultValue(40)
        .min(4)
        .sliderRange(8, 128)
        .build()
    );

    private final Setting<Integer> keepDumpDays = sgDump.add(new IntSetting.Builder()
        .name("keep-dumps-days")
        .description("Dumps older than this are deleted.")
        .defaultValue(7)
        .min(1)
        .sliderRange(1, 60)
        .build()
    );

    private final Setting<Integer> keepDumpMax = sgDump.add(new IntSetting.Builder()
        .name("keep-dumps-max")
        .description("The oldest dumps beyond this many are deleted.")
        .defaultValue(99)
        .min(1)
        .sliderRange(1, 500)
        .build()
    );

    public BlackBox() {
        super(HighwayScanAddon.CATEGORY, "black-box", "Traces what the account does, and dumps the situation when a module logs it off or a test condition fails.");
        //ticks, chat and the join/leave events are wanted in the menus too: the trace should say what
        //a client sitting at a disconnect screen is doing
        runInMainMenu = true;
    }

    public static BlackBox get() {
        return Modules.get().get(BlackBox.class);
    }

    /** Switches the box on if it is off: the followers' companion switch. */
    public static void arm() {
        BlackBox box = get();
        if (box != null && !box.isActive()) box.toggle();
    }

    /** A trace line from anywhere in the addon; nothing when the box is off. */
    public static void log(String kind, String text) {
        BlackBox box = get();
        if (box != null) box.trace(kind, text);
    }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().setPrettyPrinting().create();

    static final String FLAG_FILE = "HARDSTUCK.json";
    static final String TEST_FILE = "test-condition.json";
    static final String TRACE_FILE = "trace.log";

    //how long in a real world before a test is judged: the modules' state has been put back by then
    private static final int TEST_AFTER_WORLD_TICKS = 40;

    private BlackBoxTrace trace;

    private int tick;
    private int worldTicks;
    private long lastPositionTraceMs;
    private boolean tripping;

    private final Map<String, String> lastState = new LinkedHashMap<>();

    private BlackBoxTest test;
    private long testFileModified;
    private boolean testLoadFailed;

    //--- lifecycle --------------------------------------------------------------------------------------

    @Override
    public void onActivate() {
        if (trace == null) trace = new BlackBoxTrace(debugDir().resolve(TRACE_FILE));

        trace("BOX", "black box on, instance " + mc.runDirectory.getAbsolutePath());
        sweepDumps();
    }

    @Override
    public void onDeactivate() {
        if (trace != null) {
            trace("BOX", "black box off");
            trace.close();
            trace = null;
        }

        lastState.clear();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onGameJoined(GameJoinedEvent event) {
        ServerInfo server = mc.getCurrentServerEntry();
        trace("GAME", "joined " + (server == null ? "a world" : server.address));
        lastState.clear();
        worldTicks = 0;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onGameLeft(GameLeftEvent event) {
        trace("GAME", "left the world");
        worldTicks = 0;
        if (trace != null) trace.flush();
    }

    @EventHandler
    private void onReceiveMessage(ReceiveMessageEvent event) {
        if (!traceChat.get() || trace == null) return;

        String text = event.getMessage().getString();
        if (text.isEmpty() || text.charAt(0) != '[') return;

        trace("CHAT", text);
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        tick++;
        if (trace == null) return;

        boolean inWorld = mc.player != null && mc.world != null;

        if (inWorld) {
            try {
                stateDiff();
            } catch (Throwable t) {
                HighwayScanAddon.LOG.warn("BlackBox: state trace failed", t);
            }
        }

        if (tick % 20 != 0) return;

        long now = System.currentTimeMillis();

        if (inWorld && !HighwayScan.inEndLoginLimbo()) {
            worldTicks += 20;

            if (now - lastPositionTraceMs >= tracePositionSeconds.get() * 1000L) {
                lastPositionTraceMs = now;
                tracePosition();
            }

            if (tests.get() && worldTicks >= TEST_AFTER_WORLD_TICKS) {
                try {
                    runTest(now);
                } catch (Throwable t) {
                    HighwayScanAddon.LOG.warn("BlackBox: test failed to run", t);
                }
            }
        } else {
            worldTicks = 0;
        }

        trace.flush();
    }

    //--- the trace ----------------------------------------------------------------------------------------

    void trace(String kind, String text) {
        if (trace == null) return;
        trace.line(kind, where(), text);
    }

    private String where() {
        if (mc.player == null || mc.world == null) return "t=" + tick + " @-";

        Dimension dim = PlayerUtils.getDimension();
        String d = dim == Dimension.Nether ? "N" : dim == Dimension.End ? "E" : "O";

        return "t=" + tick + " @" + mc.player.getBlockX() + "," + mc.player.getBlockY() + "," + mc.player.getBlockZ() + " " + d;
    }

    List<String> traceRecent(int n) {
        return trace == null ? List.of() : trace.recent(n);
    }

    long traceTotal() {
        return trace == null ? 0 : trace.total();
    }

    boolean traceContainsSince(String needle, long cursor) {
        return trace != null && trace.anyLineContains(needle, cursor);
    }

    private void tracePosition() {
        double speed = mc.player.getVelocity().horizontalLength() * 20.0;

        trace("POS", String.format("x=%.1f y=%.1f z=%.1f yaw=%.0f pitch=%.0f speed=%.1f b/s %s hp=%.0f food=%d",
            mc.player.getX(), mc.player.getY(), mc.player.getZ(), mc.player.getYaw(), mc.player.getPitch(), speed,
            mc.player.isGliding() ? "flying" : mc.player.isOnGround() ? "ground" : "air",
            mc.player.getHealth(), mc.player.getHungerManager().getFoodLevel()));
    }

    /**
     * The modules' state as a handful of short strings, and a trace line for whatever changed since
     * the last tick: the code-path log without a line of code in the paths themselves, every decision
     * showing as the state it leads to.
     */
    private void stateDiff() {
        Map<String, String> state = new LinkedHashMap<>();

        TrailFollower follower = TrailFollower.get();
        HighwayScan hunt = HighwayScan.get();
        AutoRegear regear = Modules.get().get(AutoRegear.class);
        AutoPortal autoPortal = Modules.get().get(AutoPortal.class);
        PortalSkipDetector detector = PortalSkipDetector.get();
        AddonElytraFly efly = AddonElytraFly.get();

        state.put("follower", follower.isActive() ? follower.status + "/" + follower.currentMode() : "off");
        state.put("followerGoal", follower.isActive() ? chunk(follower.goal) : "-");
        state.put("hunt", hunt.isActive() ? hunt.status.name() : "off");
        state.put("huntGoal", hunt.isActive() ? chunk(hunt.goal) : "-");
        state.put("remoteGoal", chunk(RemoteFoundation.get().remoteGoal()));
        state.put("regear", regear.isActive() ? (regear.currentlyRegearing ? "regearing" : "idle") : "off");
        state.put("autoPortal", autoPortal.phase());
        state.put("lavaEscape", LavaEscape.get().phaseName());
        state.put("portalErrand", detector.errandUnderWay() ? "under way" : "none");
        state.put("efly", efly.isActive() ? efly.mode.get().name() : "off");
        state.put("baritone", Pathing.inControl() + " " + Pathing.goalText());

        //ground against air is not a state worth a line: a bounce flight flips it twice a second,
        //and the position line says it anyway
        state.put("player", (mc.player.isGliding() ? "flying" : "walking")
            + (mc.player.isInLava() ? " lava" : "") + (mc.player.isTouchingWater() ? " water" : "")
            + (mc.player.getVehicle() != null ? " riding" : "") + " " + PlayerUtils.getDimension());

        List<String> changes = new ArrayList<>();
        for (Map.Entry<String, String> e : state.entrySet()) {
            String old = lastState.get(e.getKey());
            if (!Objects.equals(old, e.getValue())) changes.add(e.getKey() + ": " + (old == null ? "?" : old) + " -> " + e.getValue());
        }

        lastState.clear();
        lastState.putAll(state);

        if (!changes.isEmpty()) trace("STATE", String.join(" | ", changes));
    }

    private static String chunk(ChunkPos pos) {
        return pos == null ? "-" : pos.x + "," + pos.z;
    }

    //--- tripping: dump and flag ----------------------------------------------------------------------------

    /**
     * A logoff a module decided on, as RemoteFoundation carries it out: called before the disconnect,
     * so the dump still holds the world around the account. The website's logoffs do not come here.
     */
    public static void noteLogoff(String text) {
        BlackBox box = get();
        if (box == null || !box.isActive()) return;

        if (!box.logoffTrips.get()) {
            box.trace("LOGOFF", text + " (no dump, logoff-trips is off)");
            return;
        }

        JsonObject extra = new JsonObject();
        extra.addProperty("logoff", text);
        box.trip("logoff", text, extra);
    }

    /**
     * Writes the dump and the flag. On the render thread only, since the world is read for the dump:
     * from elsewhere it is handed there, and by then the account may be out of the world.
     */
    public void trip(String reason, String summary, JsonObject extra) {
        if (!isActive() || tripping) return;

        if (!mc.isOnThread()) {
            mc.execute(() -> trip(reason, summary, extra));
            return;
        }

        tripping = true;
        try {
            trace("TRIP", reason + ": " + summary);
            if (trace != null) trace.flush();

            Path dump = null;
            try {
                dump = BlackBoxDump.write(this, reason, summary, extra);
            } catch (Throwable t) {
                HighwayScanAddon.LOG.error("BlackBox: dump failed", t);
            }

            sweepDumps();
            writeFlag(reason, summary, dump, extra);

            chat.important("[BlackBox] " + reason + ": " + summary + (dump == null ? "" : " -- dump " + dump.getFileName()));
            HighwayScanAddon.LOG.warn("BlackBox tripped ({}): {} -- dump {}", reason, summary, dump);
        } finally {
            tripping = false;
        }
    }

    private void writeFlag(String reason, String summary, Path dump, JsonObject extra) {
        JsonObject flag = new JsonObject();
        flag.addProperty("time", LocalDateTime.now().toString());
        flag.addProperty("epochMs", System.currentTimeMillis());
        flag.addProperty("reason", reason);
        flag.addProperty("summary", summary);
        flag.addProperty("instance", mc.runDirectory.getAbsolutePath());
        flag.addProperty("username", mc.getSession().getUsername());

        ServerInfo server = mc.getCurrentServerEntry();
        flag.addProperty("server", server == null ? null : server.address);

        flag.addProperty("dump", dump == null ? null : dump.toAbsolutePath().toString());
        flag.addProperty("trace", debugDir().resolve(TRACE_FILE).toAbsolutePath().toString());
        flag.addProperty("latestLog", mc.runDirectory.toPath().resolve("logs/latest.log").toAbsolutePath().toString());

        if (mc.player != null && mc.world != null) {
            JsonObject pos = new JsonObject();
            pos.addProperty("dimension", PlayerUtils.getDimension().name());
            pos.add("pos", BlackBoxDump.vec(mc.player.getX(), mc.player.getY(), mc.player.getZ()));
            flag.add("position", pos);
        }

        if (extra != null) flag.add("extra", extra);

        writeJson(debugDir().resolve(FLAG_FILE), flag);
    }

    //--- test conditions --------------------------------------------------------------------------------------

    private void runTest(long now) throws IOException {
        Path file = debugDir().resolve(TEST_FILE);

        if (!Files.exists(file)) {
            if (test != null) {
                trace("TEST", "test file gone, '" + test.name + "' dropped");
                test = null;
            }
            testLoadFailed = false;
            return;
        }

        long modified = Files.getLastModifiedTime(file).toMillis();

        if (test == null || modified != testFileModified) {
            testFileModified = modified;

            try {
                test = BlackBoxTest.load(file);
                testLoadFailed = false;
                //the name only: the spec holds the very text a traceContains condition looks for,
                //and in the trace it would match itself
                trace("TEST", "loaded '" + test.name + "'" + (test.withinSeconds > 0 ? ", " + test.withinSeconds + " s once started" : ""));
                chat.important("[BlackBox] test condition loaded: " + test.name);
            } catch (Exception e) {
                test = null;
                if (!testLoadFailed) {
                    testLoadFailed = true;
                    trace("TEST", "test file cannot be used: " + e.getMessage());
                    chat.important("[BlackBox] the test condition file cannot be used: " + e.getMessage());
                }
                return;
            }
        }

        BlackBoxTest.Outcome outcome = test.evaluate(this, now);
        if (outcome == BlackBoxTest.Outcome.Running) return;

        JsonObject result = test.result(outcome, now);
        BlackBoxTest finished = test;
        test = null;

        if (outcome == BlackBoxTest.Outcome.Passed) {
            writeJson(file.resolveSibling("test-condition.passed.json"), result);
            Files.deleteIfExists(file);
            trace("TEST", "PASSED '" + finished.name + "'");
            chat.important("[BlackBox] test condition passed: " + finished.name);
            return;
        }

        writeJson(file.resolveSibling("test-condition.failed.json"), result);
        Files.deleteIfExists(file);
        trace("TEST", "FAILED '" + finished.name + "': " + finished.failReason());

        JsonObject extra = new JsonObject();
        extra.add("test", result);
        trip("test-failed", "'" + finished.name + "': " + finished.failReason(), extra);
    }

    //--- files ----------------------------------------------------------------------------------------------

    Path debugDir() {
        Path dir = mc.runDirectory.toPath().resolve("debug");

        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            HighwayScanAddon.LOG.warn("BlackBox: debug folder {} cannot be made: {}", dir, e.toString());
        }

        return dir;
    }

    int dumpRadiusChunks() {
        return dumpRadius.get();
    }

    int chunkDataRadiusChunks() {
        return chunkDataRadius.get();
    }

    int dumpYRange() {
        return dumpYRangeSetting.get();
    }

    private void writeJson(Path file, JsonObject json) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(json), StandardCharsets.UTF_8);
        } catch (IOException e) {
            HighwayScanAddon.LOG.error("BlackBox: {} could not be written", file, e);
        }
    }

    /** Deletes dumps older than keep-dumps-days, and the oldest beyond keep-dumps-max. */
    private void sweepDumps() {
        Path dir = debugDir();
        List<Path> dumps = new ArrayList<>();

        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("stuck-") && n.endsWith(".json.gz");
            }).forEach(dumps::add);
        } catch (IOException e) {
            return;
        }

        dumps.sort((a, b) -> Long.compare(modified(a), modified(b)));

        long cutoff = Instant.now().toEpochMilli() - keepDumpDays.get() * 86_400_000L;
        int removed = 0;

        for (int i = 0; i < dumps.size(); i++) {
            Path p = dumps.get(i);
            boolean tooOld = modified(p) < cutoff;
            boolean tooMany = dumps.size() - i > keepDumpMax.get();

            if (!tooOld && !tooMany) break;

            try {
                Files.deleteIfExists(p);
                removed++;
            } catch (IOException ignored) {
            }
        }

        if (removed > 0) trace("BOX", "swept " + removed + " old dump(s)");
    }

    private static long modified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }
}
