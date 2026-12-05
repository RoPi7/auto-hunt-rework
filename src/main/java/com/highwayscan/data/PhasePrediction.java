package com.highwayscan.data;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Carries a phase trail on past where it has been seen: which straight line through the chunk just
 * found the found chunks lie on, and the chunks that line runs through beyond them and between them.
 *
 * Distance from the line decides what belongs to the trail, not adjacency: a phase trail shows up
 * continuous, broken by gaps or as single dots some way apart, and a dot eight chunks from the next
 * is no neighbour of anything. A lone chunk or a clump makes no line and gets no prediction.
 *
 * A direction is only as good as the length it was measured over, so nothing is predicted further
 * than a share of how far the trail itself reaches. And only found chunks go in, never predicted
 * ones: predictions fitted through predictions drift.
 *
 * Nothing in here knows about minecraft or regions: the found chunks and what is known already are
 * handed in.
 */
public final class PhasePrediction {
    private PhasePrediction() {
    }

    /** How far a prediction goes: at most reach chunks and reachRatio of the trail's length past its ends, and across gaps of up to maxGapFill. */
    public record Limits(int reach, double reachRatio, int maxGapFill) {}

    //fewer chunks on a line than this, or a line shorter than this, say nothing about a direction
    private static final int MIN_TRAIL_CHUNKS = 4;
    private static final int MIN_TRAIL_EXTENT = 10;
    //how far off the line, in chunks, a chunk still belongs to the trail
    private static final double MAX_TRAIL_WIDTH = 2;
    //spread across the line by spread along it, past which it is a clump and no line
    private static final double MAX_SPREAD = 0.5;
    //found chunks just outside the trail, by the ones in it, past which it is a band cut out of a blob
    private static final double MAX_SHOULDER_RATIO = 0.5;
    //bearings the found chunks vote for, over the half circle: one and its opposite are the same line
    private static final int DIRECTION_BUCKETS = 48;

    //a unit vector, and the spread across it by the spread along it
    private record Line(double dx, double dz, double spread) {}

    /**
     * The chunks the trail through at is expected to run through, none of them known already.
     *
     * @param found the chunks a phase trail was found in round about, at among them
     * @param known whether a chunk is settled: found itself, predicted before, or flown over
     */
    public static Set<ChunkPosSerializable> predict(ChunkPosSerializable at, Collection<ChunkPosSerializable> found,
                                                    Limits limits, Predicate<ChunkPosSerializable> known) {
        Line line = vote(at, found);
        if (line == null) return Set.of();

        List<ChunkPosSerializable> trail = along(at, found, line);
        if (trail.size() < MIN_TRAIL_CHUNKS) return Set.of();

        line = fit(trail);
        if (line == null || line.spread() > MAX_SPREAD) return Set.of();
        if (shoulders(at, found, line) > trail.size() * MAX_SHOULDER_RATIO) return Set.of();

        //the vote is only as fine as its buckets: the fitted line takes in dots further off it missed
        List<ChunkPosSerializable> refined = along(at, found, line);
        if (refined.size() >= MIN_TRAIL_CHUNKS) {
            trail = refined;
            Line refitted = fit(trail);
            if (refitted != null && refitted.spread() <= MAX_SPREAD) line = refitted;
        }

        //where along the line each chunk lies, from the one just found
        double[] positions = new double[trail.size()];
        double lowest = 0;
        double highest = 0;
        for (int i = 0; i < positions.length; i++) {
            ChunkPosSerializable chunk = trail.get(i);
            positions[i] = (chunk.x - at.x) * line.dx() + (chunk.z - at.z) * line.dz();
            lowest = Math.min(lowest, positions[i]);
            highest = Math.max(highest, positions[i]);
        }

        double extent = highest - lowest;
        if (extent < MIN_TRAIL_EXTENT) return Set.of();

        Set<ChunkPosSerializable> predicted = new LinkedHashSet<>();

        int reach = (int) Math.min(limits.reach(), Math.round(extent * limits.reachRatio()));
        mark(predicted, known, at, line, lowest - reach, lowest);
        mark(predicted, known, at, line, highest, highest + reach);

        Arrays.sort(positions);
        for (int i = 1; i < positions.length; i++) {
            if (positions[i] - positions[i - 1] <= limits.maxGapFill()) mark(predicted, known, at, line, positions[i - 1], positions[i]);
        }

        return predicted;
    }

