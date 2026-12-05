package com.highwayscan.modules;

import com.highwayscan.utils.ChatLog;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ChunkPosSerializable;
import com.highwayscan.data.PhasePrediction;
import com.highwayscan.data.TrailGoals;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import meteordevelopment.meteorclient.events.world.ChunkDataEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BlockListSetting;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import com.highwayscan.utils.ChunkLoading;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.collection.PaletteStorage;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.chunk.ArrayPalette;
import net.minecraft.world.chunk.BiMapPalette;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.Palette;
import net.minecraft.world.chunk.PalettedContainer;
import net.minecraft.world.chunk.WorldChunk;

import com.highwayscan.data.CaveDisturbances;
import com.highwayscan.utils.Reactions;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import net.minecraft.block.PillarBlock;
import net.minecraft.fluid.Fluids;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ChunkDeltaUpdateS2CPacket;
import net.minecraft.util.math.Direction;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads every chunk as it arrives and writes down what the hunt follows.
 *
 * Two facts per chunk. Whether it had already been generated when it arrived -- read off the chunk
 * packet's palette, since a freshly generated chunk's palette carries no entries for blocks that
 * are not in it -- which is the recent trail: ground somebody has had loaded since 1.19. And the
 * terrain age -- which marker blocks, introduced by known game updates, the chunk's blocks hold --
 * which tells 1.12 ground and ancient ground from the current generator's.
 *
 * Goals are written where a trail reaches the edge of what is loaded: a recent chunk bordering
 * ground not seen yet, a 1.12 or ancient chunk seen for the first time. Goals whose whole
 * neighbourhood has been seen are swept off again, so what is left points at where the trail goes
 * on.
 */
