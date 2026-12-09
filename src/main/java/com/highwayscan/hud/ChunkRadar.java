package com.highwayscan.hud;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ChunkDataRegion;
import com.highwayscan.data.ChunkPosSerializable;
import com.highwayscan.data.RegionPos;
import com.highwayscan.data.SkipPlanner;
import com.highwayscan.data.SkipRoute;
import com.highwayscan.data.SusLevels;
import com.highwayscan.data.TrailGoals;
import com.highwayscan.modules.HighwayScan;
import com.highwayscan.modules.ChunkAnalysis;
import com.highwayscan.modules.ChunkDataManager;
import com.highwayscan.modules.PortalSkipDetector;
import meteordevelopment.meteorclient.settings.IntSetting;
import com.highwayscan.modules.NetherHighways;
import com.highwayscan.modules.SkipFlight;
import com.highwayscan.modules.TrailFollower;
import com.highwayscan.utils.ChunkLoading;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.hud.Hud;
import meteordevelopment.meteorclient.systems.hud.HudElement;
import meteordevelopment.meteorclient.systems.hud.HudElementInfo;
import meteordevelopment.meteorclient.systems.hud.HudRenderer;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.Dimension;
import net.minecraft.util.math.ChunkPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * A map of the chunks around the account: the terrain age and the old chunks the analysis has
 * written down, the trail goals the hunt follows, the hunt's goal and return spot, the highway
 * network, and the account itself with its travel direction.
 */
public class ChunkRadar extends HudElement {
    public static final HudElementInfo<ChunkRadar> INFO = new HudElementInfo<>(HighwayScanAddon.HUD_GROUP, "chunk-radar", "Shows the chunk data around the account.", ChunkRadar::new);

    private static final int TERRAIN_AGE_ANCIENT = 0;
    private static final int TERRAIN_AGE_1_12 = 1;
    private static final int TERRAIN_AGE_1_19 = 2;

    private static final int OLD_CHUNK = 1;
    private static final int NEW_CHUNK = 0;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgColors = settings.createGroup("Colors");

    //the radar whose colours and layer switches the web map's region pictures are drawn with; one
    //at a time: switched on here, it goes off on every other chunk radar element
    public final Setting<Boolean> mainRadar = sgGeneral.add(new BoolSetting.Builder()
        .name("main-chunk-radar")
        .description("The region pictures the remote foundation uploads for the web map are drawn with this radar's colours and layer switches. One radar at a time: switching it on here switches it off on the others. With none switched on, the first chunk radar on the HUD is used.")
        .defaultValue(false)
        .onChanged(on -> {
            if (!on) return;
            for (HudElement element : Hud.get()) {
                if (element instanceof ChunkRadar other && other != this && other.mainRadar.get()) other.mainRadar.set(false);
            }
        })
        .build()
    );

    private final Setting<SettingColor> backgroundColor = sgGeneral.add(new ColorSetting.Builder()
        .name("background-color")
        .description("Color of the background.")
        .defaultValue(new SettingColor(0, 0, 0, 0))
        .build()
    );

    private final Setting<Double> backgroundScale = sgGeneral.add(new DoubleSetting.Builder()
        .name("background-scale")
        .description("The size of the element.")
        .defaultValue(400.0)
        .min(0.1)
        .sliderRange(1, 1500)
        .build()
    );

    private final Setting<Double> chunkScale = sgGeneral.add(new DoubleSetting.Builder()
        .name("chunk-scale")
        .description("Pixels per chunk.")
        .defaultValue(5.0)
        .min(0.1)
        .sliderRange(1, 10)
        .build()
    );

    private final Setting<Double> dist = sgGeneral.add(new DoubleSetting.Builder()
        .name("render-distance")
        .description("Radius of chunk rendering, in chunks.")
        .defaultValue(320.173)
        .min(1)
        .sliderRange(10, 1500)
        .build()
    );

