package com.highwayscan.data;

import com.highwayscan.modules.ChunkDataManager;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.concurrent.ConcurrentHashMap;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Reads the trail goals out of the chunk data and picks the one to fly at.
 *
 * Five sources, each a map in the regions (or part of one): the recent trail (chunks that had already been loaded
 * when they arrived, written by ChunkAnalysis as it tells old chunks from new ones), the 1.12 trail
 * (chunks whose terrain carries a 1.12-era marker block), the unfollowed 1.12 trail (those of the 1.12
 * goals whose chunk nobody had loaded since 1.19 when it arrived: a 1.12 trail nobody has followed) and the ancient trail (chunks with no
 * marker block from 1.12 or later), and the phase trail (chunks whose edges do not line up with the
 * next one's, and the ones such a trail is predicted to run through). Each is accumulated over every resident region of the account's
 * dimension into one map, and that map is kept until the chunk data changes.
 *
 * Two picks: the investigation goal -- a goal behind the account, off to the side of the highway,
 * which is what a trail crossing the road looks like from the road -- and the close goal, the one
 * best in line with a heading within follow range, which is how a trail is followed goal by goal.
 */
public final class TrailGoals {
    public enum Source { Recent, Old, OldUnfollowed, Ancient, Phase }

    private final ChunkDataManager chunkData;

    public TrailGoals(ChunkDataManager chunkData) {
        this.chunkData = chunkData;
    }

    //--- the accumulated maps --------------------------------------------------------------------------

    private record Cached(long version, Dimension dimension, Map<ChunkPos, Integer> map) {}

    private final ConcurrentHashMap<Source, Cached> caches = new ConcurrentHashMap<>();

    /** The goals of one source in the account's dimension, shared and read-only: only the analysis adds or removes goals. */
    public Map<ChunkPos, Integer> goals(Source source) {
        long version = chunkData.goalDataVersion();
        Dimension dimension = PlayerUtils.getDimension();

        Cached cached = caches.get(source);
        if (cached != null && cached.version() == version && cached.dimension() == dimension) return cached.map();

        Map<ChunkPos, Integer> map = new ConcurrentHashMap<>();

        for (ChunkDataRegion region : chunkData.getDimensionRegionList(dimension).values()) {
            Map<ChunkPosSerializable, Integer> stored = switch (source) {
                case Recent -> region.goalsRecent;
                case Old, OldUnfollowed -> region.goals1d12;
                case Ancient -> region.goalsAncient;
                case Phase -> region.goalsPhase;
            };

            for (Map.Entry<ChunkPosSerializable, Integer> entry : stored.entrySet()) {
                if (entry.getValue() == null || entry.getValue() <= 0) continue;
                if (source == Source.OldUnfollowed && region.oldChunks.getOrDefault(entry.getKey(), -1) == 1) continue;
                map.put(entry.getKey().toChunkPos(), entry.getValue());
            }
        }

        caches.put(source, new Cached(version, dimension, map));
        return map;
    }

    private record CachedSet(long version, Dimension dimension, Map<ChunkPos, Integer> map) {}

    private final ConcurrentHashMap<Set<Source>, CachedSet> setCaches = new ConcurrentHashMap<>();

    /** The goals of several sources together -- a priority level of trail-follower's -- shared and read-only like those of one. */
    public Map<ChunkPos, Integer> goals(Set<Source> sources) {
        if (sources.size() == 1) return goals(sources.iterator().next());

        long version = chunkData.goalDataVersion();
        Dimension dimension = PlayerUtils.getDimension();

        CachedSet cached = setCaches.get(sources);
        if (cached != null && cached.version() == version && cached.dimension() == dimension) return cached.map();

        Map<ChunkPos, Integer> map = new ConcurrentHashMap<>();
        for (Source source : sources) map.putAll(goals(source));

        setCaches.put(EnumSet.copyOf(sources), new CachedSet(version, dimension, map));
        return map;
    }

    /** How many goals the last close-goal search found within range, for whoever asks what is out there. */
    public int goalsInRange = 0;

    /** What the last investigation pick saw: goals between min and max range, and of those, goals far enough off the heading. */
    public int candidatesInRange = 0;
    public int candidatesBehind = 0;

    //--- the picks ---------------------------------------------------------------------------------------

    /**
     * Whether a goal lies on a side the account passes by: left or right of the heading (a yaw), as
     * seen from the position asked about. A goal dead ahead or dead behind is on neither side.
     */
    private static boolean onPassedSide(double goalX, double goalZ, double fromX, double fromZ, double yaw, boolean passLeft, boolean passRight) {
        if (!passLeft && !passRight) return false;

        //the heading's horizontal vector is (-sin(yaw), cos(yaw)); its left hand points along (dirZ, -dirX)
        double dirX = -Math.sin(Math.toRadians(yaw));
        double dirZ = Math.cos(Math.toRadians(yaw));
        double lateral = (goalX - fromX) * dirZ - (goalZ - fromZ) * dirX;

        if (lateral > 0) return passLeft;
        if (lateral < 0) return passRight;
        return false;
    }

    /** The signed difference between two yaws, in -180..180. */
    public static double angleDiff(double a1, double a2) {
        return MathHelper.wrapDegrees(a1 - a2);
    }

    /** Minecraft's yaw towards (dx, dz): the horizontal look vector of a yaw is (-sin(yaw), cos(yaw)). */
    public static double yawTowards(double dx, double dz) {
        return -Math.toDegrees(Math.atan2(dx, dz));
    }

    /**
     * The goal of a source that lies furthest behind the heading: more than minAngle off it, between
     * minRange and maxRange blocks from the position asked about, and not on a side that is passed.
     * Null when there is none.
     */
    public ChunkPos investigationGoal(ChunkPos from, double yaw, Source source, double minRange, double maxRange,
                                      double minAngle, boolean passLeft, boolean passRight, Predicate<ChunkPos> skip) {
        return investigationGoal(from, yaw, EnumSet.of(source), minRange, maxRange, minAngle, passLeft, passRight, skip);
    }

    public ChunkPos investigationGoal(ChunkPos from, double yaw, Set<Source> source, double minRange, double maxRange,
                                      double minAngle, boolean passLeft, boolean passRight, Predicate<ChunkPos> skip) {
        double fromX = from.getCenterX();
        double fromZ = from.getCenterZ();

        ChunkPos best = null;
        double bestAngle = 0;

        candidatesInRange = 0;
        candidatesBehind = 0;

        for (Map.Entry<ChunkPos, Integer> entry : goals(source).entrySet()) {
            ChunkPos goal = entry.getKey();
            if (skip.test(goal)) continue;
            double goalX = goal.getCenterX();
            double goalZ = goal.getCenterZ();

            double dist = Math.hypot(goalX - fromX, goalZ - fromZ);
            if (dist <= minRange || dist >= maxRange) continue;
            candidatesInRange++;

            if (onPassedSide(goalX, goalZ, fromX, fromZ, yaw, passLeft, passRight)) continue;

            double off = Math.abs(angleDiff(yaw, yawTowards(goalX - fromX, goalZ - fromZ)));
            if (off <= minAngle) continue;
            candidatesBehind++;

            if (off > bestAngle) {
                bestAngle = off;
                best = goal;
            }
        }

        return best;
    }

    /**
     * The goal of a source best in line with a heading, between minRange and maxRange blocks of the
     * account and not skipped. Null when there is none.
     */
    public ChunkPos closeGoal(double yaw, Source source, double minRange, double maxRange, Predicate<ChunkPos> skip) {
        return closeGoal(yaw, EnumSet.of(source), minRange, maxRange, skip);
    }

    public ChunkPos closeGoal(double yaw, Set<Source> source, double minRange, double maxRange, Predicate<ChunkPos> skip) {
        if (mc.player == null) return null;

        double playerX = mc.player.getX();
        double playerZ = mc.player.getZ();

        ChunkPos best = null;
        double bestAngle = Double.MAX_VALUE;

        goalsInRange = 0;

        for (Map.Entry<ChunkPos, Integer> entry : goals(source).entrySet()) {
            ChunkPos goal = entry.getKey();
            if (skip.test(goal)) continue;

            double dx = goal.getCenterX() - playerX;
            double dz = goal.getCenterZ() - playerZ;
            double dist = Math.hypot(dx, dz);
            if (dist <= minRange || dist >= maxRange) continue;

            goalsInRange++;

            double off = Math.abs(angleDiff(yaw, yawTowards(dx, dz)));
            if (off < bestAngle) {
                bestAngle = off;
                best = goal;
            }
        }

        return best;
    }

    /**
     * The close goal with averaging: of the goals within averageRadius blocks of the one best in
     * line with the heading -- all of them between minRange and maxRange and not skipped -- the one
     * nearest their average position, so a single stray goal off to the side does not swing the
     * account round. averageRadius 0 is the plain close goal. Counts goalsInRange like closeGoal.
     */
    public ChunkPos closeGoal(double yaw, Set<Source> source, double minRange, double maxRange, Predicate<ChunkPos> skip, double averageRadius) {
        ChunkPos best = closeGoal(yaw, source, minRange, maxRange, skip);
        if (best == null || averageRadius <= 0 || mc.player == null) return best;

        double playerX = mc.player.getX();
        double playerZ = mc.player.getZ();

        java.util.List<ChunkPos> nearby = new java.util.ArrayList<>();
        double sumX = 0;
        double sumZ = 0;

        for (ChunkPos goal : goals(source).keySet()) {
            if (skip.test(goal)) continue;
            double dist = Math.hypot(goal.getCenterX() - playerX, goal.getCenterZ() - playerZ);
            if (dist <= minRange || dist >= maxRange) continue;
            if (Math.hypot(goal.getCenterX() - best.getCenterX(), goal.getCenterZ() - best.getCenterZ()) >= averageRadius) continue;

            nearby.add(goal);
            sumX += goal.getCenterX();
            sumZ += goal.getCenterZ();
        }

        if (nearby.isEmpty()) return best;

        double avgX = sumX / nearby.size();
        double avgZ = sumZ / nearby.size();

        ChunkPos chosen = best;
        double bestDist = Double.MAX_VALUE;
        for (ChunkPos goal : nearby) {
            double dist = Math.hypot(goal.getCenterX() - avgX, goal.getCenterZ() - avgZ);
            if (dist < bestDist) {
                bestDist = dist;
                chosen = goal;
            }
        }

        return chosen;
    }

    /** The goal of a source nearest the account within maxRange blocks, not skipped; null when there is none. */
    public ChunkPos nearestGoal(Set<Source> source, double maxRange, Predicate<ChunkPos> skip) {
        if (mc.player == null) return null;
        return nearestTo(source, mc.player.getX(), mc.player.getZ(), maxRange, skip);
    }

    /**
     * The goal of a source nearest a point, of those within maxRange blocks of the account and not
     * skipped; null when there is none.
     */
    public ChunkPos nearestTo(Source source, double x, double z, double maxRange, Predicate<ChunkPos> skip) {
        return nearestTo(EnumSet.of(source), x, z, maxRange, skip);
    }

    public ChunkPos nearestTo(Set<Source> source, double x, double z, double maxRange, Predicate<ChunkPos> skip) {
        if (mc.player == null) return null;

        double playerX = mc.player.getX();
        double playerZ = mc.player.getZ();

        ChunkPos best = null;
        double bestDist = Double.MAX_VALUE;

        for (ChunkPos goal : goals(source).keySet()) {
            if (skip.test(goal)) continue;
            if (Math.hypot(goal.getCenterX() - playerX, goal.getCenterZ() - playerZ) >= maxRange) continue;

            double dist = Math.hypot(goal.getCenterX() - x, goal.getCenterZ() - z);
            if (dist < bestDist) {
                bestDist = dist;
                best = goal;
            }
        }

        return best;
    }

    /** The source a goal in hand came from, by which stored map still holds it; null when none does. Not asked of the phase trail, nor of the unfollowed 1.12 trail, which is part of the 1.12 one. */
    public Source sourceOf(ChunkPos goal) {
        if (goal == null) return null;
        for (Source source : Source.values()) {
            if (source != Source.Phase && source != Source.OldUnfollowed && goals(source).containsKey(goal)) return source;
        }
        return null;
    }
}
