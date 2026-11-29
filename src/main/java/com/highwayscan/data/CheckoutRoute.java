package com.highwayscan.data;

import net.minecraft.util.math.ChunkPos;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * The walk trail-follower's explore-areas plans over one area's spots worth checking out: every
 * spot reachable from the first in steps of the cluster gap, in the order to fly them. Made once
 * and flown to the end, so the hunt does not swing between two areas and check out neither.
 *
 * The order: the spots behind the account (against the way out) first, while it is beside them;
 * then nearest-first from step to step; out at the spot nearest the next cluster, or furthest along
 * the travel direction; and then the crossings taken out of the path. In memory only: a plan is
 * about where the account is now.
 *
 * Distances are Manhattan, in chunks, throughout, as the arrival is measured.
 */
public final class CheckoutRoute {
    //how many spots a cluster may hold, and how many steps the path through it may have
    private static final int MAX_CLUSTER_SPOTS = 2048;
    private static final int MAX_ROUTE_PLAN = 256;
    //how many passes of the crossing removal are worth making
    private static final int MAX_PLAN_PASSES = 4;

    /** The steps, in the order flown. */
    public final List<ChunkPos> plan = new CopyOnWriteArrayList<>();
    /** The same steps for the radar: the step number from one, negated once the step has been seen. */
    public final ConcurrentHashMap<ChunkPos, Integer> steps = new ConcurrentHashMap<>();

    public void clear() {
        plan.clear();
        steps.clear();
    }

    public boolean isEmpty() {
        return plan.isEmpty();
    }

    private static int distance(ChunkPos a, ChunkPos b) {
        return Math.abs(a.x - b.x) + Math.abs(a.z - b.z);
    }

    /**
     * The first step still to fly, marking off the seen ones as it reads: a step is seen once it is
     * no longer a candidate or the account is within reach of it. A next step out of follow range
     * means the account has left the area -- the plan is dropped and null comes back; the spots
     * stay candidates for a plan made again if it comes back. Null when nothing is left.
     */
    public ChunkPos pendingStep(Predicate<ChunkPos> isCandidate, Predicate<ChunkPos> reached, Predicate<ChunkPos> skip,
                                Predicate<ChunkPos> withinFollowRange) {
        ChunkPos next = null;

        for (ChunkPos step : plan) {
            if (isCandidate.test(step) && !reached.test(step)) {
                if (next == null && !skip.test(step)) next = step;
                continue;
            }

            Integer number = steps.get(step);
            if (number != null && number > 0) steps.put(step, -number);
        }

        if (next == null) return null;

        if (!withinFollowRange.test(next)) {
            clear();
            return null;
        }

        return next;
    }

    /**
     * Lays the plan over the cluster around seed. at is where the account stands; travelDirX/Z the
     * direction it travels in, for the way out when there is no next cluster in reach.
     */
    public void lay(ChunkPos seed, Predicate<ChunkPos> isCandidate, Predicate<ChunkPos> reached, int gap,
                    ChunkPos at, double travelDirX, double travelDirZ) {
        clear();

        List<ChunkPos> cluster = clusterAround(seed, isCandidate, reached, gap);

        ChunkPos entry = nearestTo(cluster, at);
        ChunkPos exit = planExit(cluster, entry, isCandidate, reached, gap, at, travelDirX, travelDirZ);

        List<ChunkPos> path = new ArrayList<>();

        //held back so the order cannot end anywhere else
        if (exit != null) cluster.remove(exit);

        //what the plan is about to turn its back on, first
        List<ChunkPos> behind = behind(cluster, exit, at);
        cluster.removeAll(behind);

        ChunkPos from = sweepThrough(path, behind, at);
        sweepThrough(path, cluster, from);

        if (exit != null) path.add(exit);

        shorten(path);

        for (ChunkPos step : path) {
            plan.add(step);
            steps.put(step, plan.size());
        }
    }

    //every spot reachable from the seed in steps of gap chunks (a square), the reached ones left out
    private static List<ChunkPos> clusterAround(ChunkPos seed, Predicate<ChunkPos> isCandidate, Predicate<ChunkPos> reached, int gap) {
        List<ChunkPos> cluster = new ArrayList<>();
        List<ChunkPos> frontier = new ArrayList<>();
        Set<ChunkPos> looked = new HashSet<>();

        cluster.add(seed);
        frontier.add(seed);
        looked.add(seed);

        while (!frontier.isEmpty() && cluster.size() < MAX_CLUSTER_SPOTS) {
            ChunkPos from = frontier.remove(frontier.size() - 1);

            for (int x = -gap; x <= gap && cluster.size() < MAX_CLUSTER_SPOTS; x++) {
                for (int z = -gap; z <= gap && cluster.size() < MAX_CLUSTER_SPOTS; z++) {
                    ChunkPos candidate = new ChunkPos(from.x + x, from.z + z);
                    if (!looked.add(candidate)) continue;
                    if (!isCandidate.test(candidate) || reached.test(candidate)) continue;

                    cluster.add(candidate);
                    frontier.add(candidate);
                }
            }
        }

        return cluster;
    }

