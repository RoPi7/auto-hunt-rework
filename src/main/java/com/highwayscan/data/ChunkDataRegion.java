package com.highwayscan.data;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import meteordevelopment.meteorclient.utils.world.Dimension;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The chunk data of one 32x32 chunk region, as it is kept in memory and written to disk.
 *
 * The file format: {@code regX}, {@code regZ}, {@code dimension} and a {@code maps} object with one
 * object per populated map, keyed {@code "x,z"}; maps under other names are skipped on reading.
 * Every map holds integers.
 *
 * What the highway scan and the trail follower read: terrainAge is 0 (ancient: no marker block from
 * 1.12 or later), 1 (a 1.12-era marker block) or 2 (a 1.19+ marker block). oldChunks is 1 for a
 * chunk that had already been generated when it arrived and 0 for one generated for the account.
 * The goal maps hold a positive number for a goal still to be flown to; goalsPhase also 0, for ground
 * the account has been over, which no phase goal comes back on.
 *
 * The rest is the deeper analysis behind portal-skip-detector, area-analysis and trail-finder: the
 * portals seen, the chunks lava was still flowing in, the phase trail chunks, and the area scans'
 * findings and what they have looked at already. Booleans are kept as 1 and 0, decimals as
 * hundredths -- see ChunkDataManager, the only reader and writer.
 *
 * The file on disk holds every map. The upload to the web map only the ones it draws -- see
 * {@link #UPLOADED}.
 */
public class ChunkDataRegion {
    public RegionPos regionPos;
    public Dimension dimension;

    //--- trails and goals ---------------------------------------------------------------------------
    public ConcurrentHashMap<ChunkPosSerializable, Integer> terrainAge;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> oldChunks;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> goalsRecent;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> goals1d12;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> goalsAncient;

    //--- drawn on the web map as well ---------------------------------------------------------------
    //a nether portal block somewhere in the chunk
    public ConcurrentHashMap<ChunkPosSerializable, Integer> portals;
    //lava (or water) was still flowing in it: ground somebody has changed lately
    public ConcurrentHashMap<ChunkPosSerializable, Integer> unfinishedChunks;
    //the phase trails still to be flown along: where one was found and where one is predicted to run
    public ConcurrentHashMap<ChunkPosSerializable, Integer> goalsPhase;

    //--- the deeper analysis, on disk only ----------------------------------------------------------
    public ConcurrentHashMap<ChunkPosSerializable, Integer> leastSpawnlessStretch;
    //the chunks a phase trail was really found in -- an edge between it and a neighbour that does not
    //line up: 2 (a 1 is left from a counting scan the addon had for a day, and stands for nothing)
    public ConcurrentHashMap<ChunkPosSerializable, Integer> phaseFound;
    /** What phaseFound holds where the edge scan found a phase trail. */
    public static final int PHASE_FOUND = 2;
    //how many cave-air disturbances an old nether chunk has, where they mark it -- see CaveDisturbances
    public ConcurrentHashMap<ChunkPosSerializable, Integer> caveDisturbances;
    //the suspicious readings, one map each (they shared one, suspiciousDungeons, before) -- see
    //ChunkDataManager.Mark for what writes each
    public ConcurrentHashMap<ChunkPosSerializable, Integer> susAirLow;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> susAirHigh;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> mobClusters;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> highStriders;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> unusualEntities;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> rockets;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> shiftedMinecarts;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> stackedMinecarts;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> preExistingMobs;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> mobRadiusChunks;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> preExistingMobsCons;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> onLavaEntities;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> floorItems;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> trailCenters;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> hasScannedTrailCenters;
    //the trails too narrow for trailCenters: see ThinTrail. Named after the radius they were scanned
    //with, so what another radius marked is left behind in the file and the ground is scanned again
    public ConcurrentHashMap<ChunkPosSerializable, Integer> thinTrailCentersR2;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> hasScannedThinTrailCentersR2;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> trailCenters1d12;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> hasScanned1d12TrailCenters;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> packetSusAreaCenters;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> hasScannedPacketSusAreas;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> flowSusAreaCenters;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> hasScannedFlowSusAreas;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> d12SusAreaCenters;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> hasScannedD12Area;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> spawnlessArea;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> hasScannedSpawnArea;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> singularRecentChunks;
    //spots worth checking out for trail-follower's explore-areas: 1 still to see, -1 seen or ruled out
    public ConcurrentHashMap<ChunkPosSerializable, Integer> checkoutCandidates;
    //1 on the ground this account has been over itself -- see ChunkDataManager.recordOwnTrail
    public ConcurrentHashMap<ChunkPosSerializable, Integer> ownTrail;
    //nether only: 1 where a chunk of the ground this one stands for has been seen in the overworld --
    //see ChunkDataManager.markSeenInOverworld
    public ConcurrentHashMap<ChunkPosSerializable, Integer> seenInOverworld;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> susLvl;
    //1 on the nine chunks round one with a portal in it, which are no suspicious spots and no checkout
    //spots -- see ChunkDataManager.putPortal
    public ConcurrentHashMap<ChunkPosSerializable, Integer> portaled;
    public ConcurrentHashMap<ChunkPosSerializable, Integer> indicatorWeights;

    /**
     * The maps the upload to the web map carries: the ones it draws. Of goalsPhase only the trails
     * found and the ground flown over: a predicted phase goal -- a goal no phase trail was found in
     * here -- stays on this machine.
     */
    public static final Set<String> UPLOADED = Set.of(
        "terrainAge", "oldChunks", "goalsRecent", "goals1d12", "goalsAncient",
        "portals", "unfinishedChunks", "goalsPhase"
    );

    //every map field, looked up once
    private static final List<Field> MAP_FIELDS = new ArrayList<>();

    static {
        for (Field field : ChunkDataRegion.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            if (ConcurrentHashMap.class.equals(field.getType())) MAP_FIELDS.add(field);
        }
    }

    public ChunkDataRegion(RegionPos regionPos, Dimension dimension) {
        this.regionPos = regionPos;
        this.dimension = dimension;

        for (Field field : MAP_FIELDS) {
            try {
                field.set(this, new ConcurrentHashMap<ChunkPosSerializable, Integer>());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<ChunkPosSerializable, Integer> map(Field field) {
        try {
            return (ConcurrentHashMap<ChunkPosSerializable, Integer>) field.get(this);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    /** Writes this region as JSON with every map: the file on disk. */
    public void writeJson(JsonWriter writer) throws IOException {
        writeJson(writer, null, false);
    }

    /**
     * The upload to the web map: the maps it draws ({@link #UPLOADED}) with a picture of the region
     * attached, one colour per chunk as the chunk radar draws it, under "render" as {format, width,
     * height, order, data}, data being 32x32 RRGGBBAA hex values in z*32+x order (00000000 where
     * nothing is drawn). A null or wrongly sized render writes none.
     *
     * @param render 32*32 ARGB ints indexed localZ*32 + localX
     */
    public void writeJson(JsonWriter writer, int[] render) throws IOException {
        writeJson(writer, render, true);
    }

    private void writeJson(JsonWriter writer, int[] render, boolean uploadOnly) throws IOException {
        writer.beginObject();

        writer.name("regX").value(regionPos.regX);
        writer.name("regZ").value(regionPos.regZ);
        writer.name("dimension").value(dimension.name());

        if (render != null && render.length == RegionPos.REGION_SIZE * RegionPos.REGION_SIZE) {
            StringBuilder hex = new StringBuilder(render.length * 8);
            for (int argb : render) {
                int a = (argb >>> 24) & 0xFF;
                //RRGGBBAA, the order the server's image library wants
                hex.append(String.format("%08x", a == 0 ? 0 : ((argb << 8) | a)));
            }

            writer.name("render").beginObject();
            writer.name("format").value("rgba8-hex");
            writer.name("width").value(RegionPos.REGION_SIZE);
            writer.name("height").value(RegionPos.REGION_SIZE);
            writer.name("order").value("z*32+x");
            writer.name("data").value(hex.toString());
            writer.endObject();
        }

        writer.name("maps").beginObject();

        for (Field field : MAP_FIELDS) {
            if (uploadOnly && !UPLOADED.contains(field.getName())) continue;

            ConcurrentHashMap<ChunkPosSerializable, Integer> map = map(field);
            if (map == null || map.isEmpty()) continue;

            writer.name(field.getName());
            writer.beginObject();

            boolean phaseGoals = uploadOnly && field.getName().equals("goalsPhase");

            for (Map.Entry<ChunkPosSerializable, Integer> entry : map.entrySet()) {
                ChunkPosSerializable key = entry.getKey();
                if (phaseGoals && entry.getValue() > 0 && phaseFound.getOrDefault(key, 0) != PHASE_FOUND) continue;
                writer.name(key.x + "," + key.z);
                writer.value(entry.getValue());
            }

            writer.endObject();
        }

        writer.endObject();
        writer.endObject();
    }

    public static ChunkDataRegion fromJson(JsonReader reader, RegionPos regionPos, Dimension dimension) throws IOException {
        ChunkDataRegion region = new ChunkDataRegion(regionPos, dimension);

        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if (name.equals("maps")) {
                readMaps(reader, region);
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();

        return region;
    }

    private static void readMaps(JsonReader reader, ChunkDataRegion region) throws IOException {
        reader.beginObject();
        while (reader.hasNext()) {
            String fieldName = reader.nextName();

            Field field = null;
            for (Field f : MAP_FIELDS) {
                if (f.getName().equals(fieldName)) {
                    field = f;
                    break;
                }
            }

            if (field == null) {
                //a map this class has no field for
                reader.skipValue();
                continue;
            }

            ConcurrentHashMap<ChunkPosSerializable, Integer> map = new ConcurrentHashMap<>();

            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                int comma = key.indexOf(',');
                int x = Integer.parseInt(key.substring(0, comma));
                int z = Integer.parseInt(key.substring(comma + 1));

                //every kept map holds integers; a boolean or a decimal from another map's
                //namesake is read as 1/0 or truncated rather than refused
                Integer value;
                switch (reader.peek()) {
                    case BOOLEAN -> value = reader.nextBoolean() ? 1 : 0;
                    case NUMBER -> value = (int) reader.nextDouble();
                    default -> {
                        reader.skipValue();
                        continue;
                    }
                }

                map.put(new ChunkPosSerializable(x, z), value);
            }
            reader.endObject();

            try {
                field.set(region, map);
            } catch (IllegalAccessException e) {
                //keep the default empty map from the constructor
            }
        }
        reader.endObject();
    }

    /** Marks a chunk of this region as portaled, its suspicion level and checkout spot gone; true where it was not yet. */
    public boolean markPortaled(ChunkPosSerializable chunk) {
        boolean fresh = portaled.putIfAbsent(chunk, 1) == null;
        susLvl.remove(chunk);
        checkoutCandidates.replace(chunk, 1, -1);
        return fresh;
    }

    /** Whether nothing has been recorded in this region at all; what a portal next door marks in it is no record of its own. */
    public boolean isEmpty() {
        for (Field field : MAP_FIELDS) {
            if (field.getName().equals("portaled")) continue;
            ConcurrentHashMap<ChunkPosSerializable, Integer> map = map(field);
            if (map != null && !map.isEmpty()) return false;
        }
        return true;
    }

    /**
     * Overlays data loaded from disk onto this (already resident, possibly freshly started) region.
     * Entries written in memory while the load was in flight are kept; whatever the disk also holds
     * is taken from the disk.
     */
    public void mergeFrom(ChunkDataRegion diskRegion) {
        for (Field field : MAP_FIELDS) {
            ConcurrentHashMap<ChunkPosSerializable, Integer> mine = map(field);
            ConcurrentHashMap<ChunkPosSerializable, Integer> theirs = diskRegion.map(field);
            if (mine != null && theirs != null) mine.putAll(theirs);
        }
    }
}
