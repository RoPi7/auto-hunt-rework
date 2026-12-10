package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.PersistentState;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A button rather than a mode, the old clear-everything: switched on, it clears what the modules are
 * in the middle of -- the portal errand, the hunts' investigations and ways back, the website's goal
 * and routine, the regear when asked to -- and switches itself off again with the next tick. Nothing
 * else is switched on or off by it: a hunt that is on starts afresh, the one an errand had switched off
 * stays off.
 *
 * The same clear is behind remote-foundation's button, and the website has its own switches for the
 * errand, the routine and the goal. With adaptive-mode those three are cleared by themselves as soon as
 * somebody touches the keyboard or the mouse: an account played by hand should not walk off to a goal
 * set hours ago.
 *
 * Also where {@link PersistentState}, the memory across disconnects, has its settings. Both work while
 * this module is off, which it is but for a tick at a time.
 */
public class ClearState extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgPersistent = settings.createGroup("Persistent state");

    public final Setting<Boolean> clearErrand = sgGeneral.add(new BoolSetting.Builder()
        .name("clear-errand")
        .description("Ends portal-skip-detector's errand or one still waiting for a takeoff, auto-portal's build and hiding-spot-finder's parking. Trail-follower stays off if one of them had switched it off.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> clearTrail = sgGeneral.add(new BoolSetting.Builder()
        .name("clear-trail")
        .description("Highway-scan and trail-follower start afresh where they are: the investigation, the way back, the goal and the goals set aside for the run are dropped.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> clearRegear = sgGeneral.add(new BoolSetting.Builder()
        .name("clear-regear")
        .description("Ends a regear under way. Off by default: in the middle of one the shulker box stands in the world, and ending it leaves the box there (chat says where).")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> clearRoutine = sgGeneral.add(new BoolSetting.Builder()
        .name("clear-routine")
        .description("Drops the routine waiting for the website's goal, and the account's routine list on the website.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> clearGoal = sgGeneral.add(new BoolSetting.Builder()
        .name("clear-goal")
        .description("Forgets the goal the website set, and drops one still pending there; ends a travel, whoever started it.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> adaptiveMode = sgGeneral.add(new BoolSetting.Builder()
        .name("adaptive-mode")
        .description("Clear the errand, the routine and the goal, as far as they are switched on above, as soon as real keyboard or mouse input shows somebody is there. Works while this module is off.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> resume = sgPersistent.add(new BoolSetting.Builder()
        .name("resume")
        .description("Keep what the modules are in the middle of in a file, and carry on with it after a disconnect, a restart or a crash. Works while this module is off.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> resumeMaxAgeHours = sgPersistent.add(new IntSetting.Builder()
        .name("resume-max-age-hours")
        .description("How old that may be to still be carried on with. Older, everything starts afresh.")
        .defaultValue(24)
        .min(1)
        .sliderRange(1, 72)
        .visible(resume::get)
        .build()
    );

    private final ChatLog chat = ChatLog.importantOnly(this);

    /** Where a clear came from; the names are the website's. */
    public enum Origin { click, adaptive, website }

    private boolean switchOffNextTick = false;

    public ClearState() {
        super(HighwayScanAddon.CATEGORY, "clear-state", "Clears what the modules are in the middle of, then switches itself off. Also holds the settings of what is kept across a disconnect.");

        //also at the main menu, where what waits to be carried on with is cleared
        runInMainMenu = true;

        //for the life of the client: the module is on for a tick at a time
        MeteorClient.EVENT_BUS.subscribe(new ActivityWatch());
    }

    public static ClearState get() {
        return Modules.get().get(ClearState.class);
    }

    public ChatLog chatLog() {
        return chat;
    }

    @Override
    public void onActivate() {
        press();
        switchOffNextTick = true;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!switchOffNextTick) return;
        switchOffNextTick = false;
        if (isActive()) toggle();
    }

    /** The button, here and in remote-foundation: everything switched on above. */
    public void press() {
        clear(Origin.click, clearErrand.get(), clearTrail.get(), clearRegear.get(), clearRoutine.get(), clearGoal.get());
    }

    /**
     * Clears what the flags ask for and says what there was to clear. The website is told, so it drops
     * its routine list and pending goal as well, unless it was the one to ask. On the client thread.
     */
    public void clear(Origin origin, boolean errand, boolean trail, boolean regear, boolean routine, boolean goal) {
        Modules modules = Modules.get();
        List<String> done = new ArrayList<>();
        Set<String> forget = new HashSet<>();

        Set<String> waiting = PersistentState.waiting();

        if (errand) {
            add(done, modules.get(PortalSkipDetector.class).clearErrand());
            add(done, modules.get(AutoPortal.class).clearBuild());
            add(done, modules.get(HidingSpotFinder.class).clearParking());
            forget.addAll(List.of(PersistentState.ERRAND, PersistentState.PORTAL, PersistentState.HIDING));
        }

        //the goal ahead of the trail, which may have it as its own
        RemoteFoundation remote = RemoteFoundation.get();
        if (routine || goal) {
            add(done, remote.clearWebsite(routine, goal));
            if (goal) forget.add(PersistentState.REMOTE);
        }

        //a travel goes somewhere as much as the website's goal does, whoever started it
        if (goal) {
            add(done, Travel.get().clearTravel());
            forget.add(PersistentState.TRAVEL);
        }

        if (trail) {
            add(done, modules.get(HighwayScan.class).clearTrail());
            add(done, modules.get(TrailFollower.class).clearTrail());
            forget.addAll(List.of(PersistentState.HUNT, PersistentState.FOLLOWER));
        }

        if (regear) {
            add(done, modules.get(AutoRegear.class).clearRegear());
            forget.add(PersistentState.REGEAR);
        }

        waiting.retainAll(forget);
        if (!waiting.isEmpty()) done.add("what was kept of " + String.join(", ", waiting) + " forgotten");

        PersistentState.forget(forget, routine);

        String what = done.isEmpty() ? "nothing was under way" : String.join("; ", done);
        chat.important("[ClearState] " + (origin == Origin.website ? "for the website: " : origin == Origin.adaptive ? "somebody is at the keyboard: " : "") + what);
        HighwayScanAddon.LOG.info("ClearState ({}): {}", origin, what);

        if (origin != Origin.website) remote.postClear(errand, routine, goal, origin.name());
    }

    private static void add(List<String> done, String what) {
        if (what != null) done.add(what);
    }

    /**
     * Adaptive mode. Only input newer than the last tick's counts, so switching it on does not clear on
     * input from before, and a goal that arrives while nobody touches anything stays until somebody does.
     */
    private class ActivityWatch {
        private long lastSeenInputMs = -1;

        @EventHandler
        private void onTick(TickEvent.Post event) {
            BetterAutoLog autoLog = BetterAutoLog.get();
            if (autoLog == null) return;

            long input = autoLog.lastRealInputMs();
            boolean fresh = lastSeenInputMs >= 0 && input > lastSeenInputMs;
            lastSeenInputMs = input;

            if (!fresh || !adaptiveMode.get() || mc.player == null || mc.world == null) return;

            PortalSkipDetector detector = PortalSkipDetector.get();
            RemoteFoundation remote = RemoteFoundation.get();
            boolean underWay = clearErrand.get() && detector.errandUnderWay()
                || clearRoutine.get() && remote.routineWaiting()
                || clearGoal.get() && (remote.remoteGoal() != null || Travel.get().isActive());

            if (underWay) clear(Origin.adaptive, clearErrand.get(), false, false, clearRoutine.get(), clearGoal.get());
        }
    }
}
