package com.highwayscan.utils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.modules.AutoPortal;
import com.highwayscan.modules.AutoRegear;
import com.highwayscan.modules.ClearState;
import com.highwayscan.modules.HidingSpotFinder;
import com.highwayscan.modules.HighwayScan;
import com.highwayscan.modules.PortalSkipDetector;
import com.highwayscan.modules.RemoteFoundation;
import com.highwayscan.modules.TrailFollower;
import com.highwayscan.modules.Travel;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.network.MeteorExecutor;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.client.world.ClientWorld;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * What the modules were in the middle of, kept across a disconnect or a crash.
 *
 * Meteor runs onDeactivate and onActivate of every active module around each rejoin, and all of them
 * start over there. For a module by itself that is fine; for the ones that hand the account to each
 * other it is not: a regear began again with its shulker box still standing in the world, a portal
 * was built beside the one just lit, and the trail follower the portal errand had switched off for
 * its time stayed off for good.
 *
 * So the state of these modules goes into {@link #FILE}: whenever one of them moves on to something
 * else, every few seconds, and as the world is left, ahead of Meteor's own handling of that. Back in a
 * real world -- not the login limbo -- the modules are held for a moment ({@link #holding}) until the
 * ground and the inventory have come in, and then given their state back in the order that keeps them
 * from fighting: the website's goal, the errand, the hunts, the portal and last the regear.
 *
 * Nothing is kept of a module that was off or ended by itself, and nothing is written before the last
 * state has been given back. After a crash, which Meteor saves no module switches for, the modules
 * here are also switched to what they were -- the ones nobody has touched since the launch.
 *
 * Subscribed for the life of the client. The settings are clear-state's.
 */
public final class PersistentState {
    /** In the game folder, beside the chunk data. */
    public static final Path FILE = Path.of("highway-scan-state.json");

    //how the states are called in the file
    public static final String REMOTE = "remote-foundation";
    public static final String ERRAND = "portal-skip-detector";
    public static final String HIDING = "hiding-spot-finder";
    public static final String HUNT = "highway-scan";
    public static final String FOLLOWER = "trail-follower";
    public static final String PORTAL = "auto-portal";
    public static final String REGEAR = "auto-regear";
    public static final String TRAVEL = "travel";
    private static final List<String> PARTS = List.of(REMOTE, ERRAND, HIDING, TRAVEL, HUNT, FOLLOWER, PORTAL, REGEAR);

    private static final long WRITE_EVERY_MS = 5_000;

    //the modules are held this long in a world, and longer while the chunks right around the account
    //have not come in
    private static final int SETTLE_TICKS = 20;
    private static final int SETTLE_MAX_TICKS = 20 * 30;

    //further than this from where the account was, in the same dimension, is somewhere else: a death,
    //a teleport. No state but the errand's and the website's means anything there
    private static final double SAME_PLACE_BLOCKS = 512;

    private static final PersistentState INSTANCE = new PersistentState();

    private PersistentState() {
    }

    public static void register() {
        MeteorClient.EVENT_BUS.subscribe(INSTANCE);
    }

    /** Whether the modules are to keep still: just joined with the state not given back yet, or in the login limbo. */
    public static boolean holding() {
        return !INSTANCE.applied || HighwayScan.inEndLoginLimbo();
    }

    //true until the first join: nothing to give back to a module that runs in no world
    private boolean applied = true;
    private ClientWorld lastWorld = null;
    private int settledTicks = 0;

    //where the account was on the last tick: as the world is left there may already be another one
    private String server = "";
    private Dimension dimension = null;
    private ClientWorld sampledWorld = null;
    private double x, y, z;

    private String lastSignature = "";
    private long lastWrittenMs = 0;

    //the modules as Meteor switched them on at launch: one switched since then was switched by somebody
    private Set<String> activeAtLaunch = null;
    private boolean firstJoin = true;

    //--- the modules ------------------------------------------------------------------------------------------

    /** The modules whose on and off is put back after a crash, the ones that switch others off first. */
    private static List<Module> watched() {
        Modules modules = Modules.get();
        return List.of(modules.get(HighwayScan.class), modules.get(TrailFollower.class), modules.get(PortalSkipDetector.class),
            modules.get(HidingSpotFinder.class), modules.get(Travel.class), modules.get(AutoPortal.class), modules.get(AutoRegear.class));
    }

    private static Set<String> activeNames() {
        Set<String> names = new HashSet<>();
        for (Module module : watched()) if (module.isActive()) names.add(module.name);
        return names;
    }

    //--- events --------------------------------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onGameJoined(GameJoinedEvent event) {
        applied = false;
        settledTicks = 0;
        lastWorld = null;
    }

    /** Ahead of Meteor's own handler, which resets every module. Once per world: the modules are empty after it. */
    @EventHandler(priority = EventPriority.HIGHEST)
    private void onGameLeft(GameLeftEvent event) {
        if (!applied || dimension == null) return;
        applied = false;

        if (ClearState.get().resume.get()) save(true, true);
        else delete();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onTick(TickEvent.Post event) {
        if (activeAtLaunch == null) activeAtLaunch = activeNames();
        if (mc.player == null || mc.world == null) return;

        if (mc.world != lastWorld) {
            lastWorld = mc.world;
            settledTicks = 0;
        }

        //nothing of the limbo is the account's: neither its position nor what the modules do there
        if (HighwayScan.inEndLoginLimbo()) {
            settledTicks = 0;
            return;
        }

        if (!applied) {
            if (mc.player.getHealth() <= 0) return;

            settledTicks++;
            if (settledTicks < SETTLE_TICKS) return;
            if (settledTicks < SETTLE_MAX_TICKS && (!ChunkLoading.playerPlaced() || ChunkLoading.distanceToUnloaded(2) <= 2)) return;

            sample();
            try {
                giveBack();
            } catch (RuntimeException e) {
                HighwayScanAddon.LOG.error("PersistentState: the saved state could not be given back", e);
            }
            applied = true;
            lastSignature = "";
            return;
        }

        sample();
        if (!ClearState.get().resume.get()) return;

        String signature = signature();
        long now = System.currentTimeMillis();
        if (signature.equals(lastSignature) && now - lastWrittenMs < WRITE_EVERY_MS) return;

        lastSignature = signature;
        lastWrittenMs = now;
        save(false, false);
    }

    private void sample() {
        if (mc.world != sampledWorld) {
            sampledWorld = mc.world;
            server = Utils.getWorldName();
        }
        dimension = PlayerUtils.getDimension();
        x = mc.player.getX();
        y = mc.player.getY();
        z = mc.player.getZ();
    }

    //what is written at once rather than with the next few seconds: a step taken, a module switched
    private static String signature() {
        Modules modules = Modules.get();
        return activeNames()
            + "|" + modules.get(HighwayScan.class).status
            + "|" + modules.get(TrailFollower.class).status
            + "|" + modules.get(PortalSkipDetector.class).getInfoString()
            + "|" + modules.get(AutoRegear.class).getInfoString()
            + "|" + modules.get(RemoteFoundation.class).remoteGoal();
    }

    //--- writing ------------------------------------------------------------------------------------------------

    /** Everything there is to keep. clean: written as the world was left, so Meteor has saved its module switches too. */
    private JsonObject snapshot(boolean clean) {
        Modules modules = Modules.get();

        JsonObject o = new JsonObject();
        o.addProperty("savedAt", System.currentTimeMillis());
        o.addProperty("clean", clean);
        o.addProperty("username", mc.getSession().getUsername());
        o.addProperty("server", server);
        o.addProperty("dimension", dimension.name());
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        o.add("active", StateJson.array(activeNames()));

        add(o, REMOTE, modules.get(RemoteFoundation.class).saveState());
        add(o, ERRAND, modules.get(PortalSkipDetector.class).saveState());
        add(o, HIDING, modules.get(HidingSpotFinder.class).saveState());
        add(o, TRAVEL, modules.get(Travel.class).saveState());
        add(o, HUNT, modules.get(HighwayScan.class).saveState());
        add(o, FOLLOWER, modules.get(TrailFollower.class).saveState());
        add(o, PORTAL, modules.get(AutoPortal.class).saveState());
        add(o, REGEAR, modules.get(AutoRegear.class).saveState());
        return o;
    }

    private static void add(JsonObject o, String key, JsonObject state) {
        if (state != null) o.add(key, state);
    }

    private long lastQueued = 0;
    private long lastStored = 0;
    private boolean writeFailed = false;

    //a state that cannot be put together is no reason to take the game down in the middle of leaving a world
    private void save(boolean clean, boolean now) {
        try {
            write(snapshot(clean), now);
        } catch (RuntimeException e) {
            HighwayScanAddon.LOG.error("PersistentState: the state could not be put together", e);
        }
    }

    private void write(JsonObject state, boolean now) {
        String json = state.toString();
        long number = ++lastQueued;
        if (now) store(number, json);
        else MeteorExecutor.execute(() -> store(number, json));
    }

    //beside the file and then over it, so a kill in the middle leaves the one before; an older state
    //that comes late is dropped
    private synchronized void store(long number, String json) {
        if (number < lastStored) return;
        lastStored = number;

        try {
            Path beside = FILE.resolveSibling(FILE.getFileName() + ".tmp");
            Files.writeString(beside, json, StandardCharsets.UTF_8);
            Files.move(beside, FILE, StandardCopyOption.REPLACE_EXISTING);
            writeFailed = false;
        } catch (IOException e) {
            if (!writeFailed) HighwayScanAddon.LOG.error("PersistentState: {} could not be written", FILE, e);
            writeFailed = true;
        }
    }

    private synchronized void delete() {
        lastStored = ++lastQueued;
        try {
            Files.deleteIfExists(FILE);
        } catch (IOException e) {
            HighwayScanAddon.LOG.error("PersistentState: {} could not be deleted", FILE, e);
        }
    }

    private synchronized JsonObject read() {
        try {
            if (!Files.exists(FILE)) return null;
            JsonElement parsed = JsonParser.parseString(Files.readString(FILE, StandardCharsets.UTF_8));
            return parsed instanceof JsonObject o ? o : null;
        } catch (IOException | RuntimeException e) {
            HighwayScanAddon.LOG.error("PersistentState: {} could not be read", FILE, e);
            return null;
        }
    }

    /**
     * Something was cleared: its states go out of the file at once, so that neither a restart in the
     * next seconds nor a join that has not been given its state yet brings them back. In a world the
     * modules themselves have been cleared by now and the file is written from them.
     */
    public static void forget(Set<String> parts, boolean routine) {
        if (parts.isEmpty() && !routine) return;
        if (INSTANCE.applied && mc.world != null && INSTANCE.dimension != null) {
            if (ClearState.get().resume.get()) INSTANCE.save(false, true);
            return;
        }

        JsonObject o = INSTANCE.read();
        if (o == null) return;

        for (String part : parts) o.remove(part);
        JsonObject remote = StateJson.object(o, REMOTE);
        if (routine && remote != null) remote.remove(RemoteFoundation.ROUTINE);
        Set<String> active = new HashSet<>(StateJson.strings(o, "active"));
        //an errand, a portal or a regear is the module being on; the hunts stay on without a state
        if (parts.contains(PORTAL)) active.remove(PORTAL);
        if (parts.contains(REGEAR)) active.remove(REGEAR);
        o.add("active", StateJson.array(active));
        INSTANCE.write(o, true);
    }

    /** The states waiting in the file to be given back, for saying what a clear ahead of that takes away. */
    public static Set<String> waiting() {
        Set<String> waiting = new HashSet<>();
        if (INSTANCE.applied && mc.world != null) return waiting;
        JsonObject o = INSTANCE.read();
        if (o != null) for (String part : PARTS) if (StateJson.object(o, part) != null) waiting.add(part);
        return waiting;
    }

    //--- giving it back ---------------------------------------------------------------------------------------

    private void giveBack() {
        Modules modules = Modules.get();
        AutoRegear regear = modules.get(AutoRegear.class);
        AutoPortal portal = modules.get(AutoPortal.class);

        boolean freshClient = firstJoin;
        firstJoin = false;

        JsonObject saved = ClearState.get().resume.get() ? read() : null;
        String refused = saved == null ? null : refusal(saved);
        if (refused != null) {
            boolean anything = false;
            for (String part : PARTS) anything |= saved.has(part);
            if (anything) say("not picking up what the modules were doing: " + refused);
            saved = null;
        }

        if (saved == null) {
            if (regear.isActive()) regear.startAfresh();
            return;
        }

        if (freshClient && !StateJson.bool(saved, "clean")) switchBack(new HashSet<>(StateJson.strings(saved, "active")));

        Dimension savedDimension = StateJson.constant(saved, "dimension", Dimension.class, null);
        double moved = Math.hypot(StateJson.number(saved, "x", 0) - x, StateJson.number(saved, "z", 0) - z);
        boolean sameDimension = savedDimension == dimension;
        boolean samePlace = sameDimension && moved <= SAME_PLACE_BLOCKS;
        String elsewhere = samePlace ? null : sameDimension ? Math.round(moved) + " blocks from there now" : "in the " + dimension + " now, not the " + savedDimension;

        List<String> done = new ArrayList<>();
        List<String> dropped = new ArrayList<>();

        JsonObject state = StateJson.object(saved, REMOTE);
        if (state != null) note(done, modules.get(RemoteFoundation.class).resumeState(state));

        //the errand crosses dimensions, so only a jump within one ends it
        state = StateJson.object(saved, ERRAND);
        if (state != null && modules.get(PortalSkipDetector.class).isActive()) {
            note(done, modules.get(PortalSkipDetector.class).resumeState(state, sameDimension && !samePlace, saved.has(PORTAL)));
        }

        JsonObject regearState = regear.isActive() && samePlace ? StateJson.object(saved, REGEAR) : null;

        state = StateJson.object(saved, HIDING);
        if (state != null && modules.get(HidingSpotFinder.class).isActive()) {
            if (samePlace) note(done, modules.get(HidingSpotFinder.class).resumeState(state));
            else dropped.add("the parking of hiding-spot-finder");
        }

        //planned afresh from wherever the account is, so wherever that is
        state = StateJson.object(saved, TRAVEL);
        if (state != null) note(done, modules.get(Travel.class).resumeState(state));

        state = StateJson.object(saved, HUNT);
        if (state != null && modules.get(HighwayScan.class).isActive()) {
            if (samePlace) note(done, modules.get(HighwayScan.class).resumeState(state, regearState != null));
            else drop(dropped, "highway-scan's ", state);
        }

        state = StateJson.object(saved, FOLLOWER);
        if (state != null && modules.get(TrailFollower.class).isActive()) {
            if (samePlace) note(done, modules.get(TrailFollower.class).resumeState(state, regearState != null));
            else drop(dropped, "trail-follower's ", state);
        }

        state = StateJson.object(saved, PORTAL);
        if (state != null && portal.isActive()) note(done, portal.resumeState(state, sameDimension, samePlace));

        //last: the hunts stand aside for a regear from its first tick on
        if (regearState != null) {
            note(done, regear.resumeState(regearState));
        } else if (regear.isActive()) {
            JsonObject lost = StateJson.object(saved, REGEAR);
            String box = lost == null ? null : AutoRegear.boxLeftAt(lost);
            if (box != null) say("the regear's shulker box was left at " + box + " in the " + savedDimension);
            regear.startAfresh();
        }

        if (!done.isEmpty()) say("picked up from " + age(saved) + " ago: " + String.join("; ", done));
        if (!dropped.isEmpty()) say("starting afresh instead of " + String.join(" and ", dropped) + ": the account is " + elsewhere);
    }

    private static void drop(List<String> dropped, String whose, JsonObject state) {
        String status = StateJson.string(state, "status");
        if (!"Following".equals(status)) dropped.add(whose + status);
    }

    private static void note(List<String> done, String what) {
        if (what != null) done.add(what);
    }

    /** Why a saved state is not for this account here and now, or null. */
    private String refusal(JsonObject saved) {
        if (!mc.getSession().getUsername().equals(StateJson.string(saved, "username"))) return "they were another account's";
        if (!server.equals(StateJson.string(saved, "server"))) return "that was on another server";

        long ageMs = System.currentTimeMillis() - (long) StateJson.number(saved, "savedAt", 0);
        int hours = ClearState.get().resumeMaxAgeHours.get();
        if (ageMs > hours * 3_600_000L) return "that was " + age(saved) + " ago, more than resume-max-age-hours (" + hours + ")";
        return null;
    }

    private static String age(JsonObject saved) {
        long seconds = Math.max(0, (System.currentTimeMillis() - (long) StateJson.number(saved, "savedAt", 0)) / 1000);
        if (seconds < 120) return seconds + " s";
        if (seconds < 7200) return seconds / 60 + " min";
        return seconds / 3600 + " h";
    }

    /**
     * After a crash: the modules switched to what they were when the state was written -- Meteor only
     * saves its own switches as a world is left. One switched since the launch is left as it is. Off
     * before on: highway-scan and trail-follower switch each other off.
     */
    private void switchBack(Set<String> active) {
        List<String> switched = new ArrayList<>();

        for (boolean on : new boolean[]{false, true}) {
            for (Module module : watched()) {
                if (active.contains(module.name) != on || module.isActive() == on) continue;
                if (activeAtLaunch.contains(module.name) != module.isActive()) continue;
                module.toggle();
                switched.add(module.name + (on ? " on" : " off"));
            }
        }

        if (!switched.isEmpty()) say("the client went down with the world open -- switched back: " + String.join(", ", switched));
    }

    private static void say(String message) {
        ClearState.get().chatLog().important("[PersistentState] " + message);
        HighwayScanAddon.LOG.info("PersistentState: {}", message);
    }
}