public class ChunkAnalysis extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<List<Block>> oldTerrainBlocks = sgGeneral.add(new BlockListSetting.Builder()
        .name("1-12-terrain-blocks")
        .description("Blocks which indicate at least 1.12 terrain.")
        .defaultValue(Blocks.NETHER_QUARTZ_ORE, Blocks.ANDESITE, Blocks.DIORITE, Blocks.GRANITE, Blocks.SOUL_SOIL)
        .build()
    );

    private final Setting<List<Block>> newTerrainBlocks = sgGeneral.add(new BlockListSetting.Builder()
        .name("new-terrain-blocks")
        .description("Blocks which indicate at least 1.19 terrain.")
        .defaultValue(Blocks.ANCIENT_DEBRIS, Blocks.NETHER_GOLD_ORE, Blocks.BLACKSTONE, Blocks.COPPER_ORE, Blocks.KELP)
        .build()
    );

    private final Setting<Boolean> filterSingleRecentGoals = sgGeneral.add(new BoolSetting.Builder()
        .name("filter-single-recent-goals")
        .description("Only write a recent goal where the chunk borders ground not seen yet and no freshly generated chunk: a lone old chunk among new ones is noise, a run of them at the edge of the loaded area is a trail going on.")
        .defaultValue(true)
        .build()
    );

    //--- the deep pass: the readings behind portal-skip-detector, area-analysis, trail-finder and
    //stash-alert, run only while one of them is on ---------------------------------------------------

    private final SettingGroup sgDeep = settings.createGroup("Deep analysis");
    private final SettingGroup sgAir = settings.createGroup("Air");
    private final SettingGroup sgEdge = settings.createGroup("Edge scan");

    private final Setting<List<Block>> spawnableBlocks = sgDeep.add(new BlockListSetting.Builder()
        .name("spawnable-blocks")
        .description("Blocks mobs can spawn on: the gaps between them in each column are what area-analysis's spawnless areas are measured by.")
        .defaultValue(Blocks.NETHERRACK, Blocks.NETHER_BRICKS, Blocks.NETHER_GOLD_ORE, Blocks.NETHER_QUARTZ_ORE, Blocks.SOUL_SAND,
            Blocks.SOUL_SOIL, Blocks.BASALT, Blocks.BLACKSTONE, Blocks.WARPED_NYLIUM, Blocks.CRIMSON_NYLIUM, Blocks.POLISHED_BLACKSTONE,
            Blocks.POLISHED_BLACKSTONE_BRICKS, Blocks.CHISELED_POLISHED_BLACKSTONE, Blocks.CRACKED_POLISHED_BLACKSTONE_BRICKS, Blocks.GRAVEL)
        .build()
    );

    private final Setting<List<Block>> nonSpawnPreventingBlocks = sgDeep.add(new BlockListSetting.Builder()
        .name("non-spawn-preventing-blocks")
        .description("Blocks mobs can spawn in, as in air, e.g. grass.")
        .build()
    );

    public final Setting<Boolean> pingPortals = sgDeep.add(new BoolSetting.Builder()
        .name("ping-portals")
        .description("Chime for a chunk with a nether portal in it, and for a 1.12 area area-analysis finds.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> filterPortalSusSpots = sgDeep.add(new BoolSetting.Builder()
        .name("filterPortalSusSpots")
        .description("Rule out the spots worth checking out (trail-follower's explore-areas) within two chunks of a nether portal, not only in the nine chunks round it, which never have any: a portal is somebody having been there already, which explains the area.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> filterSusInNewchunks = sgDeep.add(new BoolSetting.Builder()
        .name("filter-sus-in-newchunks")
        .description("Discard the suspicious findings (pillars, lava, air) in chunks generated for the account.")
        .defaultValue(true)
        .build()
    );

    private final Setting<List<Block>> newChunkBlocks = sgDeep.add(new BlockListSetting.Builder()
        .name("new-chunk-blocks")
        .description("Updates of these blocks arriving mark the chunk as still flowing (water, lava): ground somebody changed lately.")
        .defaultValue(Blocks.WATER, Blocks.LAVA)
        .build()
    );

    private final Setting<List<Block>> alertBlocks = sgDeep.add(new BlockListSetting.Builder()
        .name("alert-blocks")
        .description("Updates of these blocks arriving signal stash activity: said in chat, and the chunk marked as still flowing.")
        .build()
    );

    private final Setting<Boolean> flowAirBelowCheck = sgDeep.add(new BoolSetting.Builder()
        .name("flow-air-below")
        .description("Also mark a chunk as still flowing where flowing lava has air below it.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> checkSusLavaIn1d12 = sgDeep.add(new BoolSetting.Builder()
        .name("check-sus-lava-in-1-12-chunks")
        .description("Look at flowing lava below y 32 in the nether for portal-skip-detector's sus-lava: lava over it, and no spawnable block two above.")
        .defaultValue(true)
        .build()
    );

    private final Setting<List<Block>> rotateableBlocks = sgDeep.add(new BlockListSetting.Builder()
        .name("rotateable-blocks")
        .description("Blocks which can rotate: one lying on its side is a pillar somebody built (sus-pillar).")
        .defaultValue(Blocks.BASALT, Blocks.DEEPSLATE)
        .build()
    );

    private final Setting<List<Block>> mansionBlocks = sgDeep.add(new BlockListSetting.Builder()
        .name("mansionBlocks")
        .description("Blocks which together indicate a mansion: stash-alert passes such a chunk over.")
        .defaultValue(Blocks.DARK_OAK_LOG, Blocks.OAK_PLANKS, Blocks.BIRCH_PLANKS, Blocks.DARK_OAK_PLANKS)
        .build()
    );

    private final Setting<List<Block>> bastionBlocks = sgDeep.add(new BlockListSetting.Builder()
        .name("bastionBlocks")
        .description("Blocks which together indicate a bastion: no pillars are looked for in one, and the edge scan passes them over.")
        .defaultValue(Blocks.POLISHED_BLACKSTONE_BRICKS, Blocks.CRACKED_POLISHED_BLACKSTONE_BRICKS, Blocks.POLISHED_BLACKSTONE_BRICK_WALL,
            Blocks.POLISHED_BLACKSTONE_BRICK_SLAB, Blocks.POLISHED_BLACKSTONE_BUTTON, Blocks.POLISHED_BLACKSTONE_WALL, Blocks.POLISHED_BLACKSTONE,
            Blocks.GILDED_BLACKSTONE, Blocks.BLACKSTONE_STAIRS, Blocks.POLISHED_BLACKSTONE_SLAB, Blocks.POLISHED_BLACKSTONE_STAIRS,
            Blocks.CHISELED_POLISHED_BLACKSTONE, Blocks.POLISHED_BLACKSTONE_BRICK_STAIRS, Blocks.BLACKSTONE_WALL, Blocks.BLACKSTONE,
            Blocks.BLACKSTONE_SLAB, Blocks.POLISHED_BLACKSTONE_PRESSURE_PLATE)
        .build()
    );

    private final Setting<Boolean> alertSusAir32 = sgAir.add(new BoolSetting.Builder()
        .name("alert-sus-air-32")
        .description("Say it and mark the chunk as disturbed when a 1.19 nether chunk has air below y 32 or above air-sus-above.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> susAir1d12DetectTreshold = sgAir.add(new IntSetting.Builder()
        .name("air-threshold-old-terrain")
        .description("More air than this, high up and low down together, is old terrain rather than a disturbance: no mark then.")
        .defaultValue(30)
        .min(0)
        .sliderMax(27)
        .build()
    );

    private final Setting<Integer> susAirAboveY = sgAir.add(new IntSetting.Builder()
        .name("air-sus-above")
        .description("Air above this y counts as suspicious air.")
        .defaultValue(120)
        .sliderRange(0, 256)
        .build()
    );

    private final Setting<Boolean> caveDisturbances = sgAir.add(new BoolSetting.Builder()
        .name("cave-disturbances")
        .description("The old cave disturbance detector: in old nether chunks, a single plain-air block against cave air with no other plain air around it is a block somebody mined inside a cave. One above cave-disturbance-sus-min-y, or two anywhere, mark the chunk -- the disturbance portal-skip-detector's hidden-portal-spot asks for.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> caveDisturbanceSusMinY = sgAir.add(new IntSetting.Builder()
        .name("cave-disturbance-sus-min-y")
        .description("Above this y one cave disturbance is enough to mark the chunk; below it, two are needed.")
        .defaultValue(32)
        .min(0)
        .sliderRange(0, 128)
        .visible(caveDisturbances::get)
        .build()
    );

    private final Setting<List<Block>> edgeFilterBlocks = sgEdge.add(new BlockListSetting.Builder()
        .name("edge-filter-blocks")
        .description("Blocks the nether edge scan treats as air.")
        .defaultValue(Blocks.POLISHED_BLACKSTONE, Blocks.POLISHED_BLACKSTONE_SLAB, Blocks.POLISHED_BLACKSTONE_WALL, Blocks.POLISHED_BLACKSTONE_BRICKS,
            Blocks.POLISHED_BLACKSTONE_STAIRS, Blocks.POLISHED_BLACKSTONE_BUTTON, Blocks.POLISHED_BLACKSTONE_BRICK_SLAB, Blocks.POLISHED_BLACKSTONE_BRICK_WALL,
            Blocks.POLISHED_BLACKSTONE_BRICK_STAIRS, Blocks.CHISELED_POLISHED_BLACKSTONE, Blocks.CRACKED_POLISHED_BLACKSTONE_BRICKS, Blocks.GILDED_BLACKSTONE,
            Blocks.POLISHED_BLACKSTONE_PRESSURE_PLATE, Blocks.BLACKSTONE_STAIRS, Blocks.BLACKSTONE_SLAB, Blocks.BLACKSTONE_WALL)
        .build()
    );

    private final Setting<List<Block>> owFilterBlocks = sgEdge.add(new BlockListSetting.Builder()
        .name("overworld-filter-blocks-inverted")
        .description("The blocks the overworld edge scan compares: an edge counts where one of these differs across it.")
        .build()
    );

    private final Setting<Integer> edgeLowerY = sgEdge.add(new IntSetting.Builder()
        .name("edge-lower-y")
        .description("The y the overworld edge scan starts at.")
        .defaultValue(10)
        .min(0)
        .sliderMax(320)
        .build()
    );

    private final Setting<Integer> edgeUpperY = sgEdge.add(new IntSetting.Builder()
        .name("edge-upper-y")
        .description("The y the overworld edge scan ends at.")
        .defaultValue(120)
        .min(0)
        .sliderMax(320)
        .build()
    );

    private final Setting<Boolean> advancedEdgeAnalysis = sgEdge.add(new BoolSetting.Builder()
        .name("advancedEdgeAnalysis")
        .description("In the nether, look for the largest connected stretch of air meeting solid across an edge instead of counting differing blocks. Phase trails are only predicted on from what this finds.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> largestEdgeAreaSizeThresh = sgEdge.add(new IntSetting.Builder()
        .name("largestEdgeAreaSizeThresh")
        .description("How many connected blocks that stretch needs to make the edge a phase trail.")
        .defaultValue(120)
        .min(0)
        .sliderMax(320)
        .visible(advancedEdgeAnalysis::get)
        .build()
    );

    private final Setting<Integer> phaseChunkCutoff = sgEdge.add(new IntSetting.Builder()
        .name("phase-chunk-cutoff")
        .description("How many differing blocks across a chunk's edges, added up over its first two edge scans, make it a phase trail.")
        .defaultValue(1500)
        .min(0)
        .sliderMax(10000)
        .build()
    );

    private final Setting<Integer> phasePredictionReach = sgEdge.add(new IntSetting.Builder()
        .name("phase-prediction-reach")
        .description("How far past the ends of a phase trail, in chunks, it is predicted to go on at most. 0: not at all.")
        .defaultValue(20)
        .min(0)
        .sliderMax(100)
        .visible(advancedEdgeAnalysis::get)
        .build()
    );

    private final Setting<Double> phasePredictionReachRatio = sgEdge.add(new DoubleSetting.Builder()
        .name("phase-prediction-reach-ratio")
        .description("And at most this share of how long the trail is as far as it has been seen: a short stretch says little about where it goes.")
        .defaultValue(0.5)
        .min(0)
        .sliderMax(3)
        .visible(advancedEdgeAnalysis::get)
        .build()
    );

    private final Setting<Integer> phasePredictionMaxGapFill = sgEdge.add(new IntSetting.Builder()
        .name("phase-prediction-max-gap-fill")
        .description("How wide a gap between two found chunks of a phase trail, in chunks, the prediction closes. 0: none.")
        .defaultValue(64)
        .min(0)
        .sliderMax(200)
        .visible(advancedEdgeAnalysis::get)
        .build()
    );

    private final Setting<Integer> phasePredictionSourceRadius = sgEdge.add(new IntSetting.Builder()
        .name("phase-prediction-source-radius")
        .description("How far round a chunk just found, in chunks, the others are looked for that make a trail with it.")
        .defaultValue(140)
        .min(10)
        .sliderMax(200)
        .visible(advancedEdgeAnalysis::get)
        .build()
    );

    private final Setting<Boolean> renderEdgeCandidates = sgEdge.add(new BoolSetting.Builder()
        .name("edge-candidates")
        .description("Draw, in the world, the stretch of blocks that made an edge a phase trail.")
        .defaultValue(false)
        .visible(advancedEdgeAnalysis::get)
        .build()
    );

    private final Setting<SettingColor> edgeCandidateColor = sgEdge.add(new ColorSetting.Builder()
        .name("edge-candidate-color")
        .description("The colour of that stretch.")
        .defaultValue(new SettingColor(255, 255, 255, 60))
        .visible(() -> advancedEdgeAnalysis.get() && renderEdgeCandidates.get())
        .build()
    );

    //every goal chunk the analysis writes down is routine; the deep pass's findings are not
    private final ChatLog chat = ChatLog.both(this);

    private ChunkDataManager chunkData;

    private ChunkDataManager chunkData() {
        if (chunkData == null) chunkData = Modules.get().get(ChunkDataManager.class);
        return chunkData;
    }

    public ChunkAnalysis() {
        super(HighwayScanAddon.CATEGORY, "chunk-analysis", "Analyses incoming chunks: old or new, and how old the terrain is.");
    }

    //--- the queue --------------------------------------------------------------------------------------

    private ArrayList<ChunkPos> toProcess = new ArrayList<>();

    //the world the queued chunks were loaded in -- see forgetOtherWorlds()
    private WeakReference<ClientWorld> queueWorld = new WeakReference<>(null);

    /** Empties the queue once the world has changed under it: a join, a respawn, a portal. */
    private void forgetOtherWorlds() {
        if (queueWorld.get() != mc.world) {
            toProcess.clear();
            pendingCaveScans.clear();
            edgeCandidates.clear();
            queueWorld = new WeakReference<>(mc.world);
        }
    }

    //the column every scan walks: the nether's playable column, bedrock floor to roof
    private static final int SCAN_FLOOR = 0;
    private static final int SCAN_CEILING = 127;

    //Normally every chunk that arrived since the last tick is analysed in that tick. A backlog
    //bigger than this -- the whole view distance at once after a join -- is worked through a share
    //of the time at a time instead, so one tick does not hold everything else up.
    private static final int ANALYSIS_BURST_CHUNKS = 64;

    //share of the time since the last tick a backlog may take, rising to the max once it has lasted
    private static final double ANALYSIS_TIME_SHARE = 0.2;
    private static final double ANALYSIS_MAX_TIME_SHARE = 0.8;
    private static final long ANALYSIS_ESCALATE_AFTER_NANOS = 1_000_000_000L;
    private static final long ANALYSIS_ESCALATE_OVER_NANOS = 2_000_000_000L;
    private static final long ANALYSIS_MAX_INTERVAL_NANOS = 5_000_000_000L;

    private long lastAnalysisNanos = 0;
    private long backlogSinceNanos = 0;

    private static final long DROP_REPORT_INTERVAL_NANOS = 60_000_000_000L;
    private int droppedChunks = 0;
    private long lastDropReportNanos = 0;

    private double analysisTimeShare(long now) {
        if (backlogSinceNanos == 0 || !ChunkLoading.playerPlaced()) return ANALYSIS_TIME_SHARE;

        double ramp = (now - backlogSinceNanos - ANALYSIS_ESCALATE_AFTER_NANOS) / (double) ANALYSIS_ESCALATE_OVER_NANOS;
        return ANALYSIS_TIME_SHARE + (ANALYSIS_MAX_TIME_SHARE - ANALYSIS_TIME_SHARE) * Math.max(0.0, Math.min(1.0, ramp));
    }

    @Override
    public void onActivate() {
        lastAnalysisNanos = 0;
        backlogSinceNanos = 0;
    }

    //--- old chunk or new chunk: the packet palette (after Trouserstreak's NewChunks) ---------------

    private final IntSet presentStateIds = new IntOpenHashSet();

    private boolean isNewChunk(Chunk chunk) {
        ChunkSection[] sections = chunk.getSectionArray();
        if (sections.length == 0) return false;

        Palette<BlockState> firstPalette = sections[0].getBlockStateContainer().data.palette();
        if (isNotArrayOrBiMapPalette(firstPalette)) return false;

        if (firstPalette instanceof ArrayPalette<BlockState>) {
            return firstPalette.get(0).getBlock() == Blocks.AIR;
        }

        //a few sections are enough in most cases; checking every block state is relatively expensive
        for (int i = 0; i < Math.min(sections.length, 3); i++) {
            PalettedContainer.Data<BlockState> data = sections[i].getBlockStateContainer().data;
            if (isNotArrayOrBiMapPalette(data.palette())) continue;
            if (hasExtraPaletteEntries(data)) return true;
        }

        return false;
    }

    private static boolean isNotArrayOrBiMapPalette(Palette<?> palette) {
        return palette.getSize() <= 0 || !(palette instanceof ArrayPalette || palette instanceof BiMapPalette);
    }

    private synchronized boolean hasExtraPaletteEntries(PalettedContainer.Data<BlockState> data) {
        presentStateIds.clear();
        PaletteStorage storage = data.storage();
        storage.forEach(presentStateIds::add);
        return data.palette().getSize() > presentStateIds.size();
    }

    //--- chunks arriving ---------------------------------------------------------------------------------

    @EventHandler
    private void onChunkData(ChunkDataEvent event) {
        if (mc.world == null || mc.player == null) return;

        ChunkPos chunkPos = event.chunk().getPos();
        Dimension dimension = PlayerUtils.getDimension();

        if (dimension == Dimension.Overworld) chunkData().markSeenInOverworld(chunkPos);

        if (dimension == Dimension.Overworld || dimension == Dimension.Nether) {
            try {
                boolean seen = chunkData().seen(chunkPos);

                if (!isNewChunk(event.chunk())) {
                    //before putOldChunk: the check reads the neighbours' values and this chunk must
                    //not be among them yet
                    if (!seen) {
                        checkRecentChunk(chunkPos);
                        AreaAnalysis area = AreaAnalysis.get();
                        if (area != null) area.checkRecentChunk(chunkPos);
                    }
                    chunkData().putOldChunk(chunkPos, 1);
                } else {
                    chunkData().putOldChunk(chunkPos, 0);
                }
            } catch (Exception e) {
                //a chunk whose palette could not be read is left without a verdict
            }
        }

        forgetOtherWorlds();
        toProcess.add(chunkPos);
    }

    private boolean borderingUnseen(ChunkPos chunkPos) {
        return !chunkData().seen(new ChunkPos(chunkPos.x, chunkPos.z - 1))
            || !chunkData().seen(new ChunkPos(chunkPos.x + 1, chunkPos.z))
            || !chunkData().seen(new ChunkPos(chunkPos.x, chunkPos.z + 1))
            || !chunkData().seen(new ChunkPos(chunkPos.x - 1, chunkPos.z));
    }

    /**
     * An old chunk seen for the first time: a recent goal where it reaches the edge of what is
     * loaded with no freshly generated chunk beside it -- the trail going on into ground not seen.
     * The value stored is how far round from the account's heading the chunk lies.
     */
    private void checkRecentChunk(ChunkPos chunkPos) {
        boolean borderingNew = false;

        for (int dx = -1; dx <= 1 && !borderingNew; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (chunkData().getOldChunk(new ChunkPos(chunkPos.x + dx, chunkPos.z + dz)) == 0) {
                    borderingNew = true;
                    break;
                }
            }
        }

        if (!filterSingleRecentGoals.get() || (borderingUnseen(chunkPos) && !borderingNew)) {
            chunkData().putRecentGoal(chunkPos, goalOffset(chunkPos));

            chat.debug("[ChunkAnalysis] recent goal at " + chunkPos);
        }
    }

    //how far round from the account's heading a chunk lies, in degrees
    private double headingOffset(ChunkPos chunkPos) {
        double yaw = MathHelper.wrapDegrees(mc.player.getYaw());
        double towards = TrailGoals.yawTowards(chunkPos.getCenterX() - mc.player.getX(), chunkPos.getCenterZ() - mc.player.getZ());
        return Math.abs(TrailGoals.angleDiff(yaw, towards));
    }

    //the offset as the goal maps keep it: whole degrees, never 0, which the maps read as "no goal"
    private int goalOffset(ChunkPos chunkPos) {
        return Math.max(1, (int) Math.round(headingOffset(chunkPos)));
    }

    //--- the terrain age ---------------------------------------------------------------------------------

    private final BlockPos.Mutable blockPos = new BlockPos.Mutable();

    private void analyzeChunk(ChunkPos chunkPos) {
        WorldChunk chunk = mc.world.getChunk(chunkPos.x, chunkPos.z);

        //a stand-in for a chunk that is not there reads as solid air -- as ancient, that is
        if (chunk.isEmpty()) return;

        boolean seen = chunkData().seen(chunkPos);

        List<Block> oldBlocks = oldTerrainBlocks.get();
        List<Block> newBlocks = newTerrainBlocks.get();

        int terrainAge = 0;

        scan:
        for (int x = chunkPos.getStartX(); x <= chunkPos.getEndX(); x++) {
            for (int z = chunkPos.getStartZ(); z <= chunkPos.getEndZ(); z++) {
                for (int y = SCAN_CEILING; y >= SCAN_FLOOR; y--) {
                    blockPos.set(x, y, z);
                    Block block = chunk.getBlockState(blockPos).getBlock();

                    if (newBlocks.contains(block)) {
                        terrainAge = 2;
                        break scan;     //new terrain: nothing in the rest of the chunk can say otherwise
                    } else if (terrainAge < 1 && oldBlocks.contains(block)) {
                        terrainAge = 1;
                    }
                }
            }
        }

        chunkData().putTerrainAge(chunkPos, terrainAge);

        if (!seen) {
            if (terrainAge == 1) {
                chunkData().put1d12Goal(chunkPos, goalOffset(chunkPos));
                chat.debug("[ChunkAnalysis] 1.12 goal at " + chunkPos);
            } else if (terrainAge == 0) {
                chunkData().putAncientGoal(chunkPos, goalOffset(chunkPos));
                chat.debug("[ChunkAnalysis] ancient goal at " + chunkPos);
            }
        }
    }

    /**
     * Sweeps the goals off this chunk and its four neighbours wherever the whole neighbourhood has
     * been seen: a goal is where a trail reaches ground not loaded yet, and once that ground has
     * arrived the goal has done its job.
     */
    private void clearSurroundingGoals(ChunkPos chunkPos) {
        ChunkPos[] around = {
            chunkPos,
            new ChunkPos(chunkPos.x, chunkPos.z - 1),
            new ChunkPos(chunkPos.x + 1, chunkPos.z),
            new ChunkPos(chunkPos.x, chunkPos.z + 1),
            new ChunkPos(chunkPos.x - 1, chunkPos.z)
        };

        for (ChunkPos p : around) {
            if (borderingUnseen(p)) continue;

            chunkData().removeGoalRecent(p);
            chunkData().removeGoal1d12(p);
            chunkData().removeGoalAncient(p);
        }
    }

    //--- the tick ------------------------------------------------------------------------------------------

    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        if (mc.world == null || mc.player == null) return;

        forgetOtherWorlds();
        ArrayList<ChunkPos> pending = toProcess;
        toProcess = new ArrayList<>();

        long now = System.nanoTime();
        long sinceLast = lastAnalysisNanos == 0 ? 50_000_000L : Math.min(now - lastAnalysisNanos, ANALYSIS_MAX_INTERVAL_NANOS);
        lastAnalysisNanos = now;

        boolean budgeted = pending.size() > ANALYSIS_BURST_CHUNKS;

        if (!budgeted) {
            backlogSinceNanos = 0;
        } else if (backlogSinceNanos == 0) {
            backlogSinceNanos = now;
        }

        long deadline = now + (long) (sinceLast * analysisTimeShare(now));

        ArrayList<ChunkPos> processed = new ArrayList<>();
        int next = 0;
        boolean deep = deepAnalysis();
        boolean edges = edgeScan();

        while (next < pending.size()) {
            if (budgeted && !processed.isEmpty() && System.nanoTime() > deadline) break;

            ChunkPos pos = pending.get(next++);

            //a chunk that unloaded while it waited would read as solid air; it is queued again when it loads again
            if (!mc.world.getChunkManager().isChunkLoaded(pos.x, pos.z)) {
                droppedChunks++;
                continue;
            }

            analyzeChunk(pos);
            if (deep) deepAnalyze(pos);
            if (edges) searchEdges(pos);
            processed.add(pos);
        }

        //what did not fit waits at the front of the queue
        if (next < pending.size()) {
            ArrayList<ChunkPos> rest = new ArrayList<>(pending.subList(next, pending.size()));
            rest.addAll(toProcess);
            toProcess = rest;
        }

        if (droppedChunks > 0 && (lastDropReportNanos == 0 || now - lastDropReportNanos >= DROP_REPORT_INTERVAL_NANOS)) {
            HighwayScanAddon.LOG.warn("ChunkAnalysis: {} chunks unloaded before they could be analysed, {} still queued", droppedChunks, toProcess.size());
            droppedChunks = 0;
            lastDropReportNanos = now;
        }

        for (ChunkPos pos : processed) clearSurroundingGoals(pos);

        if (deep) retryPendingCaveScans();

        //where the account has been, a phase trail is done with. Every tick: a region read from disk in
        //the meantime brings its goals back
        if (ChunkLoading.playerPlaced()) {
            chunkData().sweepPhaseGoals(mc.player.getChunkPos(), PHASE_GOAL_REMOVAL_DISTANCE, edges && predictsPhaseTrails());
        }

        //the area scans read what the analysis above has just written, in an order of their own
        AreaAnalysis area = AreaAnalysis.get();
        if (area != null && area.isActive()) area.tick(mc.player.getChunkPos());

        //and the checkout spots the account has now seen, whether or not the scans run
        if (area != null) area.markReachedCheckouts(mc.player.getChunkPos());
    }

    //=== the deep pass ========================================================================================

    /** Whether any module that reads the deep pass is on. */
    private boolean deepAnalysis() {
        return active(PortalSkipDetector.class) || active(AreaAnalysis.class) || active(TrailFinder.class) || active(StashAlert.class);
    }

    /** Whether the edge scan for phase trails runs: for trail-finder, and for a trail-follower following them. */
    private boolean edgeScan() {
        if (active(TrailFinder.class)) return true;
        TrailFollower follower = TrailFollower.get();
        return follower != null && follower.isActive() && follower.currentMode() == TrailFollower.FollowMode.Phase;
    }

    private static boolean active(Class<? extends Module> type) {
        Module module = Modules.get().get(type);
        return module != null && module.isActive();
    }

    private boolean neighbourChunksLoaded(ChunkPos chunkPos) {
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                if (!mc.world.getChunkManager().isChunkLoaded(chunkPos.x + x, chunkPos.z + z)) return false;
            }
        }
        return true;
    }

    private final BlockPos.Mutable deepPos = new BlockPos.Mutable();

    /**
     * The readings the alert modules and the area scans work from, one column at a time from the
     * nether roof down: portals, the least gap between two spawnable blocks in any column (spawnless
     * areas), pillars lying on their side, flowing lava low down, suspicious air, the
     * blocks portal-skip-detector watches for, mansions and bastions.
     */
    private void deepAnalyze(ChunkPos chunkPos) {
        WorldChunk chunk = mc.world.getChunk(chunkPos.x, chunkPos.z);
        if (chunk.isEmpty()) return;

        ChunkDataManager chunkData = chunkData();
        PortalSkipDetector detector = PortalSkipDetector.get();
        TrailFinder finder = TrailFinder.get();
        boolean nether = PlayerUtils.getDimension() == Dimension.Nether;
        boolean surroundingLoaded = neighbourChunksLoaded(chunkPos);
        boolean oldChunk = chunkData.getOldChunk(chunkPos) == 1;
        int terrainAge = chunkData.getTerrainAge(chunkPos);
        int columnHeight = SCAN_CEILING - SCAN_FLOOR + 1;

        int maxSpawnable = 0;
        int minSpawnlessStretchInChunk = columnHeight;
        List<BlockPos> lavaBelow32 = new ArrayList<>();
        boolean hasAirBelow32 = false;
        boolean hasAirAboveY = false;
        int susAirCounter = 0;
        boolean portalFound = false;
        boolean susBlockFound = false;
        int susPillars = 0;

        //an unconfigured marker list is empty, and would otherwise "detect" its structure everywhere
        List<Block> mansionLeft = new ArrayList<>(mansionBlocks.get());
        boolean mansionConfigured = !mansionLeft.isEmpty();
        List<Block> bastionLeft = new ArrayList<>(bastionBlocks.get());
        boolean bastionConfigured = !bastionLeft.isEmpty();

        boolean watchSusBlocks = detector.enabled(PortalSkipDetector.Indicator.SusBlocks);
        boolean watchPillars = !filterSusInNewchunks.get() || oldChunk;

        for (int x = chunkPos.getStartX(); x <= chunkPos.getEndX(); x++) {
            for (int z = chunkPos.getStartZ(); z <= chunkPos.getEndZ(); z++) {
                int spawnAirHeight = 0;
                //the gap is measured between two spawnable blocks; a column with fewer than two has
                //none and counts as spawnless over its whole height
                int longestStretch = 0;
                int stretch = 0;
                boolean sawSpawnable = false;

                for (int y = SCAN_CEILING; y >= SCAN_FLOOR; y--) {
                    deepPos.set(x, y, z);
                    BlockState state = chunk.getBlockState(deepPos);
                    Block block = state.getBlock();

                    if (block == Blocks.NETHER_PORTAL) portalFound = true;

                    if (mansionConfigured) mansionLeft.remove(block);
                    if (bastionConfigured) bastionLeft.remove(block);

                    //a pillar lying on its side
                    if (watchPillars && rotateableBlocks.get().contains(block) && state.contains(PillarBlock.AXIS)
                        && state.get(PillarBlock.AXIS) != Direction.Axis.Y) {
                        susPillars++;
                    }

                    //spawnable: a spawnable block with two blocks of room above it
                    if (spawnableBlocks.get().contains(block)) {
                        if (spawnAirHeight > 1) {
                            maxSpawnable = Math.max(y + 1, maxSpawnable);
                            if (sawSpawnable) longestStretch = Math.max(stretch, longestStretch);
                            sawSpawnable = true;
                            stretch = 0;
                        } else {
                            stretch++;
                        }
                        spawnAirHeight = 0;
                    } else if (block == Blocks.AIR || nonSpawnPreventingBlocks.get().contains(block)) {
                        spawnAirHeight++;
                        stretch++;
                    } else {
                        spawnAirHeight = 0;
                        stretch++;
                    }

                    if (state.getFluidState().getFluid() == Fluids.FLOWING_LAVA) {
                        if (nether && y < 32) lavaBelow32.add(new BlockPos(x, y, z));
                        if (flowAirBelowCheck.get() && y > SCAN_FLOOR && chunk.getBlockState(deepPos.down()).getBlock() == Blocks.AIR) {
                            chunkData.putUnfinishedChunk(chunkPos, 1);
                        }
                    }

                    if (nether && block == Blocks.AIR) {
                        if (y < 32) {
                            hasAirBelow32 = true;
                            susAirCounter++;
                        }
                        if (y > susAirAboveY.get()) {
                            hasAirAboveY = true;
                            susAirCounter++;
                        }
                    }

                    if (watchSusBlocks && detector.suspiciousBlocks.get().contains(block)) susBlockFound = true;
                }

                if (!sawSpawnable || longestStretch == 0) longestStretch = columnHeight;
                minSpawnlessStretchInChunk = Math.min(minSpawnlessStretchInChunk, longestStretch);
            }
        }

        //--- what the chunk came to ------------------------------------------------------------------------

        if (portalFound) {
            chunkData.putPortal(chunkPos, 1);
            if (filterPortalSusSpots.get()) ruleOutCheckouts(chunkPos, false);
            if (pingPortals.get()) Reactions.chime();
            finder.pingOrDc(TrailFinder.Indicator.Portal, "Portal found", chunkPos);
            if (PlayerUtils.getDimension() == Dimension.Overworld) finder.checkUnlinkedPortal(chunkPos);
        }

        if (susBlockFound) detector.pingOrDc(PortalSkipDetector.Indicator.SusBlocks, "Log off block found", chunkPos);

        if (mansionConfigured && mansionLeft.isEmpty()) {
            chat.important("[ChunkAnalysis] mansion detected at " + chunkPos);
            chunkData.putHasStructure(chunkPos);
        }

        //pillars lie on their side in bastions by design
        boolean hasBastion = bastionConfigured && bastionLeft.isEmpty();
        if (!hasBastion && susPillars > 0) detector.pingOrDc(PortalSkipDetector.Indicator.SusPillar, "Found sus pillar", chunkPos);

        //no spawnable block anywhere in the chunk: the whole column is the gap
        if (maxSpawnable == 0) minSpawnlessStretchInChunk = columnHeight;
        chunkData.putLeastSpawnlessStretch(chunkPos, minSpawnlessStretchInChunk);

        if (!filterSusInNewchunks.get() || oldChunk) {
            //flowing lava low down with lava over it and nowhere to spawn two above: lava somebody poured
            if (!lavaBelow32.isEmpty() && checkSusLavaIn1d12.get() && detector.enabled(PortalSkipDetector.Indicator.SusLava)) {
                for (BlockPos lava : lavaBelow32) {
                    if (mc.world.getBlockState(lava.up()).getFluidState().getFluid() == Fluids.LAVA
                        && !spawnableBlocks.get().contains(mc.world.getBlockState(lava.up(2)).getBlock())) {
                        detector.pingOrDc(PortalSkipDetector.Indicator.SusLava, "Found sus lava", new ChunkPos(lava));
                        break;
                    }
                }
            }

            //air where 1.19 nether has none -- unless there is so much of it that it is old ground
            if (terrainAge == 2 && susAirCounter <= susAir1d12DetectTreshold.get() && alertSusAir32.get()) {
                if (hasAirBelow32) {
                    chat.important("[ChunkAnalysis] sus air below y 32 at " + chunkPos);
                    chunkData.putMark(ChunkDataManager.Mark.SusAirLow, chunkPos, 1);
                }
                if (hasAirAboveY) {
                    chat.important("[ChunkAnalysis] sus air above y " + susAirAboveY.get() + " at " + chunkPos);
                    chunkData.putMark(ChunkDataManager.Mark.SusAirHigh, chunkPos, 1);
                }
            }
        }

        //the cave disturbances read a block beyond the chunk on every side: with the 3x3 loaded, or later
        if (nether && oldChunk && caveDisturbances.get()) {
            if (surroundingLoaded) {
                scanCaveDisturbances(chunkPos);
            } else {
                pendingCaveScans.add(chunkPos);
            }
        }
    }

    //how far round a chunk the checkout spots are ruled out
    private static final int CHECKOUT_RULE_OUT_RADIUS = 2;

    /** The checkout spots within two chunks of this one taken off; the chunk itself too unless exceptCenter. */
    private void ruleOutCheckouts(ChunkPos center, boolean exceptCenter) {
        ChunkDataManager chunkData = chunkData();
        for (int x = -CHECKOUT_RULE_OUT_RADIUS; x <= CHECKOUT_RULE_OUT_RADIUS; x++) {
            for (int z = -CHECKOUT_RULE_OUT_RADIUS; z <= CHECKOUT_RULE_OUT_RADIUS; z++) {
                if (exceptCenter && x == 0 && z == 0) continue;
                ChunkPos pos = new ChunkPos(center.x + x, center.z + z);
                if (chunkData.getCheckoutCandidate(pos) == 1) chunkData.putCheckoutCandidate(pos, -1);
            }
        }
    }

    //--- cave disturbances ------------------------------------------------------------------------------------

    //old nether chunks whose cave scan waits for the chunks around them
    private final Set<ChunkPos> pendingCaveScans = new HashSet<>();
    //how many waiting chunks are looked at again in one tick
    private static final int CAVE_SCANS_PER_TICK = 4;

    private final BlockPos.Mutable cavePos = new BlockPos.Mutable();

    private CaveDisturbances.Kind caveKind(int x, int y, int z) {
        Block block = mc.world.getBlockState(cavePos.set(x, y, z)).getBlock();
        if (block == Blocks.AIR) return CaveDisturbances.Kind.AIR;
        if (block == Blocks.CAVE_AIR) return CaveDisturbances.Kind.CAVE_AIR;
        return CaveDisturbances.Kind.OTHER;
    }

    private void scanCaveDisturbances(ChunkPos chunkPos) {
        List<CaveDisturbances.Spot> spots = CaveDisturbances.find(chunkPos.getStartX(), chunkPos.getStartZ(), SCAN_FLOOR, SCAN_CEILING, this::caveKind);
        boolean marks = CaveDisturbances.marksChunk(spots, caveDisturbanceSusMinY.get());

        chunkData().putCaveDisturbances(chunkPos, marks ? spots.size() : 0);

        if (marks) {
            CaveDisturbances.Spot first = spots.get(0);
            chat.important("[ChunkAnalysis] " + spots.size() + " cave disturbance(s) in " + chunkPos + ", first at " + first.x() + " " + first.y() + " " + first.z());
        }
    }

    /** The waiting cave scans whose chunks are all there now; the ones whose own chunk has gone are dropped. */
    private void retryPendingCaveScans() {
        if (pendingCaveScans.isEmpty()) return;
        if (PlayerUtils.getDimension() != Dimension.Nether || !caveDisturbances.get()) {
            pendingCaveScans.clear();
            return;
        }

        int left = CAVE_SCANS_PER_TICK;
        var it = pendingCaveScans.iterator();
        while (it.hasNext() && left > 0) {
            ChunkPos pos = it.next();
            if (!mc.world.getChunkManager().isChunkLoaded(pos.x, pos.z)) {
                it.remove();
            } else if (neighbourChunksLoaded(pos)) {
                it.remove();
                scanCaveDisturbances(pos);
                left--;
            }
        }
    }

    //--- the edge scan: phase trails --------------------------------------------------------------------------

    //what each chunk's edges have added up to over its first two scans, and how often it was scanned;
    //this session only
    private final Map<ChunkPos, Integer> edgeIndicators = new ConcurrentHashMap<>();

    /** What each chunk's edges have added up to, this session: the chunk radar's edge layer. */
    public Map<ChunkPos, Integer> edgeIndicators() {
        return java.util.Collections.unmodifiableMap(edgeIndicators);
    }
    private final Map<ChunkPos, Integer> edgeScanCalls = new HashMap<>();
    //how far round a phase chunk 1.12 ground is looked for before it counts: old ground explains it
    private static final int EDGE_CHUNK_FILTER_RADIUS = 1;
    //what the advanced scan writes onto a chunk it finds, past any cutoff
    private static final int EDGE_DEFINITE = 99999;

    private final BlockPos.Mutable edgePos1 = new BlockPos.Mutable();
    private final BlockPos.Mutable edgePos2 = new BlockPos.Mutable();

    private void searchEdges(ChunkPos chunkPos) {
        WorldChunk chunk = mc.world.getChunk(chunkPos.x, chunkPos.z);
        if (chunk.isEmpty()) return;

        for (int[] side : new int[][]{{1, 0}, {-1, 0}, {0, -1}, {0, 1}}) {
            int nx = chunkPos.x + side[0];
            int nz = chunkPos.z + side[1];
            //an unloaded neighbour comes back as the empty chunk at (0,0)
            if (!mc.world.getChunkManager().isChunkLoaded(nx, nz)) continue;

            WorldChunk neighbour = mc.world.getChunk(nx, nz);
            boolean lr = side[0] != 0;
            WorldChunk first = side[0] > 0 || side[1] > 0 ? chunk : neighbour;
            WorldChunk second = first == chunk ? neighbour : chunk;

            addEdgeIndicatorValues(first.getPos(), second.getPos(), scanEdge(first, second, lr));
        }
    }

    private void addEdgeIndicatorValues(ChunkPos chunk1, ChunkPos chunk2, int indicators) {
        for (ChunkPos chunk : new ChunkPos[]{chunk1, chunk2}) {
            int calls = edgeScanCalls.getOrDefault(chunk, 0);
            if (calls >= 2) continue;

            int total = edgeIndicators.getOrDefault(chunk, 0) + indicators;
            edgeIndicators.put(chunk, total);
            edgeScanCalls.put(chunk, calls + 1);

            if (total > phaseChunkCutoff.get() && noOldGroundAround(chunk)) {
                chunkData().putPhaseFound(chunk, false);
                TrailFinder.get().pingOrDc(TrailFinder.Indicator.PhaseTrail, "Phase trail found", chunk);
            }
        }
    }

    private boolean noOldGroundAround(ChunkPos pos) {
        int r = EDGE_CHUNK_FILTER_RADIUS;
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                if (chunkData().getTerrainAge(new ChunkPos(pos.x + x, pos.z + z)) < 2) return false;
            }
        }
        return true;
    }

    private static boolean airLike(Block b) {
        return b == Blocks.AIR || b == Blocks.CAVE_AIR || b == Blocks.LAVA;
    }

    /**
     * How many blocks differ across the edge between two chunks side by side (lr: along x, else
     * along z). In the nether the edge-filter-blocks count as air; with advancedEdgeAnalysis the
     * largest connected stretch where air meets solid across the edge is measured instead. In the
     * overworld only differences involving overworld-filter-blocks-inverted count.
     */
    private int scanEdge(WorldChunk leftOrUp, WorldChunk rightOrDown, boolean lr) {
        int count = 0;
        Set<BlockPos> candidates = new HashSet<>();
        boolean nether = PlayerUtils.getDimension() == Dimension.Nether;
        List<Block> filter = edgeFilterBlocks.get();
        List<Block> owFilter = owFilterBlocks.get();
        List<Block> bastion = bastionBlocks.get();

        int slice1 = lr ? leftOrUp.getPos().getEndX() : leftOrUp.getPos().getEndZ();
        int slice2 = lr ? rightOrDown.getPos().getStartX() : rightOrDown.getPos().getStartZ();
        int alongStart = lr ? leftOrUp.getPos().getStartZ() : leftOrUp.getPos().getStartX();
        int lower = nether ? 14 : edgeLowerY.get();
        int upper = nether ? 120 : edgeUpperY.get();

        for (int along = alongStart; along < alongStart + 16; along++) {
            for (int y = lower; y < upper; y++) {
                if (lr) {
                    edgePos1.set(slice1, y, along);
                    edgePos2.set(slice2, y, along);
                } else {
                    edgePos1.set(along, y, slice1);
                    edgePos2.set(along, y, slice2);
                }

                Block b1 = leftOrUp.getBlockState(edgePos1).getBlock();
                Block b2 = rightOrDown.getBlockState(edgePos2).getBlock();

                if (!nether) {
                    if ((owFilter.contains(b1) || owFilter.contains(b2)) && b1 != b2) count++;
                } else if (advancedEdgeAnalysis.get()) {
                    boolean skip = b1 == Blocks.VOID_AIR || b2 == Blocks.VOID_AIR || bastion.contains(b1) || bastion.contains(b2)
                        || b1 == Blocks.NETHER_BRICKS || b2 == Blocks.NETHER_BRICKS;
                    if (!skip && airLike(b1) != airLike(b2)) candidates.add(edgePos1.toImmutable());
                } else {
                    if (filter.contains(b1)) b1 = Blocks.AIR;
                    if (filter.contains(b2)) b2 = Blocks.AIR;
                    if (b1 != b2) count++;
                }
            }
        }

        List<BlockPos> largest = largestConnectedVolume(candidates);
        if (largest.size() > largestEdgeAreaSizeThresh.get()) {
            //past any cutoff: trail-finder hears of it as the edge is added up
            edgeIndicators.put(leftOrUp.getPos(), EDGE_DEFINITE);
            if (renderEdgeCandidates.get()) keepEdgeCandidates(largest);

            chunkData().putPhaseFound(leftOrUp.getPos(), true);
            predictPhaseTrail(leftOrUp.getPos());
        }

        return count;
    }

    //how near the account, in chunks, a phase goal counts as flown over
    private static final double PHASE_GOAL_REMOVAL_DISTANCE = 6;

    private boolean predictsPhaseTrails() {
        return advancedEdgeAnalysis.get() && PlayerUtils.getDimension() == Dimension.Nether;
    }

    /** Goals where the phase trail through a chunk just found is expected to run -- see PhasePrediction. */
    private void predictPhaseTrail(ChunkPos chunk) {
        Set<ChunkPosSerializable> predicted = PhasePrediction.predict(
            new ChunkPosSerializable(chunk),
            chunkData().definitePhaseNear(chunk, phasePredictionSourceRadius.get()),
            new PhasePrediction.Limits(phasePredictionReach.get(), phasePredictionReachRatio.get(), phasePredictionMaxGapFill.get()),
            p -> chunkData().phaseKnown(p.toChunkPos()));

        if (predicted.isEmpty()) return;
        for (ChunkPosSerializable p : predicted) chunkData().putPhaseGoal(p.toChunkPos());
        chat.debug("[ChunkAnalysis] phase trail at " + chunk + " predicted on over " + predicted.size() + " chunks");
    }

    //the blocks edge-candidates draws, the oldest going once there are too many
    private static final int MAX_EDGE_CANDIDATES = 4096;
    private static final int EDGE_CANDIDATE_DISTANCE = 32 * 16;
    private final Set<BlockPos> edgeCandidates = new LinkedHashSet<>();

    private void keepEdgeCandidates(List<BlockPos> blocks) {
        edgeCandidates.addAll(blocks);
        Iterator<BlockPos> oldest = edgeCandidates.iterator();
        for (int over = edgeCandidates.size() - MAX_EDGE_CANDIDATES; over > 0; over--) {
            oldest.next();
            oldest.remove();
        }
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (!renderEdgeCandidates.get() || mc.player == null) return;
        BlockPos at = mc.player.getBlockPos();
        for (BlockPos pos : edgeCandidates) {
            if (at.isWithinDistance(pos, EDGE_CANDIDATE_DISTANCE)) event.renderer.box(pos, edgeCandidateColor.get(), edgeCandidateColor.get(), ShapeMode.Both, 0);
        }
    }

    //the largest 6-way connected group of positions
    private static List<BlockPos> largestConnectedVolume(Set<BlockPos> positions) {
        Set<BlockPos> visited = new HashSet<>();
        List<BlockPos> largest = List.of();

        for (BlockPos start : positions) {
            if (!visited.add(start)) continue;

            List<BlockPos> group = new ArrayList<>();
            ArrayDeque<BlockPos> queue = new ArrayDeque<>();
            queue.add(start);

            while (!queue.isEmpty()) {
                BlockPos current = queue.poll();
                group.add(current);
                for (Direction dir : Direction.values()) {
                    BlockPos neighbour = current.offset(dir);
                    if (positions.contains(neighbour) && visited.add(neighbour)) queue.add(neighbour);
                }
            }

            if (group.size() > largest.size()) largest = group;
        }

        return largest;
    }

    //--- block updates: ground still flowing -------------------------------------------------------------------

    @EventHandler
    private void onReadPacket(PacketEvent.Receive event) {
        if (mc.world == null || !deepAnalysis()) return;

        if (event.packet instanceof ChunkDeltaUpdateS2CPacket packet) {
            packet.visitUpdates((pos, state) -> blockUpdate(pos, state.getBlock()));
        } else if (event.packet instanceof BlockUpdateS2CPacket packet) {
            blockUpdate(packet.getPos(), packet.getState().getBlock());
        }
    }

    private void blockUpdate(BlockPos pos, Block block) {
        if (newChunkBlocks.get().contains(block)) {
            ChunkPos chunk = new ChunkPos(pos);
            chunkData().putUnfinishedChunk(chunk, 1);
            //ground still settling around them: the checkout spots two chunks round are ruled out
            ruleOutCheckouts(chunk, true);
        }

        if (alertBlocks.get().contains(block)) {
            chunkData().putUnfinishedChunk(new ChunkPos(pos), 1);
            chat.important("[ChunkAnalysis] block update received: " + block.getName().getString() + " at " + pos.toShortString());
        }
    }
}
