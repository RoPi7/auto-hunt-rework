package com.highwayscan.utils;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.modules.BetterAutoLog;
import com.highwayscan.modules.NetherHighways;
import com.highwayscan.modules.RemoteFoundation;
import com.highwayscan.modules.TrailFollower;
import meteordevelopment.meteorclient.systems.modules.Module;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.sound.SoundEvents;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * What the alert modules -- portal-skip-detector, indicators, trail-finder and stash-alert -- share
 * about answering a reading: the chime, the logoff, whether anybody is at the keyboard, and whether
 * the account is on a highway.
 */
public final class Reactions {
    private Reactions() {
    }

    /** What an indicator of indicators, trail-finder or stash-alert does when it fires. */
    public enum Alert {
        LogOff,
        Ping,
        Ignore
    }

    /** Help text for the {@link Alert} reactions, after an indicator's own description. */
    public static final String ALERT_HELP = " LogOff logs the account off, Ping chimes and says it in chat, Ignore does nothing at all.";

    //how far from a highway's centre line still counts as on it
    private static final double ON_HIGHWAY_WITHIN = 10;

    /** Within ten blocks of any highway NetherHighways knows, the rings included. */
    public static boolean onHighway() {
        if (mc.player == null) return false;
        NetherHighways.Nearest road = NetherHighways.nearest(mc.player.getX(), mc.player.getZ());
        return road != null && road.distance < ON_HIGHWAY_WITHIN;
    }

    /**
     * Whether somebody is at the keyboard: real keyboard or mouse input in the last minute, by
     * better-auto-log's own watch. Input the addon simulates is not seen by it, so an account
     * running by itself reads as nobody there.
     */
    public static boolean somebodyWatching() {
        BetterAutoLog autoLog = BetterAutoLog.get();
        return autoLog != null && !autoLog.isAfk();
    }

    public static void chime() {
        mc.getSoundManager().play(PositionedSoundInstance.master(SoundEvents.BLOCK_NOTE_BLOCK_CHIME.value(), 1.2f, 1));
    }

    /**
     * Logs the account off through the remote foundation, which records "[who] why" for the website
     * and keeps AutoReconnect from bringing it straight back. The trail follower goes off with it
     * unless it is set to stay on, and so does the module that asked.
     */
    public static void logOff(Module module, String who, String why) {
        if (mc.player == null) return;

        HighwayScanAddon.LOG.info("{}: logging off -- {}", who, why);

        TrailFollower follower = TrailFollower.get();
        if (follower != null && follower.isActive() && !follower.stayOnWhenDisconnected.get()) follower.toggle();

        if (module != null && module.isActive()) module.toggle();

        RemoteFoundation.get().logOff(who, why);
    }
}