    /** The bearing through at that the most found chunks lie on; null where too few share one. */
    private static Line vote(ChunkPosSerializable at, Collection<ChunkPosSerializable> found) {
        int[] votes = new int[DIRECTION_BUCKETS];

        for (ChunkPosSerializable chunk : found) {
            if (chunk.equals(at)) continue;

            double angle = Math.atan2(chunk.z - at.z, chunk.x - at.x);
            if (angle < 0) angle += Math.PI;
            if (angle >= Math.PI) angle -= Math.PI;
            votes[Math.min(DIRECTION_BUCKETS - 1, (int) (angle / Math.PI * DIRECTION_BUCKETS))]++;
        }

        int best = -1;
        int bestScore = MIN_TRAIL_CHUNKS - 1;

        for (int i = 0; i < DIRECTION_BUCKETS; i++) {
            //with its neighbours, the last one being the first one's: a trail two chunks wide spreads
            //its votes over them close by
            int score = votes[i] + votes[(i + 1) % DIRECTION_BUCKETS] + votes[(i + DIRECTION_BUCKETS - 1) % DIRECTION_BUCKETS];
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }

        if (best < 0) return null;
        double angle = (best + 0.5) / DIRECTION_BUCKETS * Math.PI;
        return new Line(Math.cos(angle), Math.sin(angle), 0);
    }

    private static double distance(ChunkPosSerializable at, ChunkPosSerializable chunk, Line line) {
        return Math.abs((chunk.x - at.x) * line.dz() - (chunk.z - at.z) * line.dx());
    }

    private static List<ChunkPosSerializable> along(ChunkPosSerializable at, Collection<ChunkPosSerializable> found, Line line) {
        List<ChunkPosSerializable> trail = new ArrayList<>();
        for (ChunkPosSerializable chunk : found) {
            if (distance(at, chunk, line) <= MAX_TRAIL_WIDTH) trail.add(chunk);
        }
        return trail;
    }

    /** The found chunks beside the trail, no further off it than it is wide: a real one has next to none. */
    private static int shoulders(ChunkPosSerializable at, Collection<ChunkPosSerializable> found, Line line) {
        int count = 0;
        for (ChunkPosSerializable chunk : found) {
            double distance = distance(at, chunk, line);
            if (distance > MAX_TRAIL_WIDTH && distance <= MAX_TRAIL_WIDTH * 2) count++;
        }
        return count;
    }

    /** The direction the chunks are spread along: the longer axis of their covariance. Null where they have none. */
    private static Line fit(List<ChunkPosSerializable> chunks) {
        double meanX = 0;
        double meanZ = 0;
        for (ChunkPosSerializable chunk : chunks) {
            meanX += chunk.x;
            meanZ += chunk.z;
        }
        meanX /= chunks.size();
        meanZ /= chunks.size();

        double xx = 0;
        double zz = 0;
        double xz = 0;
        for (ChunkPosSerializable chunk : chunks) {
            double x = chunk.x - meanX;
            double z = chunk.z - meanZ;
            xx += x * x;
            zz += z * z;
            xz += x * z;
        }

        double half = (xx + zz) / 2;
        double root = Math.sqrt(Math.max(0, half * half - (xx * zz - xz * xz)));
        double along = half + root;
        double across = half - root;
        if (along <= 1e-9) return null;

        //along an axis the covariance is diagonal, and the wider one is the direction
        double dx = Math.abs(xz) > 1e-9 ? along - zz : xx >= zz ? 1 : 0;
        double dz = Math.abs(xz) > 1e-9 ? xz : xx >= zz ? 0 : 1;
        double length = Math.hypot(dx, dz);
        if (length < 1e-9) return null;

        return new Line(dx / length, dz / length, across / along);
    }

    /** The chunks the line runs through between two distances along it, the known ones left alone. */
    private static void mark(Set<ChunkPosSerializable> predicted, Predicate<ChunkPosSerializable> known,
                             ChunkPosSerializable at, Line line, double from, double to) {
        for (double along = from; along <= to; along++) {
            ChunkPosSerializable chunk = new ChunkPosSerializable(
                (int) Math.round(at.x + line.dx() * along),
                (int) Math.round(at.z + line.dz() * along));
            if (!known.test(chunk)) predicted.add(chunk);
        }
    }
}
