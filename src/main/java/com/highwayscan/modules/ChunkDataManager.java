package com.highwayscan.modules;

import com.highwayscan.utils.ChatLog;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ChunkDataRegion;
import com.highwayscan.data.ChunkPosSerializable;
import com.highwayscan.data.Portaled;
import com.highwayscan.data.RegionPos;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.network.MeteorExecutor;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import com.highwayscan.utils.ChunkLoading;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps the chunk data in memory, one {@link ChunkDataRegion} per 32x32 chunks and dimension, and
 * saves and loads the regions as JSON files under {@code addon-chunk-data/<Dimension>/}.
 *
 * Regions further than region-max-dist from the account are written and dropped from memory;
 * regions within it are read back in. Everything else -- which chunk is a trail, where the goals
 * are -- is written and read through the put/get accessors below by ChunkAnalysis and the hunt.
 */
public class ChunkDataManager extends Module {
    public static final String DATA_DIR = "addon-chunk-data";

    //ticks between two sweeps of the resident regions
    private static final int SWEEP_INTERVAL = 50;

    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    private final Setting<Integer> regionMaxDist = sgGeneral.add(new IntSetting.Builder()
        .name("region-max-dist")
        .description("A region further than this from the account is saved and unloaded; regions nearer are kept in memory. Distance in blocks.")
        .defaultValue(6500)
        .min(0)
        .sliderMax(30000)
        .build()
    );

    private final Setting<Boolean> saveRegions = sgGeneral.add(new BoolSetting.Builder()
        .name("save-regions")
        .description("Write region files to " + DATA_DIR + "/ on disk. Off: regions only live in memory and are gone once unloaded or the game closes. Files already on disk are left alone.")
        .defaultValue(true)
        .build()
    );

    //a failed save is the only thing this module says
    private final ChatLog chat = ChatLog.importantOnly(this);

