package com.highwayscan.data;

import java.util.Map;

/**
 * The portaled chunks: the nine round each chunk with a portal in it. ChunkDataManager.putPortal marks
 * them as a portal is found; this marks them for the portals that come with a region read in.
 */
public final class Portaled {
    /** How far round a portal's chunk: the nine chunks. */
    public static final int RADIUS = 1;

    private Portaled() {
    }

    /**
     * A region has come into memory: what its portals mark, in it and in the regions round it, and
     * what theirs mark in it. Files from before there was the mark, and portals the server's copy
     * brought, have none yet; and a level or a spot read in late goes again.
     */
    public static void complete(ChunkDataRegion region, Map<RegionPos, ChunkDataRegion> inMemory) {
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                ChunkDataRegion from = inMemory.get(new RegionPos(region.regionPos.regX + x, region.regionPos.regZ + z));
                if (from != null) spread(from, from == region ? null : region, inMemory);
            }
        }

        for (ChunkPosSerializable chunk : region.portaled.keySet()) region.markPortaled(chunk);
    }

    //the portals of one region marked round them: in every region in memory, or in one only
    private static void spread(ChunkDataRegion from, ChunkDataRegion only, Map<RegionPos, ChunkDataRegion> inMemory) {
        from.portals.forEach((portal, value) -> {
            if (value <= 0) return;

            for (int x = -RADIUS; x <= RADIUS; x++) {
                for (int z = -RADIUS; z <= RADIUS; z++) {
                    ChunkPosSerializable around = new ChunkPosSerializable(portal.x + x, portal.z + z);
                    ChunkDataRegion in = inMemory.get(new RegionPos(RegionPos.toRegionCoord(around.x), RegionPos.toRegionCoord(around.z)));
                    if (in != null && (only == null || in == only)) in.markPortaled(around);
                }
            }
        });
    }
}
