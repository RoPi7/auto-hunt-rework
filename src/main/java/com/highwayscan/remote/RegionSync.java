package com.highwayscan.remote;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ChunkDataRegion;
import com.highwayscan.data.ChunkPosSerializable;
import com.highwayscan.data.RegionPos;
import com.highwayscan.hud.ChunkRadar;
import com.highwayscan.modules.ChunkDataManager;
import com.highwayscan.modules.RemoteFoundation;
import com.highwayscan.utils.ChunkLoading;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.network.MeteorExecutor;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import net.minecraft.client.MinecraftClient;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The chunk data and the web map: regions uploaded as they change, and downloaded so this account
 * sees what every account has sent -- the old ChunkDataManager's server half, driven by the remote
 * foundation's tick.
 *
 * Uploads, every UPLOAD_INTERVAL_MS, for each region written to since the last time (the data
 * manager keeps the list): /post with the old flat map -- one symbol per chunk -- and the player's
 * state, which the server's older tile path draws from, and /postRegion with the region file's own
 * JSON, carrying a picture of the region in the chunk radar's colours for the web map to show as it
 * is. The server's answer, {"queued":N}, is the number of regions it still has to draw into tiles.
 *
 * Downloads: a region loaded from outside the sweep's range is asked of the server (/getRegion)
 * before this machine's file; and every DOWNLOAD_SWEEP_INTERVAL_MS the regions within
 * region-max-dist that are not held yet, or held empty, are asked for, nearest first, each at most
 * once every REQUERY_MS.
 */
public final class RegionSync {
    private static final long UPLOAD_INTERVAL_MS = 2500;
    private static final long DOWNLOAD_SWEEP_INTERVAL_MS = 2500;
    private static final long REQUERY_MS = 60_000;

    //a backlog reading older than this says nothing about the server now: the uploads stopped, or
    //the server went away; uploads go out every few seconds while anything changes
    private static final long QUEUE_STALE_MS = 30_000;

    private final RemoteFoundation remote;

    private long lastUploadMs = 0;
    private long lastSweepMs = 0;

    private volatile int serverQueue = 0;
    private volatile long serverQueueAt = 0;

    //one download sweep at a time, and when each region was last asked for
    private volatile boolean sweeping = false;
    private final ConcurrentHashMap<String, Long> askedAt = new ConcurrentHashMap<>();

    public RegionSync(RemoteFoundation remote) {
        this.remote = remote;
    }

