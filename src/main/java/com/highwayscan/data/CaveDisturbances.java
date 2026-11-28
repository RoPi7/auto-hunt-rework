package com.highwayscan.data;

import java.util.ArrayList;
import java.util.List;

/**
 * The old CaveDisturbanceDetector's test, without the game in it so it can be checked on its own.
 *
 * In 1.13+ nether ground the caves the carvers cut are cave air, and a block a player breaks becomes
 * plain air. So a single plain-air block lying against cave air, with no other plain air anywhere in
 * the 3x3x3 around it, is a block somebody mined (or placed and took away) inside a cave: a
 * disturbance. The open nether and the noise caves are plain air too, which is why one with any
 * other plain air beside it does not count.
 *
 * This is the old test exactly: it looked from each cave-air block at its six neighbours for plain
 * air with no plain air in the 26 blocks around it, and the extra conditions it asked first (the
 * block past it, the four beside it) all lie inside those 26.
 */
public final class CaveDisturbances {
    private CaveDisturbances() {
    }

    /** What a block is, for this test. */
    public enum Kind { AIR, CAVE_AIR, OTHER }

    @FunctionalInterface
    public interface Lookup {
        Kind at(int x, int y, int z);
    }

    public record Spot(int x, int y, int z) {
    }

    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    /**
     * The disturbances among the blocks of one chunk column from minY to maxY. The lookup is asked
     * one block beyond the column on every side, so the chunks around it have to be there.
     */
    public static List<Spot> find(int startX, int startZ, int minY, int maxY, Lookup lookup) {
        List<Spot> found = new ArrayList<>();

        for (int x = startX; x < startX + 16; x++) {
            for (int z = startZ; z < startZ + 16; z++) {
                for (int y = minY + 1; y < maxY; y++) {
                    if (lookup.at(x, y, z) != Kind.AIR) continue;
                    if (isDisturbance(x, y, z, lookup)) found.add(new Spot(x, y, z));
                }
            }
        }

        return found;
    }

    /** Plain air against cave air on a face, and no plain air in the 26 blocks around it. */
    public static boolean isDisturbance(int x, int y, int z, Lookup lookup) {
        //the other air first: open nether air has some right beside it, so most blocks end here
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    if (lookup.at(x + dx, y + dy, z + dz) == Kind.AIR) return false;
                }
            }
        }

        for (int[] f : FACES) {
            if (lookup.at(x + f[0], y + f[1], z + f[2]) == Kind.CAVE_AIR) return true;
        }
        return false;
    }

    /**
     * Whether a chunk's disturbances make it a cave disturbance: one is enough above minSusY, where
     * the old detector weighed every one a thousand times over; below it, two are needed, which is
     * the "multiple" the old detector asked for.
     */
    public static boolean marksChunk(List<Spot> spots, int minSusY) {
        if (spots.size() >= 2) return true;
        for (Spot s : spots) {
            if (s.y() > minSusY) return true;
        }
        return false;
    }
}
