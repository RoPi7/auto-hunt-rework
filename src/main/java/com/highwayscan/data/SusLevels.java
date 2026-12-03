package com.highwayscan.data;

/**
 * A nether chunk's suspicion level with the closed rings round it on top, read off its own region,
 * so nobody asking starts a region load. The chunk radar colours by it and the skip modes sort by it,
 * which is what makes the chunks they cluster the ones the radar shows in that colour.
 *
 * A chunk seen in the overworld has no level at all, whatever is stored for it.
 *
 * @param threshold what a chunk of a ring has to be over for the ring to count
 * @param radius    a ring's radius, 0 for no ring, diamond whether it is one or a square, weight what it adds
 */
public record SusLevels(double threshold, int radius, boolean diamond, int weight, int radius2, boolean diamond2, int weight2) {

    /** The chunk's own level, NaN where it has none. */
    public static double own(ChunkDataRegion region, ChunkPosSerializable chunk) {
        Integer stored = region.susLvl.get(chunk);
        return stored == null || region.seenInOverworld.containsKey(chunk) ? Double.NaN : stored / 100.0;
    }

    /**
     * What the suspicion around a chunk adds to its level: portal-skip-detector's two rings, each its
     * weight when every chunk of it is over the threshold (or is with its own rings' weight, one
     * deep), none where there is old ground in it. A ring reaching over the region's edge is not seen.
     */
    public double surroundingWeight(ChunkDataRegion region, ChunkPosSerializable chunk) {
        return surroundingWeight(region, chunk, true);
    }

    private double surroundingWeight(ChunkDataRegion region, ChunkPosSerializable chunk, boolean mayCountRings) {
        double sum = 0;
        if (surrounded(region, chunk, radius, diamond, mayCountRings)) sum += weight;
        if (surrounded(region, chunk, radius2, diamond2, mayCountRings)) sum += weight2;
        return sum;
    }

    private boolean surrounded(ChunkDataRegion region, ChunkPosSerializable chunk, int radius, boolean diamond, boolean mayCountRings) {
        if (radius <= 0) return false;

        boolean asked = false;
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (diamond && Math.abs(x) + Math.abs(z) > radius) continue;

                ChunkPosSerializable around = new ChunkPosSerializable(chunk.x + x, chunk.z + z);
                if (oldTerrain(region, around)) return false;
                if (x == 0 && z == 0) continue;
                if (!suspicious(region, around, mayCountRings)) return false;

                asked = true;
            }
        }
        return asked;
    }

    private boolean suspicious(ChunkDataRegion region, ChunkPosSerializable chunk, boolean mayCountRings) {
        double own = own(region, chunk);
        if (Double.isNaN(own)) own = 0;

        if (own > threshold) return true;
        return mayCountRings && own + surroundingWeight(region, chunk, false) > threshold;
    }

    /** 1.12-era ground, or older. */
    public static boolean oldTerrain(ChunkDataRegion region, ChunkPosSerializable chunk) {
        int age = region.terrainAge.getOrDefault(chunk, -1);
        return age == 0 || age == 1;
    }

    /** A portal within clearance chunks of this one, asked of the region's own map. */
    public static boolean nextToAPortal(ChunkDataRegion region, ChunkPosSerializable chunk, int clearance) {
        for (int x = -clearance; x <= clearance; x++) {
            for (int z = -clearance; z <= clearance; z++) {
                if (region.portals.getOrDefault(new ChunkPosSerializable(chunk.x + x, chunk.z + z), -1) > 0) return true;
            }
        }
        return false;
    }
}