    private static ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    /** Called from the remote foundation's tick while it is on and has a server. */
    public void tick(long now) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.world == null || !ChunkLoading.playerPlaced()) return;

        if (remote.uploadRegions.get() && now - lastUploadMs >= UPLOAD_INTERVAL_MS) {
            lastUploadMs = now;
            uploadChanged(mc);
        }

        if (remote.downloadRegions.get() && now - lastSweepMs >= DOWNLOAD_SWEEP_INTERVAL_MS) {
            lastSweepMs = now;
            sweep(mc);
        }
    }

    /**
     * How many regions the server still has to draw into tiles, as of its last answer to an upload;
     * 0 when it has not answered lately enough for the number to mean anything.
     */
    public int serverQueue() {
        return System.currentTimeMillis() - serverQueueAt > QUEUE_STALE_MS ? 0 : serverQueue;
    }

    //=== uploads ==========================================================================================

    private void uploadChanged(MinecraftClient mc) {
        ChunkDataManager chunkData = chunkData();
        Set<ChunkDataManager.RegionKey> changed = chunkData.takeChangedRegions();
        if (changed.isEmpty()) return;

        //read on the client thread; the drawing and the sending go off it
        JsonObject state = remote.mapState();
        ChunkRadar radar = ChunkRadar.forWebMap();

        List<ChunkDataRegion> regions = new ArrayList<>();
        for (ChunkDataManager.RegionKey key : changed) {
            ChunkDataRegion region = chunkData.getDimensionRegionList(key.dimension()).get(key.pos());
            //gone from memory since: its file has it, and it changes no more until it is back
            if (region != null) regions.add(region);
        }

        MeteorExecutor.execute(() -> {
            for (ChunkDataRegion region : regions) {
                JsonObject flat = state.deepCopy();
                flat.addProperty("newChunks", flatMap(region));
                flat.addProperty("dim", region.dimension.toString());
                flat.addProperty("posX", String.valueOf(region.regionPos.regX));
                flat.addProperty("posZ", String.valueOf(region.regionPos.regZ));
                upload("/post", flat.toString());

                String json = regionJson(region, radar);
                if (json != null) upload("/postRegion", json);
            }
        });
    }

    /** One upload, on the calling (worker) thread, with the upload timeout; the backlog read off a 200. */
    private void upload(String path, String json) {
        try {
            HttpResponse<String> response = remote.client().send(
                remote.jsonPost(path, json).timeout(remote.uploadTimeout()).build(),
                HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) readQueue(response.body());
            else HighwayScanAddon.LOG.debug("RemoteFoundation: {} answered {}", path, response.statusCode());
        } catch (Exception e) {
            HighwayScanAddon.LOG.debug("RemoteFoundation: {} failed: {}", path, e.toString());
        }
    }

    //{"queued":N,...}; anything else leaves the last reading to go stale
    private void readQueue(String body) {
        try {
            JsonElement root = JsonParser.parseString(body);
            if (root.isJsonObject() && root.getAsJsonObject().get("queued") instanceof JsonElement queued && queued.isJsonPrimitive()) {
                serverQueue = queued.getAsInt();
                serverQueueAt = System.currentTimeMillis();
            }
        } catch (RuntimeException e) {
            //not an answer this client understands
        }
    }

    /**
     * The old client's flat map: 1024 characters, x outer and z inner, one per chunk. A chunk's
     * digit is its old-chunk value (1 old, 0 new, -1 unknown) plus (2 - terrain age) * 2 where the
     * age is known, '-' while the sum is below 0; a recent trail goal is '7'.
     */
    private static String flatMap(ChunkDataRegion region) {
        int size = RegionPos.REGION_SIZE;
        int[][] cells = new int[size][size];
        for (int[] row : cells) java.util.Arrays.fill(row, -1);

        for (Map.Entry<ChunkPosSerializable, Integer> e : region.oldChunks.entrySet()) {
            if (inRegion(region, e.getKey())) cells[Math.floorMod(e.getKey().z, size)][Math.floorMod(e.getKey().x, size)] = e.getValue();
        }

        for (Map.Entry<ChunkPosSerializable, Integer> e : region.terrainAge.entrySet()) {
            if (e.getValue() > -1 && inRegion(region, e.getKey())) cells[Math.floorMod(e.getKey().z, size)][Math.floorMod(e.getKey().x, size)] += (2 - e.getValue()) * 2;
        }

        for (Map.Entry<ChunkPosSerializable, Integer> e : region.goalsRecent.entrySet()) {
            if (e.getValue() > 0 && inRegion(region, e.getKey())) cells[Math.floorMod(e.getKey().z, size)][Math.floorMod(e.getKey().x, size)] = 7;
        }

        StringBuilder s = new StringBuilder(size * size);
        for (int x = 0; x < size; x++) {
            for (int z = 0; z < size; z++) {
                int v = cells[z][x];
                s.append(v < 0 ? "-" : v > 9 ? "e" : String.valueOf(v));
            }
        }
        return s.toString();
    }

    //a chunk only belongs in a region's map when it maps back to that region
    private static boolean inRegion(ChunkDataRegion region, ChunkPosSerializable p) {
        return RegionPos.toRegionCoord(p.x) == region.regionPos.regX && RegionPos.toRegionCoord(p.z) == region.regionPos.regZ;
    }

    /** The region file's JSON with the radar's picture of it, or null when it cannot be written. */
    private static String regionJson(ChunkDataRegion region, ChunkRadar radar) {
        int[] render = null;
        try {
            if (radar != null) render = radar.rasterizeRegion(region);
        } catch (RuntimeException e) {
            //a picture that goes wrong is no reason to lose the upload: the server colours it itself
        }

        StringWriter out = new StringWriter();
        try (JsonWriter writer = new JsonWriter(out)) {
            region.writeJson(writer, render);
        } catch (IOException e) {
            return null;
        }
        return out.toString();
    }

    //=== downloads ===========================================================================================

    /**
     * The server's copy of a region, on the calling thread (never the client's): null when downloads
     * are off, there is no server, the server has nothing for it, or anything fails.
     */
    public ChunkDataRegion download(RegionPos regionPos, Dimension dimension) {
        if (!remote.enabled() || !remote.downloadRegions.get()) return null;

        try {
            HttpRequest request = remote.request("/getRegion/" + dimension + "/" + regionPos.regX + "/" + regionPos.regZ).GET().build();
            HttpResponse<String> response = remote.client().send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return null;

            try (JsonReader reader = new JsonReader(new StringReader(response.body()))) {
                return ChunkDataRegion.fromJson(reader, regionPos, dimension);
            }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The regions within region-max-dist of the account that are not held, or held empty -- a chunk
     * arriving makes an empty one at once -- asked of the server nearest first, off the client thread,
     * one sweep at a time.
     */
    private void sweep(MinecraftClient mc) {
        if (sweeping) return;
        sweeping = true;

        ChunkDataManager chunkData = chunkData();
        Dimension dimension = PlayerUtils.getDimension();
        int range = chunkData.regionRange();
        int centreX = Math.floorDiv(mc.player.getBlockX(), RegionPos.REGION_SIZE * 16);
        int centreZ = Math.floorDiv(mc.player.getBlockZ(), RegionPos.REGION_SIZE * 16);

        MeteorExecutor.execute(() -> {
            try {
                List<int[]> offsets = new ArrayList<>();
                for (int dx = -range; dx <= range; dx++) {
                    for (int dz = -range; dz <= range; dz++) offsets.add(new int[]{dx, dz});
                }
                offsets.sort(Comparator.comparingInt(o -> o[0] * o[0] + o[1] * o[1]));

                long start = System.currentTimeMillis();
                askedAt.values().removeIf(at -> start - at >= REQUERY_MS);

                var regionList = chunkData.getDimensionRegionList(dimension);
                int filled = 0;

                for (int[] offset : offsets) {
                    if (!remote.enabled() || !remote.downloadRegions.get()) break;

                    RegionPos pos = new RegionPos(centreX + offset[0], centreZ + offset[1]);
                    ChunkDataRegion held = regionList.get(pos);
                    if (held != null && !held.isEmpty()) continue;

                    String key = dimension.name() + ":" + pos;
                    if (askedAt.containsKey(key)) continue;
                    askedAt.put(key, System.currentTimeMillis());

                    ChunkDataRegion downloaded = download(pos, dimension);
                    if (downloaded == null || downloaded.isEmpty()) continue;

                    chunkData.mergeDownloaded(pos, dimension, downloaded);
                    filled++;
                }

                if (filled > 0) HighwayScanAddon.LOG.info("RemoteFoundation: {} {} region(s) filled in from the server", filled, dimension);
            } finally {
                sweeping = false;
            }
        });
    }
}
