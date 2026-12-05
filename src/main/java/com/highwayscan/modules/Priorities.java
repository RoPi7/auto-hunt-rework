package com.highwayscan.modules;

import com.highwayscan.data.TrailGoals.Source;
import com.highwayscan.modules.TrailFollower.FollowMode;
import com.highwayscan.utils.ChatLog;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import net.minecraft.util.math.ChunkPos;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Trail-follower's increase-priority: every follow mode it can follow by itself gets a number per
 * dimension, and the highest level -- all the modes sharing a number -- with something to follow is
 * followed. The old hunt's priority system.
 *
 * Asked with every decision:
 *  1. a higher level than the one being followed takes over once something of it is within
 *     priority-promote-range, whichever way it lies;
 *  2. otherwise the level being followed keeps its turn while it has anything left;
 *  3. and only then are the levels asked again from the top.
 * With nothing at any level the dimension's own follow mode is followed.
 *
 * Within a level the trails go first, merged into one goal pool, then the skip route over whatever
 * the level's skip modes fly to, then the line, which always has something ahead.
 */
final class Priorities {
    /** One level: the trails merged in it, the skip modes flown together, and whether the line is in it. */
    record Level(int number, EnumSet<Source> trails, boolean skip1d12, boolean skipNew, boolean line) {
        boolean skips() {
            return skip1d12 || skipNew;
        }

        String name() {
            List<String> names = new ArrayList<>();
            for (Source source : trails) names.add(source == Source.Old ? "Old" : source.name());
            if (skip1d12) names.add("Skip");
            if (skipNew) names.add("SkipNew");
            if (line) names.add("Line");
            return String.join("+", names);
        }
    }

    private final TrailFollower f;
    private final ChatLog chat;

    //the level being followed, the mode it comes to now, and the dimension it was picked in
    private Level active = null;
    private FollowMode mode = null;
    private Dimension dimension = null;

    //the levels said in chat to have something near, until it is well off again
    private final Map<Integer, Boolean> nearbySaid = new HashMap<>();

    Priorities(TrailFollower follower, ChatLog chat) {
        this.f = follower;
        this.chat = chat;
    }

    void reset() {
        active = null;
        mode = null;
        dimension = null;
        nearbySaid.clear();
    }

    /** The level being followed here, or null. */
    Level active() {
        return active != null && dimension == PlayerUtils.getDimension() ? active : null;
    }

    /** What the level being followed comes to: one of its trails standing for all of them, Skip/SkipNew, or Line; null without one. */
    FollowMode mode() {
        return active() != null ? mode : null;
    }

    //--- the levels --------------------------------------------------------------------------------------------

    private boolean overworldNumbers() {
        return PlayerUtils.getDimension() != Dimension.Nether;
    }

    private int number(Setting<Integer> nether, Setting<Integer> overworld) {
        return (overworldNumbers() ? overworld : nether).get();
    }

    /** The levels of the dimension the account is in, the highest first; the skip modes only in the overworld. */
    List<Level> levels() {
        TreeMap<Integer, Level> levels = new TreeMap<>((a, b) -> b - a);

        addTrail(levels, number(f.priorityRecentNether, f.priorityRecentOw), Source.Recent);
        addTrail(levels, number(f.priority1d12Nether, f.priority1d12Ow), Source.Old);
        addTrail(levels, number(f.priorityUnfollowed1d12Nether, f.priorityUnfollowed1d12Ow), Source.OldUnfollowed);
        addTrail(levels, number(f.priorityAncientNether, f.priorityAncientOw), Source.Ancient);
        addTrail(levels, number(f.priorityPhaseNether, f.priorityPhaseOw), Source.Phase);

        int line = number(f.priorityLineNether, f.priorityLineOw);
        if (line > 0) levels.compute(line, (n, l) -> l == null ? new Level(n, EnumSet.noneOf(Source.class), false, false, true)
            : new Level(n, l.trails(), l.skip1d12(), l.skipNew(), true));

        if (PlayerUtils.getDimension() == Dimension.Overworld) {
            int skip = f.prioritySkipOw.get();
            if (skip > 0) levels.compute(skip, (n, l) -> l == null ? new Level(n, EnumSet.noneOf(Source.class), true, false, false)
                : new Level(n, l.trails(), true, l.skipNew(), l.line()));
            int skipNew = f.prioritySkipNewOw.get();
            if (skipNew > 0) levels.compute(skipNew, (n, l) -> l == null ? new Level(n, EnumSet.noneOf(Source.class), false, true, false)
                : new Level(n, l.trails(), l.skip1d12(), true, l.line()));
        }

        return new ArrayList<>(levels.values());
    }

    private static void addTrail(TreeMap<Integer, Level> levels, int number, Source source) {
        if (number <= 0) return;
        Level level = levels.get(number);
        EnumSet<Source> trails = level == null ? EnumSet.noneOf(Source.class) : EnumSet.copyOf(level.trails());
        trails.add(source);
        levels.put(number, level == null ? new Level(number, trails, false, false, false)
            : new Level(number, trails, level.skip1d12(), level.skipNew(), level.line()));
    }

    /** How near something of a higher level has to come to take over: priority-promote-range, or max-follow-range at 0; never past max-backtrack-range. */
    double promoteRange() {
        int range = number(f.priorityPromoteRangeNether, f.priorityPromoteRangeOw);
        return Math.min(range > 0 ? range : f.followRange(), f.maxBacktrackRange.get());
    }

