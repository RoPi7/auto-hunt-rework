package com.highwayscan.pathing;

import com.highwayscan.HighwayScanAddon;
import meteordevelopment.meteorclient.systems.modules.Module;
import com.highwayscan.utils.ChatLog;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.util.math.BlockPos;

import java.util.Optional;

/**
 * The addon's one door to Baritone. No module names a Baritone class: every walk is asked for here,
 * and the code that talks to Baritone sits in {@link BaritoneBridge}, a class the game never loads
 * unless Baritone is there. Any Baritone build that ships the {@code baritone.api} package will do:
 * the official jar (mod id "baritone"), Meteor's own build ("baritone-meteor") or a fork.
 */
public final class Pathing {
    private Pathing() {
    }

    /** Where to walk, said without Baritone's goal classes. */
    public sealed interface Target permits XZ, Near, Block, WithinReach {
    }

    /** Any height at these x and z. */
    public record XZ(int x, int z) implements Target {
    }

    /** Within range blocks of a position. */
    public record Near(BlockPos pos, int range) implements Target {
    }

    /** Standing on this position. */
    public record Block(BlockPos pos) implements Target {
    }

    /** Anywhere a block can be used from: its box within reach of where the eyes would be. */
    public record WithinReach(BlockPos of, double reach) implements Target {
    }

    private static Boolean present;

    /** Whether a Baritone with the API package is loaded. Looked up once: mods do not come and go. */
    public static boolean available() {
        if (present == null) {
            try {
                Class.forName("baritone.api.BaritoneAPI", false, Pathing.class.getClassLoader());
                present = true;
            } catch (ClassNotFoundException | LinkageError e) {
                present = false;
            }
        }

        return present;
    }

    /** The loaded Baritone's mod id and version for the log, or "none". */
    public static String describe() {
        for (String id : new String[]{"baritone", "baritone-meteor"}) {
            Optional<ModContainer> mod = FabricLoader.getInstance().getModContainer(id);
            if (mod.isPresent()) return id + " " + mod.get().getMetadata().getVersion().getFriendlyString();
        }

        return available() ? "a Baritone build under another mod id" : "none";
    }

    /**
     * True when Baritone is there. Otherwise the module says in chat what is missing, switches
     * itself off again and gets false back -- the first line of every Baritone-using module's
     * onActivate.
     */
    public static boolean require(Module module, ChatLog chat) {
        if (available()) return true;

        chat.importantError(module.title,"needs Baritone: no Baritone jar for Minecraft 1.21.11 is loaded. Turning off again.");
        HighwayScanAddon.LOG.warn("{} switched off: Baritone is not loaded", module.name);
        if (module.isActive()) module.toggle();
        return false;
    }

    /** Drops whatever Baritone was doing and sends it towards the target. */
    public static void pathTo(Target target) {
        if (available()) BaritoneBridge.pathTo(target);
    }

    /**
     * Drops whatever Baritone was doing and has its elytra process fly to these x and z: the nether's
     * flight, which plans a way through the terrain. It flies once the account glides; getting it
     * into the air is the caller's.
     */
    public static void elytraTo(int x, int z) {
        if (available()) BaritoneBridge.elytraTo(x, z);
    }

    /** Whether Baritone's elytra process is flying, or still means to. */
    public static boolean elytraActive() {
        return available() && BaritoneBridge.elytraActive();
    }

    /** Stops Baritone, goal and path. */
    public static void cancel() {
        if (available()) BaritoneBridge.cancel();
    }

    /** Whether Baritone is walking a path or still holds a goal it works towards. */
    public static boolean busy() {
        return available() && BaritoneBridge.busy();
    }

    /** Whether Baritone is walking a path this moment: a goal it holds without a path counts only for {@link #busy()}. */
    public static boolean isPathing() {
        return available() && BaritoneBridge.isPathing();
    }

    /**
     * Drops whatever Baritone was doing and has it go to the nearest block of this kind it knows
     * of, into it where it can be walked into: Baritone's own "goto nether_portal".
     */
    public static void getToBlock(net.minecraft.block.Block block) {
        if (available()) BaritoneBridge.getToBlock(block);
    }

    /** Whether Baritone's get-to-block process is still at it. */
    public static boolean getToBlockActive() {
        return available() && BaritoneBridge.getToBlockActive();
    }

    //--- stuck handling ---

    /**
     * The path Baritone is walking -- the red line it draws -- from the node it has got to onwards,
     * at most maxNodes of them. Null when it is walking nowhere, or the path could not be read.
     */
    public static java.util.List<BlockPos> walkingPath(int maxNodes) {
        return available() ? BaritoneBridge.walkingPath(maxNodes) : null;
    }

    /**
     * The stretch of the elytra process's planned flight around the account, as Baritone draws it,
     * at most maxNodes of them -- there from the moment a flight is computed, long before the account
     * leaves the ground. Null when there is none, or it cannot be read (see {@link #flightPathReadable()}).
     */
    public static java.util.List<BlockPos> flightPath(int maxNodes) {
        return available() ? BaritoneBridge.flightPath(maxNodes) : null;
    }

    /**
     * Whether the elytra process's flight line can be read at all, which is not the same as there
     * being one: the API has no way to it, so it is found by reflection, and it can only be found
     * while Baritone has a line to find it by.
     */
    public static boolean flightPathReadable() {
        return available() && BaritoneBridge.flightPathReadable();
    }

    /** Whether Baritone's elytra process has somewhere it is flying to. */
    public static boolean elytraHasDestination() {
        return available() && BaritoneBridge.elytraHasDestination();
    }

    //--- lava escape ---

    /**
     * Whether Baritone's custom goal process still holds a goal it works towards, path or no path:
     * the one set by {@link #pathTo}. It stops both on arriving and on finding no way.
     */
    public static boolean goalActive() {
        return available() && BaritoneBridge.goalActive();
    }

    /**
     * The positions of the path Baritone is walking, from the node it is on, at most max of them;
     * empty when it walks none.
     */
    public static java.util.List<BlockPos> pathAhead(int max) {
        return available() ? BaritoneBridge.pathAhead(max) : java.util.List.of();
    }

    //--- the black box ---

    /** The name of the Baritone process in control, "-" with none or without Baritone. */
    public static String inControl() {
        return available() ? BaritoneBridge.inControl() : "-";
    }

    /** Baritone's goal as text, "" with none or without Baritone. */
    public static String goalText() {
        return available() ? BaritoneBridge.goalText() : "";
    }

    /** Baritone's state for a black-box dump: processes, goal, path. */
    public static com.google.gson.JsonObject state() {
        if (available()) return BaritoneBridge.state();
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("loaded", false);
        return o;
    }
}