    private final Setting<Boolean> showTerrain = sgGeneral.add(new BoolSetting.Builder()
        .name("render-terrain-age")
        .description("Shows the terrain age: 1.19+, 1.12 or ancient, from the marker blocks the chunk holds.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderOldChunks = sgGeneral.add(new BoolSetting.Builder()
        .name("render-old-chunks")
        .description("Shows chunks that had been loaded before the account came by.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderNewChunks = sgGeneral.add(new BoolSetting.Builder()
        .name("render-new-chunks")
        .description("Shows chunks that were generated for the account.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderTrailGoals = sgGeneral.add(new BoolSetting.Builder()
        .name("render-trail-goals")
        .description("Shows the trail goals: where the recent, 1.12 and ancient trails reach the edge of what has been seen.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderNetherInOverworld = sgGeneral.add(new BoolSetting.Builder()
        .name("render-nether-in-overworld")
        .description("In the overworld, draws the nether's chunks under the map: every layer switched on, each nether chunk as the eight by eight overworld chunks it stands for, in darker colors. The overworld's own chunks are a little see-through then, so it shows under them.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderHighways = sgGeneral.add(new BoolSetting.Builder()
        .name("render-highways")
        .description("Draws the nether highway network: the cardinals and the diagonals, the ring roads, the diamonds, the 100k grid and the two named roads (see NetherHighways). In the overworld they are drawn on the ground they answer to, eight blocks to the nether block.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderReturnArea = sgGeneral.add(new BoolSetting.Builder()
        .name("render-return-area")
        .description("Shows the hunt's return spot and the area ahead of it an investigated trail must not lead back into.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderGoal = sgGeneral.add(new BoolSetting.Builder()
        .name("render-goal")
        .description("Shows the hunt's current goal.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderTravelDir = sgGeneral.add(new BoolSetting.Builder()
        .name("render-travel-dir")
        .description("Draw a line from the account along the travel direction: trail-follower's while it runs, else highway-scan's.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Double> travelDirLineLength = sgGeneral.add(new DoubleSetting.Builder()
        .name("travel-dir-line-length")
        .description("Length of that line, in pixels.")
        .defaultValue(40)
        .sliderRange(5, 200)
        .build()
    );

    private final Setting<Boolean> showRanges = sgGeneral.add(new BoolSetting.Builder()
        .name("show-ranges")
        .description("Draws the ranges the hunt picks goals by. While highway-scan is on, its HW-investigate-activation-range as a circle round the account and the two edges of the scan-highway-min-angle cone about the travel direction: a trail goal counts inside the circle and outside the cone. Otherwise trail-follower's, as the web map draws them: the follow range (green) and the backtrack range (blue, dashed) as circles, the band an investigation starts from (orange) and, while investigating, max-investigate-range round the return spot (cyan) -- or in Line mode the line it follows (magenta). The ranges are drawn in full, beyond the element's square where they are wider than it; only the line is cut off at its edge.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderFilter = sgGeneral.add(new BoolSetting.Builder()
        .name("render-filter")
        .description("Draws trail-follower's filter while its use-filter is on: a line along each of filter-north, -east, -south and -west, on the chunk edge between the chunks it keeps and the ones it filters out (a chunk counts by its first block), cut off at the element's edge. Trailing bounds are drawn where they have got to.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderPlayer = sgGeneral.add(new BoolSetting.Builder()
        .name("render-player")
        .description("Draws the account as an arrow in the middle.")
        .defaultValue(true)
        .build()
    );

    private final Setting<SettingColor> ancientTerrainColor = sgColors.add(new ColorSetting.Builder()
        .name("ancient-terrain-color")
        .description("Color of terrain older than 1.12.")
        .defaultValue(new SettingColor(118, 35, 2, 168))
        .build()
    );

    private final Setting<SettingColor> oldTerrainColor = sgColors.add(new ColorSetting.Builder()
        .name("old-terrain-color")
        .description("Color of 1.12 terrain.")
        .defaultValue(new SettingColor(0, 174, 255, 204))
        .build()
    );

    private final Setting<SettingColor> newTerrainColor = sgColors.add(new ColorSetting.Builder()
        .name("new-terrain-color")
        .description("Color of 1.19+ terrain.")
        .defaultValue(new SettingColor(0, 38, 204, 182))
        .build()
    );

    private final Setting<SettingColor> oldChunkColor = sgColors.add(new ColorSetting.Builder()
        .name("old-chunk-color")
        .description("Color of chunks that had been loaded before.")
        .defaultValue(new SettingColor(0, 0, 0, 122))
        .build()
    );

    private final Setting<SettingColor> newChunkColor = sgColors.add(new ColorSetting.Builder()
        .name("new-chunk-color")
        .description("Color of chunks generated for the account.")
        .defaultValue(new SettingColor(0, 22, 133, 225))
        .build()
    );

    private final Setting<SettingColor> recentGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("recent-goal-color")
        .description("Color of the recent trail's goals.")
        .defaultValue(new SettingColor(255, 240, 0, 255))
        .build()
    );

    private final Setting<SettingColor> oldGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("1-12-goal-color")
        .description("Color of the 1.12 trail's goals.")
        .defaultValue(new SettingColor(0, 255, 121, 255))
        .build()
    );

    private final Setting<SettingColor> unfollowedGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("unfollowed-1-12-goal-color")
        .description("Color of the unfollowed 1.12 trail's goals: the 1.12 goals on ground nobody had loaded since 1.19.")
        .defaultValue(new SettingColor(0, 190, 255, 255))
        .build()
    );

    private final Setting<SettingColor> ancientGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("ancient-goal-color")
        .description("Color of the ancient trail's goals.")
        .defaultValue(new SettingColor(255, 120, 40, 255))
        .build()
    );

    private final Setting<SettingColor> highwayColor = sgColors.add(new ColorSetting.Builder()
        .name("highway-color")
        .description("Color of the highway lines.")
        .defaultValue(new SettingColor(255, 255, 255, 70))
        .build()
    );

    private final Setting<SettingColor> returnAreaColor = sgColors.add(new ColorSetting.Builder()
        .name("return-area-color")
        .description("Color of the return area.")
        .defaultValue(new SettingColor(214, 150, 4, 23))
        .build()
    );

    private final Setting<SettingColor> returnGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("return-goal-color")
        .description("Color of the return spot.")
        .defaultValue(new SettingColor(250, 124, 125, 255))
        .build()
    );

    private final Setting<SettingColor> goalColor = sgColors.add(new ColorSetting.Builder()
        .name("goal-color")
        .description("Color of the goal.")
        .defaultValue(new SettingColor(56, 212, 73, 255))
        .build()
    );

    private final Setting<SettingColor> travelDirColor = sgColors.add(new ColorSetting.Builder()
        .name("travel-dir-color")
        .description("Color of the travel direction line.")
        .defaultValue(new SettingColor(255, 190, 60, 220))
        .build()
    );

    private final Setting<SettingColor> playerColor = sgColors.add(new ColorSetting.Builder()
        .name("player-color")
        .description("Color of the account's arrow.")
        .defaultValue(new SettingColor(255, 255, 255))
        .build()
    );

    private final Setting<SettingColor> filterColor = sgColors.add(new ColorSetting.Builder()
        .name("filter-color")
        .description("Color of trail-follower's filter bounds (render-filter).")
        .defaultValue(new SettingColor(255, 60, 60, 220))
        .build()
    );

    //--- the deep analysis's layers: what portal-skip-detector, area-analysis, entity-analysis,
    //trail-finder and hiding-spot-finder work from. Nothing to draw unless those run ----------------------

    private final SettingGroup sgAnalysis = settings.createGroup("Analysis");
    private final SettingGroup sgAnalysisColors = settings.createGroup("Analysis colors");
    //the suspicious readings, each a layer and a colour, all off by default
    private final SettingGroup sgOther = settings.createGroup("Other");

    //the gap at which a chunk counts as wholly spawnless, for the suspicion level's stretch
    private static final double TERRAIN_MAX_SPAWNLESS_STRETCH = 60;
    //area-analysis's flow simulation radius
    private static final int FLOW_RADIUS = 6;

    private final Setting<Boolean> renderOnNewChunks = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-on-newchunks")
        .description("Draw the flow-free centres, the counted chunks, still-flowing chunks, floor items, mobs on lava and spawnless areas on chunks generated for the account too; off, only on chunks that were already loaded.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderLeastSpawnlessStretch = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-spawnless-gap")
        .description("Shows the least gap between two spawnable blocks in any column of the chunk, in the nether: the more opaque, the larger; past spawn-gap-threshold in the above-threshold colour.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Double> spawnlessStretchMult = sgAnalysis.add(new DoubleSetting.Builder()
        .name("spawnless-gap-multiplier")
        .description("Make the spawnless gap more visible: its opacity is the gap times this.")
        .defaultValue(1.889706)
        .min(0)
        .sliderMax(20)
        .build()
    );

    private final Setting<Integer> spawnGapThreshold = sgAnalysis.add(new IntSetting.Builder()
        .name("spawn-gap-threshold")
        .description("A gap above this is drawn in the above-threshold colour.")
        .defaultValue(64)
        .sliderMax(128)
        .build()
    );

    private final Setting<Boolean> renderOwnTrail = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-own-trail")
        .description("Marks the ground the account itself has been over: the diamond of chunks within two of every chunk it has moved through, kept in the regions (hiding-spot-finder reads it).")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> renderTrailCenters1d12 = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-trail-centers-1-12")
        .description("Marks the middles of large 1.12 or older areas.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderTrailCenters = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-trail-centers")
        .description("Marks the middles of large loaded areas, in the nether.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderThinTrailCenters = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-thin-trail-centers")
        .description("Marks the middles of thin trails in the nether: chunks with the diamond of thirteen chunks around them old, where a trail center needs the whole 5x5.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderFlowAreaCenters = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-flow-area-centers")
        .description("Marks the middles of large flow-free areas.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderPacketAreaCenters = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-packet-area-centers")
        .description("Marks the middles of large loaded areas.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderMobRadius = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-seen-maxdist")
        .description("Shows the chunks entity-analysis has had within its seen distance: their mobs are counted and spread.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderMobsCons = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-mob-halo")
        .description("Shows the mob counts spread over the chunks round them: more opaque the more there are, then in the three level colours past the three thresholds.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> mobHaloLv1Threshold = sgAnalysis.add(new IntSetting.Builder()
        .name("mob-halo-lv1-thresh")
        .description("Above this the halo is drawn in its first level colour.")
        .defaultValue(67)
        .min(0)
        .sliderMax(128)
        .build()
    );

    private final Setting<Integer> mobHaloLv2Threshold = sgAnalysis.add(new IntSetting.Builder()
        .name("mob-halo-lv2-thresh")
        .description("Above this the halo is drawn in its second level colour.")
        .defaultValue(68)
        .min(0)
        .sliderMax(128)
        .build()
    );

    private final Setting<Integer> mobHaloLv3Threshold = sgAnalysis.add(new IntSetting.Builder()
        .name("mob-halo-lv3-thresh")
        .description("Above this the halo is drawn in its third level colour, on top of the other mob layers.")
        .defaultValue(108)
        .min(0)
        .sliderMax(200)
        .build()
    );

    private final Setting<Integer> mobCountConsMultiplier = sgAnalysis.add(new IntSetting.Builder()
        .name("mob-halo-multiplier")
        .description("Below the first threshold, the halo's opacity is the spread count times this, plus mob-halo-offset.")
        .defaultValue(70)
        .min(0)
        .sliderMax(128)
        .build()
    );

    private final Setting<Integer> mobCountConsOffset = sgAnalysis.add(new IntSetting.Builder()
        .name("mob-halo-offset")
        .description("Added to the halo's opacity below the first threshold.")
        .defaultValue(70)
        .min(0)
        .sliderMax(128)
        .build()
    );

    private final Setting<Boolean> renderMobs = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-mobs")
        .description("Shows the weighed mob count of each chunk: more opaque the more there are.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> mobCutoff = sgAnalysis.add(new IntSetting.Builder()
        .name("mob-cutoff")
        .description("Do not render a mob count at or below this value.")
        .defaultValue(0)
        .min(0)
        .sliderMax(200)
        .build()
    );

    private final Setting<Double> mobMult = sgAnalysis.add(new DoubleSetting.Builder()
        .name("mob-multiplier")
        .description("Make the mob count more visible: its opacity is the count times this.")
        .defaultValue(50.0)
        .min(0)
        .sliderMax(100)
        .build()
    );

    private final Setting<Boolean> renderUnfinished = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-unfinished-chunks")
        .description("Shows chunks with lava or water still flowing.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderSusLvl = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-sus-lvl")
        .description("Shows portal-skip-detector's suspicion level: the chunk's own level, stretched for how spawnless its ground is (terrainMobWeight), plus the weight of the closed rings round it, in six colours by the five thresholds. A chunk in or beside a portal has none.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Double> terrainMobWeight = sgAnalysis.add(new DoubleSetting.Builder()
        .name("terrainMobWeight")
        .description("How much a spawnless chunk's level is stretched: the level is divided by 1 - (gap / 60, at most 0.99) times this. 0 leaves it as it is.")
        .defaultValue(0.0)
        .min(0)
        .sliderMax(1)
        .build()
    );

    private final Setting<Double> extremeSusThreshold = sgAnalysis.add(new DoubleSetting.Builder()
        .name("extremeSusThreshold")
        .description("A chunk over this reads extremely suspicious -- portal-skip-detector's extremely-high-sus-lvl threshold.")
        .defaultValue(250.0)
        .sliderMax(400)
        .build()
    );

    private final Setting<Double> verySusThreshold = sgAnalysis.add(new DoubleSetting.Builder()
        .name("verySusThreshold")
        .description("A chunk over this reads very suspicious.")
        .defaultValue(146.0)
        .sliderMax(200)
        .build()
    );

    private final Setting<Double> mediumSusThreshold = sgAnalysis.add(new DoubleSetting.Builder()
        .name("mediumSusThreshold")
        .description("A chunk over this reads medium suspicious.")
        .defaultValue(68.0)
        .sliderMax(100)
        .build()
    );

    private final Setting<Double> somewhatSusThreshold = sgAnalysis.add(new DoubleSetting.Builder()
        .name("somewhatSusThreshold")
        .description("A chunk over this reads somewhat suspicious; also what a chunk of a ring has to be over for the ring to count here.")
        .defaultValue(2)
        .sliderMax(100)
        .build()
    );

    private final Setting<Double> notSusThreshold = sgAnalysis.add(new DoubleSetting.Builder()
        .name("notSusThreshold")
        .description("A chunk over this reads not suspicious; at or below it, decidedly not.")
        .defaultValue(0.0)
        .sliderMax(100)
        .build()
    );

    private final Setting<Boolean> renderFloorItems = sgAnalysis.add(new BoolSetting.Builder()
        .name("renderFloorItems")
        .description("Shows chunks with items lying on the floor.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderOnLavaEntities = sgAnalysis.add(new BoolSetting.Builder()
        .name("renderOnLavaEntities")
        .description("Shows chunks with mobs seen in or on lava.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderD12AreaCenters = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-1-12-area-centers")
        .description("Shows the middles of large 1.12 areas.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderSpawnlessAreas = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-spawnless-areas")
        .description("Shows spawnless areas: lots of room where a portal could be hidden without spawning many mobs.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderCaveDisturbances = sgOther.add(new BoolSetting.Builder()
        .name("render-cave-disturbances")
        .description("Shows the old nether chunks chunk-analysis's cave scan marked: a single plain-air block in cave air above cave-disturbance-sus-min-y, or two anywhere -- what hidden-portal-spot asks for.")
        .defaultValue(false)
        .build()
    );

    private final Setting<SettingColor> caveDisturbanceColor = sgOther.add(new ColorSetting.Builder()
        .name("cave-disturbance-color")
        .description("Color of chunks with cave disturbances.")
        .defaultValue(new SettingColor(255, 255, 255))
        .visible(renderCaveDisturbances::get)
        .build()
    );

    //one layer per suspicious reading, each with its own colour below
    private final EnumMap<ChunkDataManager.Mark, Setting<Boolean>> renderMarks = new EnumMap<>(ChunkDataManager.Mark.class);
    private final EnumMap<ChunkDataManager.Mark, Setting<SettingColor>> markColors = new EnumMap<>(ChunkDataManager.Mark.class);

    {
        //each layer with its colour right under it
        for (ChunkDataManager.Mark mark : ChunkDataManager.Mark.values()) {
            Setting<Boolean> render = sgOther.add(new BoolSetting.Builder()
                .name("render-" + markName(mark))
                .description("Shows " + markWhat(mark) + ".")
                .defaultValue(false)
                .build());
            renderMarks.put(mark, render);

            markColors.put(mark, sgOther.add(new ColorSetting.Builder()
                .name(markName(mark) + "-color")
                .description("Color of " + markWhat(mark) + ".")
                .defaultValue(markDefaultColor(mark))
                .visible(render::get)
                .build()));
        }
    }

    private static String markName(ChunkDataManager.Mark mark) {
        return switch (mark) {
            case SusAirLow -> "sus-air-low";
            case SusAirHigh -> "sus-air-high";
            case MobCluster -> "mob-clusters";
            case HighStrider -> "high-striders";
            case UnusualEntity -> "unusual-entities";
            case Rocket -> "rockets";
            case ShiftedMinecart -> "shifted-minecarts";
            case StackedMinecarts -> "stacked-minecarts";
        };
    }

    private static String markWhat(ChunkDataManager.Mark mark) {
        return switch (mark) {
            case SusAirLow -> "1.19 nether chunks with air below y 32 (chunk-analysis, alert-sus-air-32)";
            case SusAirHigh -> "1.19 nether chunks with air above air-sus-above (chunk-analysis, alert-sus-air-32)";
            case MobCluster -> "dense mob clusters at flow-free centres in loaded areas (area-analysis, while high-local-mob-density is not Ignore)";
            case HighStrider -> "striders standing in a column of flowing lava (entity-analysis, while high-up-strider is not Ignore)";
            case UnusualEntity -> "entities the nether does not have of itself (entity-analysis)";
            case Rocket -> "other players' firework rockets (entity-analysis, mark-rockets)";
            case ShiftedMinecart -> "chest minecarts pushed off the middle of their block (stash-alert)";
            case StackedMinecarts -> "two or more chest minecarts stacked within a block of each other (stash-alert)";
        };
    }

    private static SettingColor markDefaultColor(ChunkDataManager.Mark mark) {
        return switch (mark) {
            case SusAirLow -> new SettingColor(0, 255, 255, 200);
            case SusAirHigh -> new SettingColor(120, 200, 255, 200);
            case MobCluster -> new SettingColor(255, 60, 60, 220);
            case HighStrider -> new SettingColor(255, 140, 0, 220);
            case UnusualEntity -> new SettingColor(255, 255, 0, 220);
            case Rocket -> new SettingColor(255, 0, 255, 220);
            case ShiftedMinecart -> new SettingColor(190, 130, 70, 230);
            case StackedMinecarts -> new SettingColor(120, 65, 20, 255);
        };
    }

    private final Setting<Boolean> renderPortals = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-portals")
        .description("Shows chunks with a nether portal in them.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderPortaled = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-portaled")
        .description("Shows the portaled chunks: the nine round a chunk with a portal in it. Not where their overworld side has been seen.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderPhaseTrails = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-phase-trails")
        .description("Shows the chunks chunk-analysis's edge scan found a phase trail in, dimmer once flown over.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderPhasePredictions = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-phase-predictions")
        .description("Shows the chunks a phase trail is predicted to run through, until they are flown over.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderCheckoutGoals = sgAnalysis.add(new BoolSetting.Builder()
        .name("renderCheckoutGoals")
        .description("Marks the spots worth checking out that trail-follower's explore-areas goes to: the middles of loaded areas and spawnless trail centres not yet seen.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderCheckoutRoute = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-checkout-route")
        .description("Draws the walk trail-follower has planned over an area to check out: a square on every spot of it (dimmer once seen) and a line through the ones still to reach, in the order they are flown, from the account onwards.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderSeenInOverworld = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-seen-in-overworld")
        .description("Marks the nether chunks whose overworld side has been seen: no suspicious spots or checkout spots any more.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderSkipSpots = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-skip-spots")
        .description("In the overworld, while trail-follower is on a skip mode: what the nether data holds and has not been seen here yet, each nether chunk as the eight by eight chunks it stands for, in the color of its own layer. Very high covers extremely high.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderSkipRoute = sgAnalysis.add(new BoolSetting.Builder()
        .name("render-skip-route")
        .description("Draws the route trail-follower's skip modes are flying: a square on every stop (dimmer once done) and the line flown, from the account through the stops and the turns between them.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderFlowSimulationRadius = sgAnalysis.add(new BoolSetting.Builder()
        .name("renderFlowSimulationRadius")
        .description("Shades the square of area-analysis's flow simulation radius (6 chunks) around the account.")
        .defaultValue(true)
        .build()
    );

    private final Setting<SettingColor> spawnGapColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("spawnless-gap-color")
        .description("Color of the spawn gap.")
        .defaultValue(new SettingColor(5, 0, 173, 255))
        .build()
    );

    private final Setting<SettingColor> spawnGapColor1d12 = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("spawnless-gap-color-1-12")
        .description("Color of the spawn gap in 1.12 chunks.")
        .defaultValue(new SettingColor(1, 150, 21, 255))
        .build()
    );

    private final Setting<SettingColor> spawnlessGapThresholdColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("spawnless-gap-color-above-threshold")
        .description("Color of the spawn gap if large.")
        .defaultValue(new SettingColor(9, 64, 124, 139))
        .build()
    );

    private final Setting<SettingColor> spawnlessGapThresholdColor1d12 = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("spawnless-gap-color-above-threshold-1-12")
        .description("Color of the spawn gap if large in 1.12 terrain.")
        .defaultValue(new SettingColor(103, 213, 147, 255))
        .build()
    );

    private final Setting<SettingColor> ownTrailColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("own-trail-color")
        .description("Color of the ground the account has been over itself.")
        .defaultValue(new SettingColor(255, 255, 255, 45))
        .build()
    );

    private final Setting<SettingColor> trailCenterColor1d12 = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("trail-center-color/1/12")
        .description("Color of 1.12 trail centers.")
        .defaultValue(new SettingColor(0, 197, 65, 255))
        .build()
    );

    private final Setting<SettingColor> trailCenterColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("trail-center-color")
        .description("Color of trail centers.")
        .defaultValue(new SettingColor(115, 114, 73, 50))
        .build()
    );

    private final Setting<SettingColor> thinTrailCenterColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("thin-trail-center-color")
        .description("Color of thin trail centers.")
        .defaultValue(new SettingColor(255, 170, 60, 50))
        .build()
    );

    private final Setting<SettingColor> flowAreaCenterColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("flow-area-center-color")
        .description("Color of large flow-free area centers.")
        .defaultValue(new SettingColor(162, 4, 126, 168))
        .build()
    );

    private final Setting<SettingColor> packetAreaCenterColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("packet-area-center-color")
        .description("Color of large loaded area centers.")
        .defaultValue(new SettingColor(110, 208, 207, 171))
        .build()
    );