    //the member nearest the next cluster there is to go to, or furthest along the travel direction
    private static ChunkPos planExit(List<ChunkPos> cluster, ChunkPos entry, Predicate<ChunkPos> isCandidate, Predicate<ChunkPos> reached,
                                     int gap, ChunkPos at, double travelDirX, double travelDirZ) {
        if (cluster.size() < 2) return null;

        //never the way in as well
        List<ChunkPos> others = new ArrayList<>(cluster);
        others.remove(entry);

        ChunkPos next = nearestOutside(cluster, isCandidate, reached, middleOf(cluster), 4 * gap + 8);
        if (next != null) return nearestTo(others, next);

        ChunkPos furthest = null;
        double best = -Double.MAX_VALUE;
        for (ChunkPos member : others) {
            double along = (member.x - at.x) * travelDirX + (member.z - at.z) * travelDirZ;
            if (along > best) {
                best = along;
                furthest = member;
            }
        }
        return furthest;
    }

    private static ChunkPos nearestOutside(List<ChunkPos> cluster, Predicate<ChunkPos> isCandidate, Predicate<ChunkPos> reached,
                                           ChunkPos middle, int reach) {
        Set<ChunkPos> inCluster = new HashSet<>(cluster);
        ChunkPos nearest = null;
        int bestDistance = Integer.MAX_VALUE;

        for (int x = -reach; x <= reach; x++) {
            for (int z = -reach; z <= reach; z++) {
                int d = Math.abs(x) + Math.abs(z);
                if (d >= bestDistance) continue;

                ChunkPos candidate = new ChunkPos(middle.x + x, middle.z + z);
                if (inCluster.contains(candidate) || !isCandidate.test(candidate) || reached.test(candidate)) continue;

                bestDistance = d;
                nearest = candidate;
            }
        }

        return nearest;
    }

    private static ChunkPos middleOf(List<ChunkPos> cluster) {
        long x = 0;
        long z = 0;
        for (ChunkPos member : cluster) {
            x += member.x;
            z += member.z;
        }
        return new ChunkPos((int) (x / cluster.size()), (int) (z / cluster.size()));
    }

    //the members on the far side of the account from the way out
    private static List<ChunkPos> behind(List<ChunkPos> cluster, ChunkPos exit, ChunkPos at) {
        List<ChunkPos> behind = new ArrayList<>();
        if (exit == null) return behind;

        double forwardX = exit.x - at.x;
        double forwardZ = exit.z - at.z;
        if (Math.hypot(forwardX, forwardZ) < 1) return behind;

        for (ChunkPos member : cluster) {
            if ((member.x - at.x) * forwardX + (member.z - at.z) * forwardZ < 0) behind.add(member);
        }
        return behind;
    }

    //nearest-first through the list, each step from the last; where it left the account
    private static ChunkPos sweepThrough(List<ChunkPos> path, List<ChunkPos> from, ChunkPos at) {
        List<ChunkPos> left = new ArrayList<>(from);
        while (!left.isEmpty() && path.size() < MAX_ROUTE_PLAN - 1) {
            ChunkPos next = nearestTo(left, at);
            path.add(next);
            left.remove(next);
            at = next;
        }
        return at;
    }

    private static ChunkPos nearestTo(List<ChunkPos> candidates, ChunkPos from) {
        ChunkPos nearest = null;
        int bestDistance = Integer.MAX_VALUE;
        for (ChunkPos candidate : candidates) {
            int d = distance(candidate, from);
            if (d < bestDistance) {
                bestDistance = d;
                nearest = candidate;
            }
        }
        return nearest;
    }

    //2-opt: a stretch of the path reversed wherever that makes it shorter; the two ends stay put
    private static void shorten(List<ChunkPos> path) {
        int size = path.size();
        if (size < 4) return;

        for (int pass = 0; pass < MAX_PLAN_PASSES; pass++) {
            boolean improved = false;

            for (int i = 1; i < size - 2; i++) {
                for (int j = i + 1; j < size - 1; j++) {
                    int asItIs = distance(path.get(i - 1), path.get(i)) + distance(path.get(j), path.get(j + 1));
                    int reversed = distance(path.get(i - 1), path.get(j)) + distance(path.get(i), path.get(j + 1));
                    if (reversed >= asItIs) continue;

                    Collections.reverse(path.subList(i, j + 1));
                    improved = true;
                }
            }

            if (!improved) return;
        }
    }
}