    //--- what a level has ---------------------------------------------------------------------------------------

    private ChunkPos nearestTrailGoal(Level level, double range) {
        return level.trails().isEmpty() ? null : f.trails().nearestGoal(level.trails(), range, f::skipped);
    }

    private double skipDistance(Level level) {
        return level.skips() ? f.skip.nearestTarget(level.skip1d12(), level.skipNew()) : Double.MAX_VALUE;
    }

    /** How far off the nearest thing of a level lies, in blocks; MAX_VALUE for nothing (or a skip target not looked up yet). */
    private double nearest(Level level) {
        double nearest = Double.MAX_VALUE;

        ChunkPos goal = nearestTrailGoal(level, Double.MAX_VALUE);
        if (goal != null) nearest = Math.hypot(goal.getCenterX() - mc.player.getX(), goal.getCenterZ() - mc.player.getZ());

        double skip = skipDistance(level);
        if (!Double.isNaN(skip)) nearest = Math.min(nearest, skip);

        if (level.line()) nearest = Math.min(nearest, f.lineDistance());
        return nearest;
    }

    private boolean trailsLeft(Level level) {
        return nearestTrailGoal(level, f.maxBacktrackRange.get()) != null;
    }

    //a skip target not looked up yet counts: the planner answers for it, and a plan that finds nothing drops the level
    private boolean skipsLeft(Level level) {
        if (!level.skips()) return false;
        double skip = skipDistance(level);
        return Double.isNaN(skip) || skip < Double.MAX_VALUE;
    }

    private boolean hasSomething(Level level) {
        return level.line() || trailsLeft(level) || skipsLeft(level);
    }

    /** The mode a level comes to now: its trails while any are within max-backtrack-range, then its skip modes, then the line. */
    private static FollowMode trailMode(Level level) {
        if (level.trails().contains(Source.Recent)) return FollowMode.Recent;
        if (level.trails().contains(Source.Old)) return FollowMode.Old;
        if (level.trails().contains(Source.OldUnfollowed)) return FollowMode.OldUnfollowed;
        if (level.trails().contains(Source.Ancient)) return FollowMode.Ancient;
        return FollowMode.Phase;
    }

    private FollowMode modeOf(Level level) {
        if (trailsLeft(level)) return trailMode(level);
        if (skipsLeft(level)) return level.skipNew() ? FollowMode.SkipNew : FollowMode.Skip;
        if (level.line()) return FollowMode.Line;
        if (!level.trails().isEmpty()) return trailMode(level);
        return level.skipNew() ? FollowMode.SkipNew : FollowMode.Skip;
    }

    //--- the pick -----------------------------------------------------------------------------------------------

    /** Picks the level to follow, with every decision. True where what is followed changed. */
    boolean pick() {
        Dimension here = PlayerUtils.getDimension();
        List<Level> levels = levels();

        //a level whose modes have been changed since is no longer the one being followed
        Level current = active();
        if (current != null && !levels.contains(current)) current = null;

        Level chosen = null;
        String why = null;

        for (Level level : levels) {
            if (current != null && level.number() <= current.number()) break;
            double nearest = nearest(level);
            announceNearby(level, nearest);
            if (nearest <= promoteRange()) {
                chosen = level;
                why = "has something " + Math.round(nearest) + " blocks off";
                break;
            }
        }

        if (chosen == null && current != null && hasSomething(current)) chosen = current;

        if (chosen == null) {
            for (Level level : levels) {
                if (!hasSomething(level)) continue;
                chosen = level;
                why = current != null ? "level " + current.number() + " has nothing left" : "the highest level with something to follow";
                break;
            }
        }

        FollowMode before = mode();
        Level was = active();

        active = chosen;
        mode = chosen == null ? null : modeOf(chosen);
        dimension = here;

        if (chosen != null && !chosen.equals(was)) {
            chat.important("[TrailFollower] priority level " + chosen.number() + " (" + chosen.name() + ") " + why + " -- following it");
        } else if (chosen == null && was != null) {
            chat.important("[TrailFollower] no priority level has anything -- following " + f.dimensionMode());
        }

        return !java.util.Objects.equals(chosen, was) || before != mode;
    }

    private void announceNearby(Level level, double nearest) {
        double near = Math.max(promoteRange() * 2, f.followRange() * 4);
        boolean said = nearbySaid.getOrDefault(level.number(), false);
        if (nearest <= near && !said) {
            nearbySaid.put(level.number(), true);
            chat.important("[TrailFollower] priority level " + level.number() + " (" + level.name() + ") has something " + Math.round(nearest) + " blocks off");
        } else if (nearest > near * 1.5 && said) {
            nearbySaid.put(level.number(), false);
        }
    }

    /** Back from a disconnect: the level that was being followed, as long as it still is one. */
    void restore(int number, FollowMode savedMode) {
        for (Level level : levels()) {
            if (level.number() != number) continue;
            active = level;
            mode = savedMode;
            dimension = PlayerUtils.getDimension();
            return;
        }
    }

    /** The trails the level being followed merges, for the trail picks; null without a trail level. */
    EnumSet<Source> trails() {
        Level level = active();
        return level == null || level.trails().isEmpty() ? null : level.trails();
    }
}