    public ChunkDataManager() {
        super(HighwayScanAddon.CATEGORY, "chunk-data-manager", "Saves and loads the chunk data (terrain age, old chunks and trail goals) as region files.");

        //the region writer is a daemon thread, so it would die with the JVM -- what is still in
        //memory when the game closes is queued, and whatever is queued gets written first
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            saveAll();
            drainRegionWriter();
        }, "addon-chunk-data-writer-drain"));
    }

    public final ConcurrentHashMap<RegionPos, ChunkDataRegion> regionListOverworld = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<RegionPos, ChunkDataRegion> regionListNether = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<RegionPos, ChunkDataRegion> regionListEnd = new ConcurrentHashMap<>();

    public ConcurrentHashMap<RegionPos, ChunkDataRegion> getDimensionRegionList(Dimension dimension) {
        return switch (dimension) {
            case Nether -> regionListNether;
            case Overworld -> regionListOverworld;
            case End -> regionListEnd;
        };
    }

    //--- the goal data version ---------------------------------------------------------------------
    //
    //Bumped by every write that can change what the goal maps hold and by every region coming into
    //or leaving memory. The accumulated goal maps (TrailGoals) remember the version they were built
    //at and rebuild once it differs.
    private final AtomicLong goalDataVersion = new AtomicLong();

    public long goalDataVersion() {
        return goalDataVersion.get();
    }

    private void goalDataChanged() {
        goalDataVersion.incrementAndGet();
    }

    //--- regions changed since the remote foundation last uploaded ----------------------------------

    /** A region of a dimension, as the uploads name it. */
    public record RegionKey(RegionPos pos, Dimension dimension) {}

    private final Set<RegionKey> changedRegions = ConcurrentHashMap.newKeySet();

    private void regionChanged(ChunkPos chunkPos) {
        changedRegions.add(new RegionKey(new RegionPos(chunkPos), PlayerUtils.getDimension()));
    }

    /** The regions written to since the last call, and forgets them: the remote foundation's uploads. */
    public Set<RegionKey> takeChangedRegions() {
        Set<RegionKey> taken = new java.util.HashSet<>(changedRegions);
        changedRegions.removeAll(taken);
        return taken;
    }

    /**
     * A region downloaded from the server, made resident: merged into the region held for it (the
     * server's values win where both have one), or put in as it is.
     */
    public void mergeDownloaded(RegionPos regionPos, Dimension dimension, ChunkDataRegion downloaded) {
        var regionList = getDimensionRegionList(dimension);
        ChunkDataRegion current = regionList.putIfAbsent(regionPos, downloaded);
        if (current != null) current.mergeFrom(downloaded);
        Portaled.complete(current != null ? current : downloaded, regionList);
        goalDataChanged();
    }

    //--- regions in memory -------------------------------------------------------------------------

    public ChunkDataRegion accessRegion(ChunkPos chunkPos) {
        return accessRegion(chunkPos, PlayerUtils.getDimension());
    }

    /**
     * The region holding this chunk, made resident if it is not: back from the evicted-but-unsaved
     * set, read synchronously from its file when it lies within the sweep's range, or else an empty
     * placeholder that an async load merges the file into once it has been read.
     */
    public ChunkDataRegion accessRegion(ChunkPos chunkPos, Dimension dimension) {
        RegionPos regionPos = new RegionPos(chunkPos);
        var regionList = getDimensionRegionList(dimension);

        ChunkDataRegion region = regionList.get(regionPos);
        if (region != null) return region;

        if (evictedUnsaved.containsKey(regionKey(regionPos, dimension)) || sweepWouldLoad(regionPos, dimension)) {
            region = loadIntoMemory(regionPos, dimension);
        }

        if (region == null) {
            region = new ChunkDataRegion(regionPos, dimension);

            //if another thread got a copy in first, that one stays: it may hold data already
            ChunkDataRegion raced = regionList.putIfAbsent(regionPos, region);
            if (raced != null) return raced;

            goalDataChanged();
            loadRegionAsync(regionPos, dimension);
        }

        return region;
    }

    /**
     * Makes a region resident from what this machine has on disk, synchronously. Returns the region
     * now resident, or null when there is nothing on disk for it.
     */
    private ChunkDataRegion loadIntoMemory(RegionPos regionPos, Dimension dimension) {
        var regionList = getDimensionRegionList(dimension);

        ChunkDataRegion region = evictedUnsaved.remove(regionKey(regionPos, dimension));
        if (region == null) region = loadRegion(regionPos, dimension);
        if (region == null) return null;

        ChunkDataRegion resident = regionList.putIfAbsent(regionPos, region);
        if (resident != null) return resident;

        Portaled.complete(region, regionList);
        goalDataChanged();
        return region;
    }

    private final Set<String> loadingRegions = ConcurrentHashMap.newKeySet();

    private static String regionKey(RegionPos regionPos, Dimension dimension) {
        return dimension.name() + ":" + regionPos;
    }

    private void loadRegionAsync(RegionPos regionPos, Dimension dimension) {
        String key = regionKey(regionPos, dimension);
        if (!loadingRegions.add(key)) return;

        MeteorExecutor.execute(() -> {
            try {
                //this machine's file with the server's copy over it, when the remote foundation
                //downloads regions: that holds what every account sent, but only the maps the web map
                //draws -- taken by itself it would cost the file all the others at the next save
                ChunkDataRegion loaded = loadRegion(regionPos, dimension);
                RemoteFoundation remote = RemoteFoundation.get();
                ChunkDataRegion downloaded = remote != null ? remote.regions().download(regionPos, dimension) : null;
                if (loaded == null) loaded = downloaded;
                else if (downloaded != null) loaded.mergeFrom(downloaded);
                if (loaded == null) return;

                ChunkDataRegion current = getDimensionRegionList(dimension).get(regionPos);
                if (current != null) {
                    current.mergeFrom(loaded);
                } else {
                    getDimensionRegionList(dimension).put(regionPos, loaded);
                }
                Portaled.complete(current != null ? current : loaded, getDimensionRegionList(dimension));
                goalDataChanged();
            } finally {
                loadingRegions.remove(key);
            }
        });
    }

    /**
     * The region, once everything on disk for it is in it; null while it is still being read, which
     * asking for it starts.
     */
    public ChunkDataRegion regionIfLoaded(RegionPos regionPos, Dimension dimension) {
        ChunkDataRegion region = accessRegion(new ChunkPos(RegionPos.toChunkCoords(regionPos.regX), RegionPos.toChunkCoords(regionPos.regZ)), dimension);
        return loadingRegions.contains(regionKey(regionPos, dimension)) ? null : region;
    }

    /**
     * Whether the sweep would load this region if it ran now: within region-max-dist of the account,
     * in the account's own dimension.
     */
    private boolean sweepWouldLoad(RegionPos regionPos, Dimension dimension) {
        if (mc.player == null || dimension != PlayerUtils.getDimension()) return false;

        int regionRange = regionRange();
        int centerX = Math.floorDiv((int) Math.floor(mc.player.getX()), RegionPos.REGION_SIZE * 16);
        int centerZ = Math.floorDiv((int) Math.floor(mc.player.getZ()), RegionPos.REGION_SIZE * 16);

        return Math.abs(regionPos.regX - centerX) <= regionRange && Math.abs(regionPos.regZ - centerZ) <= regionRange;
    }

    //ceiling, not floor: a floored range under-covers region-max-dist
    public int regionRange() {
        return (regionMaxDist.get() + (RegionPos.REGION_SIZE * 16) - 1) / (RegionPos.REGION_SIZE * 16);
    }

    //whether the server has put the account somewhere yet -- until its position packet lands the
    //account stands at 0,0,0 and a sweep from there would load and unload the wrong regions
    private boolean playerPositioned() {
        return ChunkLoading.playerPlaced();
    }

    /** Saves and drops the regions out of range, loads the ones in range, in the account's dimension. */
    private void sweepRegions() {
        if (!playerPositioned()) return;

        Dimension dimension = PlayerUtils.getDimension();
        var regionList = getDimensionRegionList(dimension);
        Set<RegionPos> loaded = ConcurrentHashMap.newKeySet();

        for (ChunkDataRegion region : regionList.values()) {
            //the same test the loading below uses, so a region is never dropped and read straight back
            if (!sweepWouldLoad(region.regionPos, dimension)) {
                evict(region, dimension);
            } else {
                loaded.add(region.regionPos);
            }
        }

        int regionRange = regionRange();
        int centerX = Math.floorDiv((int) Math.floor(mc.player.getX()), RegionPos.REGION_SIZE * 16);
        int centerZ = Math.floorDiv((int) Math.floor(mc.player.getZ()), RegionPos.REGION_SIZE * 16);

        for (int i = centerX - regionRange; i <= centerX + regionRange; i++) {
            for (int j = centerZ - regionRange; j <= centerZ + regionRange; j++) {
                RegionPos regionPos = new RegionPos(i, j);
                if (!loaded.contains(regionPos)) loadIntoMemory(regionPos, dimension);
            }
        }
    }

    //--- writing region files, off the client thread ------------------------------------------------

    //one thread, so two saves of the same region never land out of order
    private final ExecutorService regionWriter = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "addon-chunk-data-writer");
        thread.setDaemon(true);
        return thread;
    });

    //saves queued or running, per region
    private final ConcurrentHashMap<String, Integer> outstandingWrites = new ConcurrentHashMap<>();

    //regions the sweep has taken out of memory whose save has not landed yet
    private final ConcurrentHashMap<String, ChunkDataRegion> evictedUnsaved = new ConcurrentHashMap<>();

    //SHA-256 of the JSON last written for each region this session, so an unchanged region is not rewritten
    private final ConcurrentHashMap<String, byte[]> writtenDigests = new ConcurrentHashMap<>();

    /** Takes a region out of memory with its save queued; false while an async load is still merging into it. */
    private boolean evict(ChunkDataRegion region, Dimension dimension) {
        String key = regionKey(region.regionPos, dimension);
        if (loadingRegions.contains(key)) return false;

        queueWrite(key, region, dimension, true);
        goalDataChanged();
        return true;
    }

    private void queueWrite(String key, ChunkDataRegion region, Dimension dimension, boolean evicting) {
        outstandingWrites.merge(key, 1, Integer::sum);

        if (evicting) {
            evictedUnsaved.put(key, region);
            getDimensionRegionList(dimension).remove(region.regionPos, region);
        }

        Runnable write = () -> {
            boolean written = false;
            try {
                written = writeRegionFile(key, region, dimension);
            } finally {
                finishWrite(key, dimension, written);
            }
        };

        try {
            regionWriter.execute(write);
        } catch (RejectedExecutionException e) {
            //the writer has been shut down, the game is closing: write it here rather than lose it
            write.run();
        }
    }

    private void finishWrite(String key, Dimension dimension, boolean written) {
        outstandingWrites.compute(key, (k, outstanding) -> {
            if (outstanding == null || outstanding <= 1) {
                ChunkDataRegion unsaved = evictedUnsaved.get(k);

                //a failed last write puts the region back into memory for the next sweep to try again
                if (!written && unsaved != null) {
                    getDimensionRegionList(dimension).putIfAbsent(unsaved.regionPos, unsaved);
                    goalDataChanged();
                }

                evictedUnsaved.remove(k);
                return null;
            }

            return outstanding - 1;
        });
    }

    private static Path regionDir(Dimension dimension) {
        return Paths.get(DATA_DIR, dimension.toString());
    }

    private static Path regionFile(RegionPos regionPos, Dimension dimension) {
        return regionDir(dimension).resolve(regionPos.toString() + ".json");
    }

    /** Serializes a region and puts it on disk, unless it is exactly what was last written for it. */
    private boolean writeRegionFile(String key, ChunkDataRegion region, Dimension dimension) {
        if (!saveRegions.get()) return true;
        //ground only asked about, not recorded
        if (region.isEmpty() && !Files.exists(regionFile(region.regionPos, dimension))) return true;

        String json = regionToJson(region);
        if (json == null) return false;

        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        byte[] digest = sha256(bytes);

        if (digest != null && Arrays.equals(digest, writtenDigests.get(key))) return true;

        try {
            Files.createDirectories(regionDir(dimension));

            Path file = regionFile(region.regionPos, dimension);
            Path temp = regionDir(dimension).resolve(region.regionPos.toString() + ".json.tmp");

            //written beside the real file and moved over it, so a crash leaves the previous file whole
            Files.write(temp, bytes);

            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }

            if (digest != null) writtenDigests.put(key, digest);
            return true;
        } catch (IOException e) {
            HighwayScanAddon.LOG.error("ChunkDataManager: could not write region {}", key, e);
            mc.execute(() -> chat.important("[ChunkData] saving a region failed, see the log"));
            return false;
        }
    }

    private static String regionToJson(ChunkDataRegion region) {
        StringWriter out = new StringWriter();

        try (JsonWriter writer = new JsonWriter(out)) {
            region.writeJson(writer);
        } catch (IOException e) {
            HighwayScanAddon.LOG.error("ChunkDataManager: could not serialize region {}", region.regionPos, e);
            return null;
        }

        return out.toString();
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    private void drainRegionWriter() {
        regionWriter.shutdown();

        try {
            regionWriter.awaitTermination(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Reads a region's file, or null when there is none. */
    private ChunkDataRegion loadRegion(RegionPos regionPos, Dimension dimension) {
        Path file = regionFile(regionPos, dimension);
        if (!Files.exists(file)) return null;

        try (JsonReader reader = new JsonReader(new BufferedReader(new FileReader(file.toFile())))) {
            return ChunkDataRegion.fromJson(reader, regionPos, dimension);
        } catch (IOException | RuntimeException e) {
            HighwayScanAddon.LOG.error("ChunkDataManager: could not read region file {}", file, e);
            return null;
        }
    }

    /** Queues a resident region to be written; false when it is not resident or still being loaded. */
    private boolean saveRegion(RegionPos regionPos, Dimension dimension) {
        String key = regionKey(regionPos, dimension);
        if (loadingRegions.contains(key)) return false;

        ChunkDataRegion region = getDimensionRegionList(dimension).get(regionPos);
        if (region == null) return false;

        queueWrite(key, region, dimension, false);
        return true;
    }

    private void saveAll() {
        for (Dimension dimension : Dimension.values()) {
            for (ChunkDataRegion region : getDimensionRegionList(dimension).values()) {
                saveRegion(region.regionPos, dimension);
            }
        }
    }

    //--- put / get -------------------------------------------------------------------------------------

    public int getTerrainAge(ChunkPos chunkPos) {
        return accessRegion(chunkPos).terrainAge.getOrDefault(new ChunkPosSerializable(chunkPos), -1);
    }

    public void putTerrainAge(ChunkPos chunkPos, int age) {
        accessRegion(chunkPos).terrainAge.put(new ChunkPosSerializable(chunkPos), age);
        regionChanged(chunkPos);
    }

    /** Whether the analysis has read this chunk before: anything above -1 is ground this machine has had in hand. */
    public boolean seen(ChunkPos chunkPos) {
        return getTerrainAge(chunkPos) > -1;
    }

    public int getOldChunk(ChunkPos chunkPos) {
        return accessRegion(chunkPos).oldChunks.getOrDefault(new ChunkPosSerializable(chunkPos), -1);
    }

    public void putOldChunk(ChunkPos chunkPos, int val) {
        accessRegion(chunkPos).oldChunks.putIfAbsent(new ChunkPosSerializable(chunkPos), val);
        goalDataChanged();
        regionChanged(chunkPos);
    }

    private static boolean insideWorld(ChunkPos chunkPos) {
        return Math.abs(chunkPos.x) <= 30_000_000 / 16 && Math.abs(chunkPos.z) <= 30_000_000 / 16;
    }

    public void putRecentGoal(ChunkPos chunkPos, int val) {
        if (!insideWorld(chunkPos)) return;
        accessRegion(chunkPos).goalsRecent.put(new ChunkPosSerializable(chunkPos), val);
        goalDataChanged();
        regionChanged(chunkPos);
    }

    public void put1d12Goal(ChunkPos chunkPos, int val) {
        if (!insideWorld(chunkPos)) return;
        accessRegion(chunkPos).goals1d12.put(new ChunkPosSerializable(chunkPos), val);
        goalDataChanged();
        regionChanged(chunkPos);
    }

    public void putAncientGoal(ChunkPos chunkPos, int val) {
        if (!insideWorld(chunkPos)) return;
        accessRegion(chunkPos).goalsAncient.put(new ChunkPosSerializable(chunkPos), val);
        goalDataChanged();
        regionChanged(chunkPos);
    }

    public void removeGoalRecent(ChunkPos chunkPos) {
        if (accessRegion(chunkPos).goalsRecent.remove(new ChunkPosSerializable(chunkPos)) != null) goalRemoved(chunkPos);
    }

    public void removeGoal1d12(ChunkPos chunkPos) {
        if (accessRegion(chunkPos).goals1d12.remove(new ChunkPosSerializable(chunkPos)) != null) goalRemoved(chunkPos);
    }

    public void removeGoalAncient(ChunkPos chunkPos) {
        if (accessRegion(chunkPos).goalsAncient.remove(new ChunkPosSerializable(chunkPos)) != null) goalRemoved(chunkPos);
    }

    private void goalRemoved(ChunkPos chunkPos) {
        goalDataChanged();
        regionChanged(chunkPos);
    }

    /**
     * Every goal of every source within a radius of a point, in the account's dimension, taken out:
     * the hunt's sweep at the investigate radius. The regions the radius reaches are made resident
     * first, so no goal escapes by lying in one still on disk. Returns how many went.
     */
    public int removeGoalsWithin(double x, double z, double radius) {
        Dimension dimension = PlayerUtils.getDimension();
        int chunkRadius = (int) Math.ceil(radius / 16) + 1;
        int centreChunkX = Math.floorDiv((int) Math.floor(x), 16);
        int centreChunkZ = Math.floorDiv((int) Math.floor(z), 16);

        int removed = 0;
        for (int regX = RegionPos.toRegionCoord(centreChunkX - chunkRadius); regX <= RegionPos.toRegionCoord(centreChunkX + chunkRadius); regX++) {
            for (int regZ = RegionPos.toRegionCoord(centreChunkZ - chunkRadius); regZ <= RegionPos.toRegionCoord(centreChunkZ + chunkRadius); regZ++) {
                ChunkDataRegion region = accessRegion(new ChunkPos(RegionPos.toChunkCoords(regX), RegionPos.toChunkCoords(regZ)), dimension);
                int here = removeWithin(region.goalsRecent, x, z, radius)
                    + removeWithin(region.goals1d12, x, z, radius)
                    + removeWithin(region.goalsAncient, x, z, radius);
                if (here > 0) changedRegions.add(new RegionKey(region.regionPos, dimension));
                removed += here;
            }
        }

        if (removed > 0) goalDataChanged();
        return removed;
    }

    private static int removeWithin(ConcurrentHashMap<ChunkPosSerializable, Integer> goals, double x, double z, double radius) {
        int before = goals.size();
        goals.keySet().removeIf(key -> {
            ChunkPos chunk = key.toChunkPos();
            return Math.hypot(chunk.getCenterX() - x, chunk.getCenterZ() - z) <= radius;
        });
        return before - goals.size();
    }

    //--- the deeper analysis ------------------------------------------------------------------------------
    //
    //What chunk-analysis's deep pass, area-analysis and entity-analysis write down for
    //portal-skip-detector, trail-finder and stash-alert. Plain storage: what a value means is the
    //business of whoever reads it. Only the maps the web map draws mark their region for upload.

    private int read(ChunkPos chunkPos, Function<ChunkDataRegion, ConcurrentHashMap<ChunkPosSerializable, Integer>> map, int fallback) {
        return map.apply(accessRegion(chunkPos)).getOrDefault(new ChunkPosSerializable(chunkPos), fallback);
    }

    private void write(ChunkPos chunkPos, Function<ChunkDataRegion, ConcurrentHashMap<ChunkPosSerializable, Integer>> map, int val) {
        map.apply(accessRegion(chunkPos)).put(new ChunkPosSerializable(chunkPos), val);
    }

    //portals: 1 where a nether portal block was seen in the chunk. Somebody has been there already,
    //which explains whatever else the ground round it looks like: the nine chunks are portaled, which
    //trail-follower's SkipNew can go by, and nothing in them is a suspicious spot or a checkout spot
    public void putPortal(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.portals, val);
        regionChanged(chunkPos);
        if (val <= 0) return;

        int r = Portaled.RADIUS;
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                ChunkPos around = new ChunkPos(chunkPos.x + x, chunkPos.z + z);
                if (accessRegion(around).markPortaled(new ChunkPosSerializable(around))) regionChanged(around);
            }
        }
    }

    /** Whether there is a portal in or beside this chunk. */
    public boolean portaled(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.portaled, 0) == 1;
    }

    public int getPortal(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.portals, -1);
    }

    /** Whether a portal was seen in this chunk of the given dimension. */
    public boolean portalIn(ChunkPos chunkPos, Dimension dimension) {
        return accessRegion(chunkPos, dimension).portals.getOrDefault(new ChunkPosSerializable(chunkPos), -1) > 0;
    }

    /** The portals recorded within radius chunks of this one, in the account's dimension. */
    public List<ChunkPos> portalsNear(ChunkPos center, int radius) {
        List<ChunkPos> found = new ArrayList<>();

        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                ChunkPos chunk = new ChunkPos(center.x + x, center.z + z);
                if (getPortal(chunk) > 0) found.add(chunk);
            }
        }

        return found;
    }

    /**
     * Lava or water still flowing in the chunk: written once. The spawnless areas around it (two
     * chunks out, the chunk itself aside) are taken back -- ground still settling is no proof of
     * anything spawn-proofed.
     */
    public void putUnfinishedChunk(ChunkPos chunkPos, int val) {
        ChunkDataRegion region = accessRegion(chunkPos);
        if (region.unfinishedChunks.putIfAbsent(new ChunkPosSerializable(chunkPos), val) != null) return;
        regionChanged(chunkPos);

        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                if (x == 0 && z == 0) continue;
                putSpawnlessArea(new ChunkPos(chunkPos.x + x, chunkPos.z + z), 0);
            }
        }
    }

    public int getUnfinishedChunk(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.unfinishedChunks, -1);
    }

    //--- phase trails ---

    /** What phaseFound holds where the edge scan found a phase trail. */
    public static final int PHASE_FOUND = ChunkDataRegion.PHASE_FOUND;

    /** A chunk the edge scan found a phase trail in: a goal, unless it has been flown over. True where it had not been found before. */
    public boolean putPhaseFound(ChunkPos chunkPos) {
        if (!insideWorld(chunkPos)) return false;
        Integer before = accessRegion(chunkPos).phaseFound.put(new ChunkPosSerializable(chunkPos), PHASE_FOUND);
        putPhaseGoal(chunkPos);
        return before == null || before != PHASE_FOUND;
    }

    /** A chunk to fly a phase trail along to, found or predicted; one written before stays what it is. */
    public void putPhaseGoal(ChunkPos chunkPos) {
        if (!insideWorld(chunkPos)) return;
        if (accessRegion(chunkPos).goalsPhase.putIfAbsent(new ChunkPosSerializable(chunkPos), 1) != null) return;
        goalDataChanged();
        regionChanged(chunkPos);
    }

    /** Whether a chunk is a phase goal, or was one, or has been flown over. */
    public boolean phaseKnown(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.goalsPhase, -1) >= 0;
    }

    /** The chunks within radius chunks (a square) the edge scan found a phase trail in. */
    public List<ChunkPosSerializable> definitePhaseNear(ChunkPos center, int radius) {
        List<ChunkPosSerializable> found = new ArrayList<>();
        var regions = getDimensionRegionList(PlayerUtils.getDimension());

        for (int regX = RegionPos.toRegionCoord(center.x - radius); regX <= RegionPos.toRegionCoord(center.x + radius); regX++) {
            for (int regZ = RegionPos.toRegionCoord(center.z - radius); regZ <= RegionPos.toRegionCoord(center.z + radius); regZ++) {
                ChunkDataRegion region = regions.get(new RegionPos(regX, regZ));
                if (region == null) continue;

                region.phaseFound.forEach((chunk, kind) -> {
                    if (kind == PHASE_FOUND && Math.abs(chunk.x - center.x) <= radius && Math.abs(chunk.z - center.z) <= radius) found.add(chunk);
                });
            }
        }

        return found;
    }

    /**
     * The phase goals within radius chunks of the account, flown over and done with. With closeGround
     * the ground without one as well, so that none is predicted onto it afterwards.
     */
    public void sweepPhaseGoals(ChunkPos at, double radius, boolean closeGround) {
        int reach = (int) radius;
        boolean goalsGone = false;

        for (int x = -reach; x <= reach; x++) {
            for (int z = -reach; z <= reach; z++) {
                if (Math.hypot(x, z) > radius) continue;

                ChunkPos chunkPos = new ChunkPos(at.x + x, at.z + z);
                ChunkPosSerializable key = new ChunkPosSerializable(chunkPos);
                var goals = accessRegion(chunkPos).goalsPhase;

                Integer before = goals.get(key);
                if (before == null ? !closeGround : before <= 0) continue;

                goals.put(key, 0);
                regionChanged(chunkPos);
                goalsGone |= before != null;
            }
        }

        if (goalsGone) goalDataChanged();
    }

    public void putLeastSpawnlessStretch(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.leastSpawnlessStretch, val);
    }

    public int getLeastSpawnlessStretch(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.leastSpawnlessStretch, -1);
    }

    /** The suspicious readings, each in a region map of its own, each a layer on the chunk radar. */
    public enum Mark {
        //air below y 32 in a 1.19 nether chunk (chunk-analysis)
        SusAirLow(r -> r.susAirLow),
        //air above air-sus-above in a 1.19 nether chunk (chunk-analysis)
        SusAirHigh(r -> r.susAirHigh),
        //a dense mob cluster at a flow-free centre in a loaded area: the cluster's size (area-analysis)
        MobCluster(r -> r.mobClusters),
        //striders standing in a column of flowing lava (entity-analysis)
        HighStrider(r -> r.highStriders),
        //entities the nether does not have of itself (entity-analysis)
        UnusualEntity(r -> r.unusualEntities),
        //other players' firework rockets (entity-analysis)
        Rocket(r -> r.rockets),
        //chest minecarts pushed off the middle of their block (stash-alert)
        ShiftedMinecart(r -> r.shiftedMinecarts),
        //chest minecarts stacked two or more within a block of each other: how many (stash-alert)
        StackedMinecarts(r -> r.stackedMinecarts);

        final Function<ChunkDataRegion, ConcurrentHashMap<ChunkPosSerializable, Integer>> map;

        Mark(Function<ChunkDataRegion, ConcurrentHashMap<ChunkPosSerializable, Integer>> map) {
            this.map = map;
        }

        public ConcurrentHashMap<ChunkPosSerializable, Integer> of(ChunkDataRegion region) {
            return map.apply(region);
        }
    }

    /** Sets a mark's value on a chunk. */
    public void putMark(Mark mark, ChunkPos chunkPos, int val) {
        write(chunkPos, mark.map, val);
    }

    /** Counts one more of a mark on a chunk. */
    public void addMark(Mark mark, ChunkPos chunkPos) {
        mark.map.apply(accessRegion(chunkPos)).merge(new ChunkPosSerializable(chunkPos), 1, Integer::sum);
    }

    public int getMark(Mark mark, ChunkPos chunkPos) {
        return read(chunkPos, mark.map, -1);
    }

    //how many cave-air disturbances mark the chunk; 0 where it was scanned and none mark it
    public void putCaveDisturbances(ChunkPos chunkPos, int count) {
        write(chunkPos, r -> r.caveDisturbances, count);
    }

    public int getCaveDisturbances(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.caveDisturbances, -1);
    }

    //the weighed mob count seen in a chunk before it came within entity-analysis's seen distance
    public void addMob(ChunkPos chunkPos, int weight) {
        if (getMobRadiusChunk(chunkPos)) return;
        write(chunkPos, r -> r.preExistingMobs, getPreExistingMobs(chunkPos) + weight);
    }

    public int getPreExistingMobs(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.preExistingMobs, -1);
    }

    //whether entity-analysis has had the chunk within its seen distance, mobs and all
    public void putMobRadiusChunk(ChunkPos chunkPos, boolean val) {
        write(chunkPos, r -> r.mobRadiusChunks, val ? 1 : 0);
    }

    public boolean getMobRadiusChunk(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.mobRadiusChunks, 0) == 1;
    }

    //the mob counts spread over the chunks around them, kept as hundredths
    public void addPreExistingMobsCons(ChunkPos chunkPos, double weight) {
        write(chunkPos, r -> r.preExistingMobsCons, (int) Math.round((getPreExistingMobsCons(chunkPos) + weight) * 100));
    }

    public double getPreExistingMobsCons(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.preExistingMobsCons, 0) / 100.0;
    }

    public void addOnLavaEntity(ChunkPos chunkPos, int n) {
        if (getMobRadiusChunk(chunkPos)) return;
        write(chunkPos, r -> r.onLavaEntities, getOnLavaEntities(chunkPos) + n);
    }

    public int getOnLavaEntities(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.onLavaEntities, 0);
    }

    //1 where an item lay on the floor
    public void putFloorItem(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.floorItems, val);
    }

    public int getFloorItem(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.floorItems, -1);
    }

    public void putTrailCenter(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.trailCenters, val);
    }

    public int getTrailCenter(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.trailCenters, -1);
    }

    public void putHasScannedTrailCenter(ChunkPos chunkPos, boolean val) {
        write(chunkPos, r -> r.hasScannedTrailCenters, val ? 1 : 0);
    }

    public boolean getHasScannedTrailCenter(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.hasScannedTrailCenters, 0) == 1;
    }

    //the trails too narrow for a trail centre -- see ThinTrail
    public void putThinTrailCenter(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.thinTrailCentersR2, val);
    }

    public void putHasScannedThinTrailCenter(ChunkPos chunkPos, boolean val) {
        write(chunkPos, r -> r.hasScannedThinTrailCentersR2, val ? 1 : 0);
    }

    public boolean getHasScannedThinTrailCenter(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.hasScannedThinTrailCentersR2, 0) == 1;
    }

    public void put1d12TrailCenter(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.trailCenters1d12, val);
    }

    public void putHasScanned1d12TrailCenter(ChunkPos chunkPos, boolean val) {
        write(chunkPos, r -> r.hasScanned1d12TrailCenters, val ? 1 : 0);
    }

    public boolean getHasScanned1d12TrailCenter(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.hasScanned1d12TrailCenters, 0) == 1;
    }

    public void putPacketSusAreaCenter(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.packetSusAreaCenters, val);
    }

    public int getPacketSusAreaCenter(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.packetSusAreaCenters, -1);
    }

    public void putHasScannedPacketSusArea(ChunkPos chunkPos, boolean val) {
        write(chunkPos, r -> r.hasScannedPacketSusAreas, val ? 1 : 0);
    }

    public boolean getHasScannedPacketSusArea(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.hasScannedPacketSusAreas, 0) == 1;
    }

    public void putFlowSusAreaCenter(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.flowSusAreaCenters, val);
    }

    public int getFlowSusAreaCenter(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.flowSusAreaCenters, -1);
    }

    public void putHasScannedFlowSusArea(ChunkPos chunkPos, boolean val) {
        write(chunkPos, r -> r.hasScannedFlowSusAreas, val ? 1 : 0);
    }

    public boolean getHasScannedFlowSusArea(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.hasScannedFlowSusAreas, 0) == 1;
    }

    public void putD12AreaCenter(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.d12SusAreaCenters, val);
    }

    public void putHasScannedD12Area(ChunkPos chunkPos, boolean val) {
        write(chunkPos, r -> r.hasScannedD12Area, val ? 1 : 0);
    }

    public boolean getHasScannedD12Area(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.hasScannedD12Area, 0) == 1;
    }

    public void putSpawnlessArea(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.spawnlessArea, val);
    }

    public int getSpawnlessArea(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.spawnlessArea, -1);
    }

    public void putHasScannedSpawnlessArea(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.hasScannedSpawnArea, val);
    }

    public int getHasScannedSpawnlessArea(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.hasScannedSpawnArea, -1);
    }

    public void putSingularRecentChunk(ChunkPos chunkPos, int val) {
        write(chunkPos, r -> r.singularRecentChunks, val);
    }

    //--- seen in the overworld ---
    //
    //One nether chunk stands for eight by eight chunks of overworld. Once any of those has been seen,
    //whatever made the nether chunk worth a look has been looked at: it is no suspicious spot and no
    //checkout spot any more, and never becomes one again. Asked on reading as well as on writing,
    //since a region read from disk late brings back what was stored before the mark.

    /** How many overworld chunks on a side one nether chunk stands for. */
    public static final int OVERWORLD_CHUNKS_PER_CELL = 8;

    /** The nether chunk that stands for an overworld chunk. */
    public static ChunkPos netherChunkOf(ChunkPos overworldChunk) {
        return new ChunkPos(Math.floorDiv(overworldChunk.x, OVERWORLD_CHUNKS_PER_CELL), Math.floorDiv(overworldChunk.z, OVERWORLD_CHUNKS_PER_CELL));
    }

    /** An overworld chunk has arrived: the nether chunk that stands for it has been seen. */
    public void markSeenInOverworld(ChunkPos overworldChunk) {
        ChunkPos cell = netherChunkOf(overworldChunk);
        Integer before = accessRegion(cell, Dimension.Nether).seenInOverworld.putIfAbsent(new ChunkPosSerializable(cell), 1);
        if (before == null) unsavedSeen.add(new RegionPos(cell));
    }

    //The sweep only looks after the dimension the account is in, so the marks' nether regions would not
    //be written before the account leaves the server: these are, every SEEN_SAVE_INTERVAL.
    private final Set<RegionPos> unsavedSeen = ConcurrentHashMap.newKeySet();
    private static final int SEEN_SAVE_INTERVAL = 20 * 60;

    private void saveSeen() {
        //one still being read in has its turn the next time
        unsavedSeen.removeIf(pos -> !regionListNether.containsKey(pos) || saveRegion(pos, Dimension.Nether));
    }

    /** Whether a nether chunk has been seen in the overworld. */
    public boolean seenInOverworld(ChunkPos netherChunk) {
        return accessRegion(netherChunk, Dimension.Nether).seenInOverworld.containsKey(new ChunkPosSerializable(netherChunk));
    }

    /** Whether the account is in the nether and this chunk of it has been seen in the overworld. */
    public boolean dismissed(ChunkPos chunkPos) {
        return PlayerUtils.getDimension() == Dimension.Nether && seenInOverworld(chunkPos);
    }

    //the suspicion level, kept as hundredths; -1 where none has been written
    public double getSusLvl(ChunkPos chunkPos) {
        if (dismissed(chunkPos)) return -1;
        int stored = read(chunkPos, r -> r.susLvl, Integer.MIN_VALUE);
        return stored == Integer.MIN_VALUE ? -1 : stored / 100.0;
    }

    public void putSusLvlValue(ChunkPos chunkPos, double level) {
        if (dismissed(chunkPos) || portaled(chunkPos)) return;
        write(chunkPos, r -> r.susLvl, (int) Math.round(level * 100));
    }

    /** What the indicators that fired at a chunk have added to its level so far. */
    public int getIndicatorWeight(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.indicatorWeights, 0);
    }

    public void putIndicatorWeight(ChunkPos chunkPos, int total) {
        write(chunkPos, r -> r.indicatorWeights, total);
    }

    /**
     * A spot worth checking out for trail-follower's explore-areas (1), or one seen or ruled out
     * (-1). Nothing new is collected on 1.12 ground while ignore-on-1d12 is on, nor on ground seen in
     * the overworld or beside a portal; taking a spot off always goes through, or old ones would stay
     * on the map for good.
     */
    public void putCheckoutCandidate(ChunkPos chunkPos, int val) {
        if (val > 0) {
            if (dismissed(chunkPos) || portaled(chunkPos)) return;
            TrailFollower follower = TrailFollower.get();
            if (follower != null && follower.ignoreAreasOn1d12.get() && oldTerrain(chunkPos)) return;
        }
        write(chunkPos, r -> r.checkoutCandidates, val);
    }

    public int getCheckoutCandidate(ChunkPos chunkPos) {
        if (dismissed(chunkPos)) return -1;
        return read(chunkPos, r -> r.checkoutCandidates, -1);
    }

    /** How near a checkout spot counts as seen: Manhattan, in chunks, as trail-follower's arrival measures. */
    public static final int CHECKOUT_REACHED_RADIUS = 3;

    public static boolean withinCheckoutReach(ChunkPos from, ChunkPos to) {
        return Math.abs(from.x - to.x) + Math.abs(from.z - to.z) < CHECKOUT_REACHED_RADIUS;
    }

    public int getOwnTrail(ChunkPos chunkPos) {
        return read(chunkPos, r -> r.ownTrail, -1);
    }

    //how wide the own trail is laid: the diamond of thirteen chunks within two of the one underfoot
    private static final int OWN_TRAIL_RADIUS = 2;
    private ChunkPos lastOwnTrailChunk = null;

    /**
     * Lays the account's own trail behind it: on every chunk it moves into, the diamond of chunks
     * within OWN_TRAIL_RADIUS of it -- a diamond, since the corners of a square are ground it passed
     * at twice the distance. hiding-spot-finder reads it.
     */
    private void recordOwnTrail() {
        if (!playerPositioned()) return;

        ChunkPos at = mc.player.getChunkPos();
        if (at.equals(lastOwnTrailChunk)) return;
        lastOwnTrailChunk = at;

        for (int x = -OWN_TRAIL_RADIUS; x <= OWN_TRAIL_RADIUS; x++) {
            for (int z = -OWN_TRAIL_RADIUS; z <= OWN_TRAIL_RADIUS; z++) {
                if (Math.abs(x) + Math.abs(z) > OWN_TRAIL_RADIUS) continue;
                write(new ChunkPos(at.x + x, at.z + z), r -> r.ownTrail, 1);
            }
        }
    }

    /** Whether the chunk is 1.12-era or ancient ground. */
    public boolean oldTerrain(ChunkPos chunkPos) {
        int age = getTerrainAge(chunkPos);
        return age == 0 || age == 1;
    }

    //--- live, never saved -------------------------------------------------------------------------------

    //where the position-relevant mobs stood in each chunk, this session
    private final ConcurrentHashMap<ChunkPos, ArrayList<Vec3d>> liveMobPositions = new ConcurrentHashMap<>();

    public ArrayList<Vec3d> getMobPositions(ChunkPos chunkPos) {
        return liveMobPositions.getOrDefault(chunkPos, new ArrayList<>());
    }

    public void putMobPositions(ChunkPos chunkPos, ArrayList<Vec3d> positions) {
        liveMobPositions.put(chunkPos, positions);
    }

    //chunks with a structure in them (a mansion), this session -- stash-alert does not count those
    private final Set<ChunkPos> structures = ConcurrentHashMap.newKeySet();

    public void putHasStructure(ChunkPos chunkPos) {
        structures.add(chunkPos);
    }

    public boolean hasStructure(ChunkPos chunkPos) {
        return structures.contains(chunkPos);
    }

    /**
     * Counts, within radiusBlocks of a block position in the account's dimension, chunks whose
     * terrain is 1.12-era and chunks that had already been generated. Returns {oldTerrain, recent}.
     * Only the regions held in memory are looked at.
     */
    public int[] countTrailChunksNear(double blockX, double blockZ, double radiusBlocks) {
        var regionList = getDimensionRegionList(PlayerUtils.getDimension());

        int minRx = RegionPos.toRegionCoord((int) Math.floor((blockX - radiusBlocks) / 16));
        int maxRx = RegionPos.toRegionCoord((int) Math.ceil((blockX + radiusBlocks) / 16));
        int minRz = RegionPos.toRegionCoord((int) Math.floor((blockZ - radiusBlocks) / 16));
        int maxRz = RegionPos.toRegionCoord((int) Math.ceil((blockZ + radiusBlocks) / 16));

        int oldTerrain = 0;
        int recent = 0;

        for (int rx = minRx; rx <= maxRx; rx++) {
            for (int rz = minRz; rz <= maxRz; rz++) {
                ChunkDataRegion region = regionList.get(new RegionPos(rx, rz));
                if (region == null) continue;

                for (var entry : region.terrainAge.entrySet()) {
                    if (entry.getValue() == 1 && nearEnough(entry.getKey(), blockX, blockZ, radiusBlocks)) oldTerrain++;
                }

                for (var entry : region.oldChunks.entrySet()) {
                    if (entry.getValue() == 1 && nearEnough(entry.getKey(), blockX, blockZ, radiusBlocks)) recent++;
                }
            }
        }

        return new int[]{oldTerrain, recent};
    }

    private static boolean nearEnough(ChunkPosSerializable chunk, double x, double z, double radius) {
        return Math.hypot(chunk.x * 16 + 8 - x, chunk.z * 16 + 8 - z) <= radius;
    }

    //--- the tick --------------------------------------------------------------------------------------

    private int tickCounter = 0;
    private boolean sweepPending = false;

    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        tickCounter++;

        if (sweepPending && playerPositioned()) {
            sweepPending = false;
            sweepRegions();
        }

        if (tickCounter % SWEEP_INTERVAL == 0) sweepRegions();
        if (tickCounter % SEEN_SAVE_INTERVAL == 0) saveSeen();

        recordOwnTrail();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        //the world is gone with the account: what is in memory goes to disk now, not at the next sweep
        saveAll();
        lastOwnTrailChunk = null;
    }

    @Override
    public void onActivate() {
        //Meteor calls this at every world join, before the server has said where the account is;
        //the tick runs the sweep as soon as there is a position to sweep around
        sweepPending = true;
    }

    @Override
    public void onDeactivate() {
        saveAll();
    }
}