    private final Setting<SettingColor> mobRadiusColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("mob-radius-color")
        .description("Color of the chunks entity-analysis has had within its seen distance.")
        .defaultValue(new SettingColor(200, 163, 163, 91))
        .build()
    );

    private final Setting<SettingColor> mobConsColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("mob-halo-color")
        .description("Color of the mob halo.")
        .defaultValue(new SettingColor(255, 255, 255, 0))
        .build()
    );

    private final Setting<SettingColor> mobConsColorLv1 = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("mob-halo-color-lv1")
        .description("Color of the mob halo for many mobs.")
        .defaultValue(new SettingColor(210, 0, 216, 255))
        .build()
    );

    private final Setting<SettingColor> mobConsColorLv2 = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("mob-halo-color-lv2")
        .description("Color of the mob halo for very many mobs.")
        .defaultValue(new SettingColor(141, 15, 247, 160))
        .build()
    );

    private final Setting<SettingColor> mobConsColorLv3 = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("mob-halo-color-lv3")
        .description("Color of the mob halo for extraordinarily many mobs.")
        .defaultValue(new SettingColor(255, 0, 208, 255))
        .build()
    );

    private final Setting<SettingColor> mobColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("mob-color")
        .description("Color of the mob count.")
        .defaultValue(new SettingColor(45, 255, 0, 255))
        .build()
    );

    private final Setting<SettingColor> unfinishedChunkColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("unfinished-chunk-color")
        .description("Color of chunks with lava or water still flowing.")
        .defaultValue(new SettingColor(0, 148, 184, 163))
        .build()
    );

    private final Setting<SettingColor> extremeSusColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("extremeSusColor")
        .description("Color of a chunk over extremeSusThreshold.")
        .defaultValue(new SettingColor(255, 140, 0, 255))
        .build()
    );

    private final Setting<SettingColor> verySusColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("verySusColor")
        .description("Color of a chunk over verySusThreshold.")
        .defaultValue(new SettingColor(255, 0, 229, 255))
        .build()
    );

    private final Setting<SettingColor> mediumSusColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("mediumSusColor")
        .description("Color of a chunk over mediumSusThreshold.")
        .defaultValue(new SettingColor(158, 19, 204, 255))
        .build()
    );

    private final Setting<SettingColor> somewhatSusColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("somewhatSusColor")
        .description("Color of a chunk over somewhatSusThreshold.")
        .defaultValue(new SettingColor(255, 208, 0, 115))
        .build()
    );

    private final Setting<SettingColor> notSusColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("notSusColor")
        .description("Color of a chunk over notSusThreshold.")
        .defaultValue(new SettingColor(131, 87, 44, 115))
        .build()
    );

    private final Setting<SettingColor> decidedlyNotSusColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("decidedlyNotSusColor")
        .description("Color of a chunk at or below notSusThreshold.")
        .defaultValue(new SettingColor(24, 25, 186, 105))
        .build()
    );

    private final Setting<SettingColor> floorItemColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("floor-item-color")
        .description("Color of chunks with items on the floor.")
        .defaultValue(new SettingColor(255, 255, 255, 149))
        .build()
    );

    private final Setting<SettingColor> onLavaEntityColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("onLavaEntityColor")
        .description("Color of chunks with mobs in or on lava.")
        .defaultValue(new SettingColor(255, 255, 255))
        .build()
    );

    private final Setting<SettingColor> d12SusAreaCenterColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("1-12-area-center-color")
        .description("Color of 1.12 area centers.")
        .defaultValue(new SettingColor(244, 0, 0, 213))
        .build()
    );

    private final Setting<SettingColor> spawnlessAreaColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("spawnless-area-color")
        .description("Color of spawnless areas.")
        .defaultValue(new SettingColor(45, 0, 255, 255))
        .build()
    );


    private final Setting<SettingColor> portalColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("portal-color")
        .description("Color of chunks with a portal in them.")
        .defaultValue(new SettingColor(255, 255, 255))
        .build()
    );

    private final Setting<SettingColor> portaledColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("portaled-color")
        .description("Color of the portaled chunks.")
        .defaultValue(new SettingColor(190, 90, 255, 140))
        .build()
    );

    private final Setting<SettingColor> phaseTrailColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("phase-trail-color")
        .description("Color of phase trail chunks.")
        .defaultValue(new SettingColor(59, 228, 0, 200))
        .build()
    );

    private final Setting<SettingColor> phasePredictionColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("phase-prediction-color")
        .description("Color of the chunks a phase trail is predicted to run through.")
        .defaultValue(new SettingColor(0, 200, 170, 120))
        .build()
    );

    private final Setting<SettingColor> checkoutGoalColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("checkoutGoalColor")
        .description("Color of the spots worth checking out.")
        .defaultValue(new SettingColor(110, 208, 207, 171))
        .build()
    );

    private final Setting<SettingColor> checkoutRouteColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("checkout-route-color")
        .description("Color of the spots the planned walk still has to reach, and of the line through them.")
        .defaultValue(new SettingColor(0, 225, 255, 190))
        .build()
    );

    private final Setting<SettingColor> checkoutRouteDoneColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("checkout-route-color-done")
        .description("Color of the spots of the planned walk that have been seen.")
        .defaultValue(new SettingColor(0, 90, 102, 120))
        .build()
    );

    private final Setting<SettingColor> seenInOverworldColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("seen-in-overworld-color")
        .description("Color of the nether chunks seen in the overworld.")
        .defaultValue(new SettingColor(90, 140, 255, 60))
        .build()
    );

    private final Setting<SettingColor> skipRouteColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("skip-route-color")
        .description("Color of the skip route's stops still to come, and of its line.")
        .defaultValue(new SettingColor(255, 80, 220, 190))
        .build()
    );

    private final Setting<SettingColor> skipRouteDoneColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("skip-route-color-done")
        .description("Color of the skip route's stops that are done.")
        .defaultValue(new SettingColor(102, 32, 88, 120))
        .build()
    );

    private final Setting<SettingColor> flowAreaColor = sgAnalysisColors.add(new ColorSetting.Builder()
        .name("flow-area-color")
        .description("Color of the flow simulation radius.")
        .defaultValue(new SettingColor(255, 0, 167, 83))
        .build()
    );

    public ChunkRadar() {
        super(INFO);
    }

    private ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    private HighwayScan hunt() {
        return Modules.get().get(HighwayScan.class);
    }

    //--- the region as this radar draws it, for the web map --------------------------------------------

    /**
     * The radar the web map's pictures are drawn with: the one with main-chunk-radar on, else the
     * first chunk radar on the HUD; null when there is none. The web map is meant to look like the
     * map the player sees, settings and all.
     */
    public static ChunkRadar forWebMap() {
        ChunkRadar first = null;

        for (HudElement element : Hud.get()) {
            if (!(element instanceof ChunkRadar radar)) continue;
            if (radar.mainRadar.get()) return radar;
            if (first == null) first = radar;
        }

        return first;
    }

    /**
     * One region drawn the way render() draws its chunk layers -- terrain age, old and new chunks,
     * with this radar's colours and switches -- as one ARGB colour per chunk, indexed localZ*32 +
     * localX, 0 where nothing is drawn. The same layers run through a Pass whose "screen" is the
     * region's own chunk grid. Safe off the render thread: the maps are concurrent and nothing draws.
     */
    public int[] rasterizeRegion(ChunkDataRegion region) {
        int size = RegionPos.REGION_SIZE;
        double startX = region.regionPos.regX * size * 16.0;
        double startZ = region.regionPos.regZ * size * 16.0;

        //scale 1, origin 0, half 0, centred on the region's corner: quadAt() puts each chunk at its
        //own local coordinates
        Map<ScreenKey, PendingQuad> quads = new LinkedHashMap<>();
        Pass pass = new Pass(quads, 0, 0, 1, startX, startZ, Double.MAX_VALUE, 0, false, false, true);
        emitRegionLayers(pass, region);

        int[] out = new int[size * size];
        for (PendingQuad q : quads.values()) {
            int localX = (int) Math.round(q.x);
            int localZ = (int) Math.round(q.y);
            if (localX < 0 || localX >= size || localZ < 0 || localZ >= size || q.color == null || q.color.a <= 0) continue;

            out[localZ * size + localX] = (clamp(q.color.a) << 24) | (clamp(q.color.r) << 16) | (clamp(q.color.g) << 8) | clamp(q.color.b);
        }

        return out;
    }

    private static int clamp(int channel) {
        return Math.max(0, Math.min(255, channel));
    }

    @Override
    public void render(HudRenderer renderer) {
        //the same square it has always been: 162 "background units" per 132 pixels of scale
        double size = 162 * 0.5 * backgroundScale.get() / 132;
        setSize(size, size);

        double x = this.x, y = this.y;
        renderer.quad(x, y, getWidth(), getHeight(), backgroundColor.get());

        if (mc.player == null || mc.world == null) return;

        ChunkDataManager chunkData = chunkData();
        HighwayScan hunt = hunt();
        if (chunkData == null) return;

        Dimension dim = PlayerUtils.getDimension();
        double scale = chunkScale.get();
        double range = dist.get() * scale;
        double playerX = mc.player.getX();
        double playerZ = mc.player.getZ();
        int half = getWidth() / 2;

        //The nether under the overworld's map: drawn before anything else, and with quads of its own,
        //since an eight times larger one shares its corner with an ordinary chunk's
        boolean overNether = renderNetherInOverworld.get() && dim == Dimension.Overworld;
        if (overNether) {
            loadVisibleNether(chunkData, playerX, playerZ, range);

            Map<ScreenKey, PendingQuad> netherQuads = new LinkedHashMap<>();
            Pass netherPass = new Pass(netherQuads, x, y, scale, playerX, playerZ, range, half, true, false, false);
            for (ChunkDataRegion region : visibleRegions(chunkData, Dimension.Nether, playerX / 8, playerZ / 8, range / 8)) {
                emitRegionLayers(netherPass, region);
            }
            for (PendingQuad q : netherQuads.values()) renderer.quad(q.x, q.y, q.w, q.h, q.color);
        }

        //one quad per screen position, the layers composited into it in order, so a chunk with
        //several layers is one blended quad rather than several overlapping ones
        Map<ScreenKey, PendingQuad> quads = new LinkedHashMap<>();
        Pass pass = new Pass(quads, x, y, scale, playerX, playerZ, range, half, false, overNether, false);

        for (ChunkDataRegion region : visibleRegions(chunkData, dim, playerX, playerZ, range)) {
            emitRegionLayers(pass, region);
        }

        if (hunt != null) emitHuntLayers(pass, hunt);

        if (renderFlowSimulationRadius.get()) {
            ChunkPos at = mc.player.getChunkPos();
            Color col = flowAreaColor.get();
            for (int fx = -FLOW_RADIUS; fx <= FLOW_RADIUS; fx++) {
                for (int fz = -FLOW_RADIUS; fz <= FLOW_RADIUS; fz++) pass.quad(new ChunkPos(at.x + fx, at.z + fz), col);
            }
        }

        //trail-follower's planned walk over an area: its spots as squares here, the line further down
        TrailFollower follower = TrailFollower.get();
        boolean drawRoute = renderCheckoutRoute.get() && follower != null && follower.isActive() && !follower.route.isEmpty();
        if (drawRoute) {
            Color pending = checkoutRouteColor.get();
            Color done = checkoutRouteDoneColor.get();
            for (ChunkPos step : follower.route.plan) pass.quad(step, follower.route.steps.getOrDefault(step, 0) > 0 ? pending : done);
        }

        //the skip modes' spots lie under the chunks: they are ground not seen yet, so there is little over them
        boolean skipping = dim == Dimension.Overworld && follower != null && follower.isActive() && TrailFollower.isSkip(follower.currentMode());
        if (skipping && renderSkipSpots.get()) drawSkipSpots(renderer, chunkData, follower.skip, pass);

        for (PendingQuad q : quads.values()) renderer.quad(q.x, q.y, q.w, q.h, q.color);

        if (skipping && renderSkipRoute.get()) drawSkipRoute(renderer, follower.skip.route, pass);

        //the line through the spots still to reach, from the account, in the order flown
        if (drawRoute) {
            Color col = checkoutRouteColor.get();
            double fromX = playerX;
            double fromZ = playerZ;
            for (ChunkPos step : follower.route.plan) {
                if (follower.route.steps.getOrDefault(step, 0) <= 0) continue;
                lineBetweenWorldPoints(renderer, fromX, fromZ, step.getCenterX(), step.getCenterZ(), x, y, half, scale, playerX, playerZ, col);
                fromX = step.getCenterX();
                fromZ = step.getCenterZ();
            }
        }

        //lines on top of the chunks
        if (renderHighways.get()) {
            Color col = highwayColor.get();
            int toThisDimension = dim == Dimension.Overworld ? 8 : 1;

            for (NetherHighways.Highway highway : NetherHighways.all()) {
                int points = highway.xs.length;
                int segments = highway.closed ? points : points - 1;

                for (int i = 0; i < segments; i++) {
                    int from = i;
                    int to = (i + 1) % points;

                    lineBetweenWorldPoints(renderer,
                        highway.xs[from] * toThisDimension, highway.zs[from] * toThisDimension,
                        highway.xs[to] * toThisDimension, highway.zs[to] * toThisDimension,
                        x, y, half, scale, playerX, playerZ, col);
                }
            }
        }

        if (renderFilter.get() && follower != null && follower.useFilter.get()) {
            drawFilter(renderer, follower.filterBounds(), x, y, half, scale, playerX, playerZ);
        }

        if (showRanges.get()) {
            if (hunt != null && hunt.isActive()) {
                drawInvestigateRange(renderer, hunt, x, y, half, scale, playerX, playerZ);
            } else {
                if (follower != null) drawFollowerRanges(renderer, follower, x, y, half, scale, playerX, playerZ);
            }
        }

        double centerX = x + getWidth() / 2.0;
        double centerY = y + getHeight() / 2.0;

        TrailFollower travelling = TrailFollower.get();
        boolean followerDir = travelling != null && travelling.isActive();
        if (renderTravelDir.get() && (followerDir || hunt != null)) {
            double yaw = followerDir ? travelling.travelYaw() : hunt.travelDirYaw();
            double length = travelDirLineLength.get();

            renderer.line(centerX, centerY,
                centerX - Math.sin(Math.toRadians(yaw)) * length,
                centerY + Math.cos(Math.toRadians(yaw)) * length,
                travelDirColor.get());
        }

        if (renderPlayer.get()) {
            double yaw = mc.player.getYaw();

            double forwardX = centerX - Math.sin(Math.toRadians(yaw)) * 6.2;
            double forwardY = centerY + Math.cos(Math.toRadians(yaw)) * 6.2;
            double backLx = centerX - Math.sin(Math.toRadians(yaw + 135)) * 6.2;
            double backLy = centerY + Math.cos(Math.toRadians(yaw + 135)) * 6.2;
            double backRx = centerX - Math.sin(Math.toRadians(yaw - 135)) * 6.2;
            double backRy = centerY + Math.cos(Math.toRadians(yaw - 135)) * 6.2;

            //the HUD pipeline culls back faces, so both halves of the arrow are wound the same way
            //(the way Meteor's own quads are): centre, then round towards the tip
            renderer.triangle(centerX, centerY, backLx, backLy, forwardX, forwardY, playerColor.get());
            renderer.triangle(centerX, centerY, forwardX, forwardY, backRx, backRy, playerColor.get());
        }
    }

    //--- the skip modes: cells of eight by eight overworld chunks, one to each nether chunk ------------------

    private static void cellQuad(HudRenderer renderer, Pass pass, SkipPlanner.Cell cell, Color color) {
        double worldX = cell.x() * (double) SkipRoute.CELL_BLOCKS;
        double worldZ = cell.z() * (double) SkipRoute.CELL_BLOCKS;
        if (color.a <= 0 || !pass.visible((int) worldX, (int) worldZ)) return;

        double size = SkipRoute.CELL_CHUNKS * pass.scale;
        renderer.quad((worldX - pass.playerX) / 16 * pass.scale + pass.half + pass.originX,
            (worldZ - pass.playerZ) / 16 * pass.scale + pass.half + pass.originY, size, size, color);
    }

    private Color skipSpotColor(SkipFlight.Kind kind) {
        return switch (kind) {
            case VeryHighSus -> verySusColor.get();
            case HighSus -> mediumSusColor.get();
            case NormalSus -> somewhatSusColor.get();
            case Checkout -> checkoutGoalColor.get();
            case Portaled -> portaledColor.get();
            case Area1d12 -> d12SusAreaCenterColor.get();
            case TrailCenter -> trailCenterColor.get();
            case TrailCenter1d12 -> trailCenterColor1d12.get();
            case ThinTrailCenter -> thinTrailCenterColor.get();
        };
    }

    private void drawSkipSpots(HudRenderer renderer, ChunkDataManager chunkData, SkipFlight skip, Pass pass) {
        ConcurrentHashMap<RegionPos, ChunkDataRegion> nether = chunkData.getDimensionRegionList(Dimension.Nether);

        for (SkipFlight.KindCell spot : skip.cells()) {
            SkipPlanner.Cell cell = spot.cell();
            if (!pass.visible(cell.x() * SkipRoute.CELL_BLOCKS, cell.z() * SkipRoute.CELL_BLOCKS)) continue;

            //seen since the plan was made
            ChunkDataRegion region = nether.get(new RegionPos(RegionPos.toRegionCoord(cell.x()), RegionPos.toRegionCoord(cell.z())));
            if (region != null && region.seenInOverworld.containsKey(new ChunkPosSerializable(cell.x(), cell.z()))) continue;

            cellQuad(renderer, pass, cell, skipSpotColor(spot.kind()));
        }
    }

    /** The steps as they are flown: the line starts at the account and goes through every one still to come, turns and stops. */
    private void drawSkipRoute(HudRenderer renderer, SkipRoute route, Pass pass) {
        Color pending = skipRouteColor.get();
        Color done = skipRouteDoneColor.get();
        int next = route.index();

        for (int i = 0; i < route.steps.size(); i++) {
            SkipPlanner.Step step = route.steps.get(i);
            if (step.target()) cellQuad(renderer, pass, step.cell(), i < next ? done : pending);
        }

        double fromX = pass.playerX;
        double fromZ = pass.playerZ;
        for (int i = next; i < route.steps.size(); i++) {
            SkipPlanner.Step step = route.steps.get(i);
            double toX = SkipRoute.centreX(step);
            double toZ = SkipRoute.centreZ(step);
            lineBetweenWorldPoints(renderer, fromX, fromZ, toX, toZ, pass.originX, pass.originY, pass.half, pass.scale, pass.playerX, pass.playerZ, pending);
            fromX = toX;
            fromZ = toZ;
        }
    }

    //the zone a trail goal beside the road is turned for: the activation range as a circle round the
    //account, at that distance in the map's scale, and the two edges of the min-angle cone about the
    //heading as rays from the account -- a goal counts inside the circle and outside the cone. Drawn
    //as the chunks are, without regard to the element's square: a circle wider than it runs outside
    private static final Color INVESTIGATE_RANGE_COLOR = new Color(120, 200, 255, 210);
    private static final int INVESTIGATE_RANGE_SEGMENTS = 128;

    private void drawInvestigateRange(HudRenderer renderer, HighwayScan hunt, double originX, double originY, int half,
                                      double scale, double playerX, double playerZ) {
        double radius = hunt.hwInvestigateActivationRange.get();
        double heading = hunt.travelDirYaw();
        double minAngle = hunt.scanHighwayMinAngle.get();
        if (radius <= 0) return;

        double step = 360.0 / INVESTIGATE_RANGE_SEGMENTS;
        for (int i = 0; i < INVESTIGATE_RANGE_SEGMENTS; i++) {
            double a1 = i * step;
            double a2 = a1 + step;

            lineUnclipped(renderer,
                playerX + Math.cos(Math.toRadians(a1)) * radius, playerZ + Math.sin(Math.toRadians(a1)) * radius,
                playerX + Math.cos(Math.toRadians(a2)) * radius, playerZ + Math.sin(Math.toRadians(a2)) * radius,
                originX, originY, half, scale, playerX, playerZ, INVESTIGATE_RANGE_COLOR);
        }

        for (double edge : new double[]{heading - minAngle, heading + minAngle}) {
            lineUnclipped(renderer, playerX, playerZ,
                playerX - Math.sin(Math.toRadians(edge)) * radius, playerZ + Math.cos(Math.toRadians(edge)) * radius,
                originX, originY, half, scale, playerX, playerZ, INVESTIGATE_RANGE_COLOR);
        }
    }

    //trail-follower's ranges, in the web map's colours: the follow range, the backtrack range, the
    //investigate band and the max-investigate-range round the return spot. Drawn whole, past the
    //element's square where they are wider than it
    private static final Color FOLLOW_RANGE_COLOR = new Color(61, 220, 132, 230);
    private static final Color BACKTRACK_RANGE_COLOR = new Color(79, 140, 255, 230);
    private static final Color FOLLOWER_INVESTIGATE_COLOR = new Color(255, 122, 26, 230);
    private static final Color MAX_INVESTIGATE_COLOR = new Color(30, 200, 200, 230);
    private static final double RANGE_ARC_STEP_DEG = 3;

    /**
     * What trail-follower picks goals by, round the account, as the web map's range overlay draws it.
     * The follow and backtrack ranges are circles. With use-investigate, the band an investigation
     * starts from: further than investigate-min-angle off the heading (the travel direction with
     * strict-travel-dir, else the view), between min-investigate-range and
     * investigate-activation-range. While investigating, max-investigate-range round the return spot,
     * a circle as the follower measures it. Only for the modes that follow trail goals.
     */
    private void drawFollowerRanges(HudRenderer renderer, TrailFollower follower, double originX, double originY, int half,
                                    double scale, double playerX, double playerZ) {
        TrailFollower.FollowMode mode = follower.currentMode();

        if (mode == TrailFollower.FollowMode.Line) {
            drawFollowerLine(renderer, follower, originX, originY, half, scale, playerX, playerZ);
            return;
        }

        if (!TrailFollower.followsTrail(mode)) return;

        boolean nether = PlayerUtils.getDimension() == Dimension.Nether;
        double close = nether ? follower.maxFollowRange.get() : follower.maxFollowRangeOw.get();
        double backtrack = follower.maxBacktrackRange.get();

        RangeDraw draw = new RangeDraw(renderer, originX, originY, half, scale, playerX, playerZ);

        if (close > 0) draw.arc(playerX, playerZ, close, 0, 360, FOLLOW_RANGE_COLOR, false);
        if (backtrack > 0) draw.arc(playerX, playerZ, backtrack, 0, 360, BACKTRACK_RANGE_COLOR, true);

        double minRange = Math.max(1, follower.minInvestigateRange.get());
        double activation = follower.investigateActivationRange.get();
        double minAngle = follower.investigateMinAngle.get();
        if (follower.useInvestigate.get() && mode != TrailFollower.FollowMode.Area && activation > minRange && minAngle < 180) {
            double heading = follower.strictTravelDir.get() ? follower.travelYaw() : mc.player.getYaw();
            double halfBand = 180 - minAngle;
            double back = heading + 180;

            draw.arc(playerX, playerZ, activation, back - halfBand, back + halfBand, FOLLOWER_INVESTIGATE_COLOR, false);
            draw.arc(playerX, playerZ, minRange, back - halfBand, back + halfBand, FOLLOWER_INVESTIGATE_COLOR, false);
            draw.ray(playerX, playerZ, activation, back - halfBand, minRange, FOLLOWER_INVESTIGATE_COLOR);
            draw.ray(playerX, playerZ, activation, back + halfBand, minRange, FOLLOWER_INVESTIGATE_COLOR);
        }

        ChunkPos returnGoal = follower.returnGoal;
        double maxInvestigate = follower.maxInvestigateRange.get();
        if (follower.investigating() && maxInvestigate > 0) {
            draw.arc(returnGoal.getCenterX(), returnGoal.getCenterZ(), maxInvestigate, 0, 360, MAX_INVESTIGATE_COLOR, false);
        }
    }

    //Line mode's line, cut off at the element's edge like the highways
    private static final Color FOLLOW_LINE_COLOR = new Color(230, 80, 230, 230);
    private static final double LINE_WORLD_EDGE = 30_000_000;

    /**
     * The line Line mode follows, through the centres of the chunks it is defined by, as the follower
     * reads its settings: with line-to the one segment from line-from to line-to, else the eight rays
     * out of line-from along the axes and the diagonals, to the world's edge.
     */
    /**
     * trail-follower's filter: the four sides of the box it keeps, on the chunk edges it really cuts
     * at -- a chunk is kept when its first block lies inside, so the west and north sides fall on the
     * first chunk edge at or past the bound, the east and south ones on the far edge of the chunk the
     * bound lies in. Each side only as long as the box, which never reaches past the world border.
     */
    private void drawFilter(HudRenderer renderer, TrailFollower.FilterBounds bounds, double originX, double originY, int half,
                            double scale, double playerX, double playerZ) {
        if (bounds == null) return;

        double border = 30_000_000;
        double west = Math.max(-border, Math.ceil(bounds.west() / 16.0) * 16);
        double east = Math.min(border, (Math.floor(bounds.east() / 16.0) + 1) * 16);
        double north = Math.max(-border, Math.ceil(bounds.north() / 16.0) * 16);
        double south = Math.min(border, (Math.floor(bounds.south() / 16.0) + 1) * 16);

        Color col = filterColor.get();
        //crossed bounds keep nothing: the sides are drawn as set, so it shows
        lineBetweenWorldPoints(renderer, west, north, east, north, originX, originY, half, scale, playerX, playerZ, col);
        lineBetweenWorldPoints(renderer, west, south, east, south, originX, originY, half, scale, playerX, playerZ, col);
        lineBetweenWorldPoints(renderer, west, north, west, south, originX, originY, half, scale, playerX, playerZ, col);
        lineBetweenWorldPoints(renderer, east, north, east, south, originX, originY, half, scale, playerX, playerZ, col);
    }

    private void drawFollowerLine(HudRenderer renderer, TrailFollower follower, double originX, double originY, int half,
                                  double scale, double playerX, double playerZ) {
        double fromX = (follower.lineFromX.get() >> 4) * 16 + 8;
        double fromZ = (follower.lineFromZ.get() >> 4) * 16 + 8;

        if (follower.lineTo.get()) {
            double toX = (follower.lineToX.get() >> 4) * 16 + 8;
            double toZ = (follower.lineToZ.get() >> 4) * 16 + 8;
            lineBetweenWorldPoints(renderer, fromX, fromZ, toX, toZ, originX, originY, half, scale, playerX, playerZ, FOLLOW_LINE_COLOR);
            return;
        }

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                lineBetweenWorldPoints(renderer, fromX, fromZ, fromX + dx * LINE_WORLD_EDGE, fromZ + dz * LINE_WORLD_EDGE,
                    originX, originY, half, scale, playerX, playerZ, FOLLOW_LINE_COLOR);
            }
        }
    }

    /** Arcs and rays round a world point, in the player's yaw convention, drawn whole however far past the element they reach. */
    private final class RangeDraw {
        final HudRenderer renderer;
        final double originX, originY, scale, playerX, playerZ;
        final int half;

        RangeDraw(HudRenderer renderer, double originX, double originY, int half, double scale, double playerX, double playerZ) {
            this.renderer = renderer;
            this.originX = originX;
            this.originY = originY;
            this.half = half;
            this.scale = scale;
            this.playerX = playerX;
            this.playerZ = playerZ;
        }

        //the point `dist` blocks from (x, z) along a yaw: 0 is +Z, -90 is +X
        double px(double x, double yaw, double dist) {
            return x - Math.sin(Math.toRadians(yaw)) * dist;
        }

        double pz(double z, double yaw, double dist) {
            return z + Math.cos(Math.toRadians(yaw)) * dist;
        }

        /** The arc from yaw `from` to yaw `to`; dashed draws every other step. */
        void arc(double x, double z, double radius, double from, double to, Color color, boolean dashed) {
            int steps = Math.max(2, (int) Math.ceil(Math.abs(to - from) / RANGE_ARC_STEP_DEG));
            for (int i = 0; i < steps; i++) {
                if (dashed && i % 2 == 1) continue;
                double a1 = from + (to - from) * i / steps;
                double a2 = from + (to - from) * (i + 1) / steps;
                lineUnclipped(renderer, px(x, a1, radius), pz(z, a1, radius), px(x, a2, radius), pz(z, a2, radius),
                    originX, originY, half, scale, playerX, playerZ, color);
            }
        }

        /** A ray along a yaw from `fromDist` to `toDist` blocks out. */
        void ray(double x, double z, double toDist, double yaw, double fromDist, Color color) {
            lineUnclipped(renderer, px(x, yaw, fromDist), pz(z, yaw, fromDist), px(x, yaw, toDist), pz(z, yaw, toDist),
                originX, originY, half, scale, playerX, playerZ, color);
        }
    }

    /** A line between two world points in the map's scale, drawn whole wherever it falls, as the chunk quads are. */
    private void lineUnclipped(HudRenderer renderer, double worldX1, double worldZ1, double worldX2, double worldZ2,
                               double originX, double originY, int half, double scale,
                               double playerX, double playerZ, Color color) {
        double x1 = (worldX1 - playerX) / 16 * scale + half + originX;
        double y1 = (worldZ1 - playerZ) / 16 * scale + half + originY;
        double x2 = (worldX2 - playerX) / 16 * scale + half + originX;
        double y2 = (worldZ2 - playerZ) / 16 * scale + half + originY;
        renderer.line(x1, y1, x2, y2, color);
    }

    /** The nether regions under the visible window read in from disk, in the background: in the overworld nothing else loads them. */
    private void loadVisibleNether(ChunkDataManager chunkData, double playerX, double playerZ, double range) {
        //until the server has said where the account is it stands at 0, 0
        if (!ChunkLoading.playerPlaced()) return;

        ConcurrentHashMap<RegionPos, ChunkDataRegion> nether = chunkData.getDimensionRegionList(Dimension.Nether);
        double regionBlocks = RegionPos.REGION_SIZE * 16 * 8.0;

        for (int rx = (int) Math.floor((playerX - range) / regionBlocks); rx <= (int) Math.floor((playerX + range) / regionBlocks); rx++) {
            for (int rz = (int) Math.floor((playerZ - range) / regionBlocks); rz <= (int) Math.floor((playerZ + range) / regionBlocks); rz++) {
                if (nether.containsKey(new RegionPos(rx, rz))) continue;
                chunkData.accessRegion(new ChunkPos(RegionPos.toChunkCoords(rx), RegionPos.toChunkCoords(rz)), Dimension.Nether);
            }
        }
    }

    //only the regions the visible window touches, looked up rather than created
    private Collection<ChunkDataRegion> visibleRegions(ChunkDataManager chunkData, Dimension dimension, double playerX, double playerZ, double range) {
        ConcurrentHashMap<RegionPos, ChunkDataRegion> regionList = chunkData.getDimensionRegionList(dimension);

        int minRx = RegionPos.toRegionCoord((int) Math.floor((playerX - range) / 16.0));
        int maxRx = RegionPos.toRegionCoord((int) Math.ceil((playerX + range) / 16.0));
        int minRz = RegionPos.toRegionCoord((int) Math.floor((playerZ - range) / 16.0));
        int maxRz = RegionPos.toRegionCoord((int) Math.ceil((playerZ + range) / 16.0));

        long cells = (long) (maxRx - minRx + 1) * (long) (maxRz - minRz + 1);
        if (cells > regionList.size()) return regionList.values();

        ArrayList<ChunkDataRegion> visible = new ArrayList<>();
        for (int rx = minRx; rx <= maxRx; rx++) {
            for (int rz = minRz; rz <= maxRz; rz++) {
                ChunkDataRegion region = regionList.get(new RegionPos(rx, rz));
                if (region != null) visible.add(region);
            }
        }
        return visible;
    }

    //one frame's mapping from chunk coordinates to the widget. The nether underlay is the same layers
    //through a second one: its chunks eight times the size, darker, and the map over it thinned
    private static final class Pass {
        static final double UNDERLAY_BRIGHTNESS = 0.6;
        static final double OVERLAY_OPACITY = 0.7;

        final Map<ScreenKey, PendingQuad> acc;
        final double originX, originY, scale, playerX, playerZ, range;
        final int half;
        final boolean underlay, overUnderlay;
        //the web map's picture: this account's own trail and the predicted phase goals are its own
        //business, not the map's, and are left out of it
        final boolean webMap;
        final int posScale;

        Pass(Map<ScreenKey, PendingQuad> acc, double originX, double originY, double scale, double playerX, double playerZ, double range, int half,
             boolean underlay, boolean overUnderlay, boolean webMap) {
            this.acc = acc;
            this.originX = originX;
            this.originY = originY;
            this.scale = scale;
            this.playerX = playerX;
            this.playerZ = playerZ;
            this.range = range;
            this.half = half;
            this.underlay = underlay;
            this.overUnderlay = overUnderlay;
            this.webMap = webMap;
            this.posScale = underlay ? 8 : 1;
        }

        //a new color always: the one handed in is often the setting's own
        private Color shade(Color c) {
            if (underlay) return new Color((int) (c.r * UNDERLAY_BRIGHTNESS), (int) (c.g * UNDERLAY_BRIGHTNESS), (int) (c.b * UNDERLAY_BRIGHTNESS), c.a);
            if (overUnderlay) return new Color(c.r, c.g, c.b, (int) Math.round(c.a * OVERLAY_OPACITY));
            return c;
        }

        boolean visible(ChunkPosSerializable chunkPos) {
            return visible(chunkPos.getStartX() * posScale, chunkPos.getStartZ() * posScale);
        }

        //blocks of the dimension the account is in
        boolean visible(int startX, int startZ) {
            return Math.abs(playerX - startX) < range && Math.abs(playerZ - startZ) < range;
        }

        void quadAt(double worldX, double worldZ, Color c) {
            if (c == null || c.a <= 0) return;
            c = shade(c);

            double screenX = (worldX - playerX) / 16 * scale + half + originX;
            double screenY = (worldZ - playerZ) / 16 * scale + half + originY;

            ScreenKey key = new ScreenKey(screenX, screenY);
            PendingQuad existing = acc.get(key);

            if (existing == null) {
                acc.put(key, new PendingQuad(screenX, screenY, scale * posScale, scale * posScale, c));
            } else {
                existing.color = compositeOver(existing.color, c);
            }
        }

        void quad(ChunkPosSerializable chunkPos, Color c) {
            if (visible(chunkPos)) quadAt(chunkPos.getStartX() * posScale, chunkPos.getStartZ() * posScale, c);
        }

        void quad(ChunkPos chunkPos, Color c) {
            if (visible(chunkPos.getStartX(), chunkPos.getStartZ())) quadAt(chunkPos.getStartX(), chunkPos.getStartZ(), c);
        }
    }

    //the layer sequence, which is also the z-order
    private void emitRegionLayers(Pass p, ChunkDataRegion region) {
        if (showTerrain.get()) {
            Color newColor = newTerrainColor.get();
            Color oldColor = oldTerrainColor.get();
            Color ancientColor = ancientTerrainColor.get();

            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.terrainAge.entrySet()) {
                int v = entry.getValue();
                Color col = v == TERRAIN_AGE_1_19 ? newColor : v == TERRAIN_AGE_1_12 ? oldColor : ancientColor;
                p.quad(entry.getKey(), col);
            }
        }

        //the spawnless gap under the old and new chunks, so their colours show over it
        emitSpawnlessGap(p, region);

        if (renderOldChunks.get()) {
            Color col = oldChunkColor.get();
            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.oldChunks.entrySet()) {
                if (entry.getValue() == OLD_CHUNK) p.quad(entry.getKey(), col);
            }
        }

        if (renderNewChunks.get()) {
            Color col = newChunkColor.get();
            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.oldChunks.entrySet()) {
                if (entry.getValue() == NEW_CHUNK) p.quad(entry.getKey(), col);
            }
        }

        emitAnalysisLayers(p, region);
    }

    private void emitSpawnlessGap(Pass p, ChunkDataRegion region) {
        if (!renderLeastSpawnlessStretch.get() || region.dimension != Dimension.Nether) return;

        int threshold = spawnGapThreshold.get();
        double mult = spawnlessStretchMult.get();
        Color above = spawnlessGapThresholdColor.get();
        Color above1d12 = spawnlessGapThresholdColor1d12.get();
        Color below = spawnGapColor.get();
        Color below1d12 = spawnGapColor1d12.get();

        for (Map.Entry<ChunkPosSerializable, Integer> entry : region.leastSpawnlessStretch.entrySet()) {
            int v = entry.getValue();
            boolean oldTerrain = onPre1d19Terrain(region, entry.getKey());
            Color col;
            if (v > threshold) {
                col = oldTerrain ? above1d12 : above;
            } else {
                Color c = oldTerrain ? below1d12 : below;
                col = new Color(c.r, c.g, c.b, clamp((int) (v * mult)));
            }
            p.quad(entry.getKey(), col);
        }
    }

    //--- the deep analysis's layers, in the old radar's order -----------------------------------------------

    private void emitAnalysisLayers(Pass p, ChunkDataRegion region) {
        boolean nether = region.dimension == Dimension.Nether;
        boolean onNewChunks = renderOnNewChunks.get();

        if (renderOwnTrail.get() && !p.webMap) emitFlat(p, region, region.ownTrail, v -> v == 1, true, ownTrailColor.get());
        if (renderTrailCenters1d12.get()) emitFlat(p, region, region.trailCenters1d12, v -> v == 1, true, trailCenterColor1d12.get());
        if (renderTrailCenters.get() && nether) emitFlat(p, region, region.trailCenters, v -> v == 1, true, trailCenterColor.get());
        if (renderThinTrailCenters.get() && nether) emitFlat(p, region, region.thinTrailCentersR2, v -> v == 1, true, thinTrailCenterColor.get());
        //both levels of flow-free area: 1 the small pass, 2 the large one
        if (renderFlowAreaCenters.get()) emitFlat(p, region, region.flowSusAreaCenters, v -> v > 0, onNewChunks, flowAreaCenterColor.get());
        if (renderPacketAreaCenters.get()) emitFlat(p, region, region.packetSusAreaCenters, v -> v == 1, true, packetAreaCenterColor.get());
        if (renderMobRadius.get()) emitFlat(p, region, region.mobRadiusChunks, v -> v == 1, onNewChunks, mobRadiusColor.get());

        //the halo's top level is held back and drawn over the plain mob counts
        java.util.List<ChunkPosSerializable> verySusMobAreas = new ArrayList<>();

        if (renderMobsCons.get()) {
            double mult = mobCountConsMultiplier.get();
            double offset = mobCountConsOffset.get();
            int lv1 = mobHaloLv1Threshold.get();
            int lv2 = mobHaloLv2Threshold.get();
            int lv3 = mobHaloLv3Threshold.get();
            Color base = mobConsColor.get();
            Color baseLv1 = mobConsColorLv1.get();
            Color baseLv2 = mobConsColorLv2.get();

            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.preExistingMobsCons.entrySet()) {
                //kept as hundredths
                double mobCount = entry.getValue() / 100.0;

                if (mobCount > lv3) {
                    verySusMobAreas.add(entry.getKey());
                    continue;
                }

                Color col;
                if (mobCount > lv2) {
                    col = baseLv2;
                } else if (mobCount > lv1) {
                    col = baseLv1;
                } else {
                    double alpha = base.a == 0 ? 0 : Math.max(0, Math.min(255, mobCount * mult + offset));
                    col = new Color(base.r, base.g, base.b, (int) alpha);
                }
                p.quad(entry.getKey(), col);
            }
        }

        if (renderMobs.get()) {
            int cutoff = mobCutoff.get();
            double mult = mobMult.get();
            Color c = mobColor.get();

            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.preExistingMobs.entrySet()) {
                int v = entry.getValue();
                if (v > cutoff) p.quad(entry.getKey(), new Color(c.r, c.g, c.b, clamp((int) (v * mult))));
            }
        }

        if (!verySusMobAreas.isEmpty()) {
            Color col = mobConsColorLv3.get();
            for (ChunkPosSerializable chunkPos : verySusMobAreas) p.quad(chunkPos, col);
        }

        if (renderUnfinished.get()) emitFlat(p, region, region.unfinishedChunks, v -> v > 0, onNewChunks, unfinishedChunkColor.get());

        if (renderSusLvl.get()) {
            SusLevels levels = susLevels();
            double mobWeight = terrainMobWeight.get();
            Color extreme = extremeSusColor.get();
            Color very = verySusColor.get();
            Color medium = mediumSusColor.get();
            Color somewhat = somewhatSusColor.get();
            Color not = notSusColor.get();
            Color decidedlyNot = decidedlyNotSusColor.get();

            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.susLvl.entrySet()) {
                ChunkPosSerializable chunkPos = entry.getKey();
                if (!p.visible(chunkPos)) continue;

                //NaN where the chunk has been seen in the overworld: no suspicion left to show
                double own = SusLevels.own(region, chunkPos);
                if (Double.isNaN(own)) continue;

                //the level (kept as hundredths), stretched for how spawnless the ground is, and the
                //weight of the closed rings round it on top
                double stretch = region.leastSpawnlessStretch.getOrDefault(chunkPos, -1);
                double v = own / (1 - Math.min(stretch / TERRAIN_MAX_SPAWNLESS_STRETCH, 0.99) * mobWeight)
                    + levels.surroundingWeight(region, chunkPos);

                Color c;
                if (v > extremeSusThreshold.get()) c = extreme;
                else if (v > verySusThreshold.get()) c = very;
                else if (v > mediumSusThreshold.get()) c = medium;
                else if (v > somewhatSusThreshold.get()) c = somewhat;
                else if (v > notSusThreshold.get()) c = not;
                else c = decidedlyNot;

                p.quad(chunkPos, c);
            }
        }

        if (renderFloorItems.get()) emitFlat(p, region, region.floorItems, v -> v > 0, onNewChunks, floorItemColor.get());
        if (renderOnLavaEntities.get()) emitFlat(p, region, region.onLavaEntities, v -> v > 0, onNewChunks, onLavaEntityColor.get());
        if (renderD12AreaCenters.get()) emitFlat(p, region, region.d12SusAreaCenters, v -> v == 1, true, d12SusAreaCenterColor.get());
        if (renderSpawnlessAreas.get()) emitFlat(p, region, region.spawnlessArea, v -> v == 1, onNewChunks, spawnlessAreaColor.get());

        if (renderCaveDisturbances.get()) emitFlat(p, region, region.caveDisturbances, v -> v > 0, true, caveDisturbanceColor.get());

        for (ChunkDataManager.Mark mark : ChunkDataManager.Mark.values()) {
            if (renderMarks.get(mark).get()) emitFlat(p, region, mark.of(region), v -> v > 0, true, markColors.get(mark).get());
        }

        //not under the overworld's map, which shows by itself what has been seen of it
        if (renderSeenInOverworld.get() && nether && !p.underlay) emitFlat(p, region, region.seenInOverworld, v -> v == 1, true, seenInOverworldColor.get());

        if (renderCheckoutGoals.get()) {
            Color col = checkoutGoalColor.get();
            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.checkoutCandidates.entrySet()) {
                if (entry.getValue() == 1 && !region.seenInOverworld.containsKey(entry.getKey())) p.quad(entry.getKey(), col);
            }
        }

        if (renderPortaled.get()) {
            Color col = portaledColor.get();
            for (ChunkPosSerializable chunk : region.portaled.keySet()) {
                if (!region.seenInOverworld.containsKey(chunk)) p.quad(chunk, col);
            }
        }

        if (renderPortals.get()) emitFlat(p, region, region.portals, v -> v > 0, true, portalColor.get());
        emitPhaseTrails(p, region);
    }

    /** Phase trails: the chunks they were found in, at half the opacity once flown over, and the predicted ones still to fly to. */
    private void emitPhaseTrails(Pass p, ChunkDataRegion region) {
        if (renderPhasePredictions.get() && !p.webMap) {
            Color col = phasePredictionColor.get();
            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.goalsPhase.entrySet()) {
                if (entry.getValue() > 0 && region.phaseFound.getOrDefault(entry.getKey(), 0) != ChunkDataManager.PHASE_FOUND) p.quad(entry.getKey(), col);
            }
        }

        if (renderPhaseTrails.get()) {
            Color col = phaseTrailColor.get();
            Color flown = new Color(col.r, col.g, col.b, col.a / 2);
            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.phaseFound.entrySet()) {
                if (entry.getValue() != ChunkDataManager.PHASE_FOUND) continue;
                p.quad(entry.getKey(), region.goalsPhase.getOrDefault(entry.getKey(), 0) > 0 ? col : flown);
            }
        }
    }

    /** One flat colour wherever the value passes; with onNewChunks off, only on chunks that were already loaded. */
    private void emitFlat(Pass p, ChunkDataRegion region, Map<ChunkPosSerializable, Integer> source, java.util.function.IntPredicate test, boolean onNewChunks, Color color) {
        if (source == null) return;

        for (Map.Entry<ChunkPosSerializable, Integer> entry : source.entrySet()) {
            if (!test.test(entry.getValue())) continue;
            if (!onNewChunks && region.oldChunks.getOrDefault(entry.getKey(), -1) != OLD_CHUNK) continue;
            p.quad(entry.getKey(), color);
        }
    }

    private static boolean onPre1d19Terrain(ChunkDataRegion region, ChunkPosSerializable chunkPos) {
        int age = region.terrainAge.getOrDefault(chunkPos, -1);
        return age == TERRAIN_AGE_ANCIENT || age == TERRAIN_AGE_1_12;
    }

    //the rings round a chunk as this radar counts them: over its somewhatSusThreshold
    private SusLevels susLevels() {
        PortalSkipDetector detector = PortalSkipDetector.get();
        return detector == null ? new SusLevels(0, 0, false, 0, 0, false, 0) : detector.ringsOver(somewhatSusThreshold.get());
    }

    private void emitHuntLayers(Pass p, HighwayScan hunt) {
        if (renderTrailGoals.get()) {
            TrailGoals trails = hunt.trails();

            Color recent = recentGoalColor.get();
            Color old = oldGoalColor.get();
            Color ancient = ancientGoalColor.get();

            for (ChunkPos goal : trails.goals(TrailGoals.Source.Ancient).keySet()) p.quad(goal, ancient);
            for (ChunkPos goal : trails.goals(TrailGoals.Source.Old).keySet()) p.quad(goal, old);
            Color unfollowed = unfollowedGoalColor.get();
            for (ChunkPos goal : trails.goals(TrailGoals.Source.OldUnfollowed).keySet()) p.quad(goal, unfollowed);
            for (ChunkPos goal : trails.goals(TrailGoals.Source.Recent).keySet()) p.quad(goal, recent);
        }

        if (renderReturnArea.get()) {
            Color col = returnAreaColor.get();
            for (ChunkPos chunkPos : hunt.returnArea) p.quad(chunkPos, col);

            if (hunt.returnGoal != null) p.quad(hunt.returnGoal, returnGoalColor.get());
        }

        if (renderGoal.get() && hunt.goal != null) p.quad(hunt.goal, goalColor.get());
    }

    /**
     * One line between two world positions, clipped to the element's own box: a highway is thirty
     * million blocks long, and unclipped it is a line across the whole screen. Liang-Barsky against
     * the four edges, which also throws away the lines that miss the box altogether.
     */
    private void lineBetweenWorldPoints(HudRenderer renderer, double worldX1, double worldZ1, double worldX2, double worldZ2,
                                        double originX, double originY, int half, double scale,
                                        double playerX, double playerZ, Color color) {
        double x1 = (worldX1 - playerX) / 16 * scale + half + originX;
        double y1 = (worldZ1 - playerZ) / 16 * scale + half + originY;
        double x2 = (worldX2 - playerX) / 16 * scale + half + originX;
        double y2 = (worldZ2 - playerZ) / 16 * scale + half + originY;

        double dx = x2 - x1;
        double dy = y2 - y1;

        double left = originX;
        double right = originX + getWidth();
        double top = originY;
        double bottom = originY + getHeight();

        double[] edge = {-dx, dx, -dy, dy};
        double[] room = {x1 - left, right - x1, y1 - top, bottom - y1};

        double from = 0;
        double to = 1;

        for (int i = 0; i < 4; i++) {
            if (edge[i] == 0) {
                if (room[i] < 0) return;
                continue;
            }

            double at = room[i] / edge[i];

            if (edge[i] < 0) {
                if (at > to) return;
                if (at > from) from = at;
            } else {
                if (at < from) return;
                if (at < to) to = at;
            }
        }

        renderer.line(x1 + from * dx, y1 + from * dy, x1 + to * dx, y1 + to * dy, color);
    }

    private record ScreenKey(long bitsX, long bitsY) {
        ScreenKey(double x, double y) {
            this(Double.doubleToLongBits(x), Double.doubleToLongBits(y));
        }
    }

    private static final class PendingQuad {
        final double x, y, w, h;
        Color color;

        PendingQuad(double x, double y, double w, double h, Color color) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.color = color;
        }
    }

    //Porter-Duff "src over dst", computed once rather than drawn and blended twice
    private static Color compositeOver(Color dst, Color src) {
        if (src == null || src.a <= 0) return dst;
        if (dst == null || dst.a <= 0) return src;

        double srcA = src.a / 255.0;
        double dstA = dst.a / 255.0;
        double outA = srcA + dstA * (1.0 - srcA);

        if (outA <= 0.0) return new Color(0, 0, 0, 0);

        int outR = (int) Math.round((src.r * srcA + dst.r * dstA * (1.0 - srcA)) / outA);
        int outG = (int) Math.round((src.g * srcA + dst.g * dstA * (1.0 - srcA)) / outA);
        int outB = (int) Math.round((src.b * srcA + dst.b * dstA * (1.0 - srcA)) / outA);

        return new Color(outR, outG, outB, (int) Math.round(outA * 255.0));
    }
}
