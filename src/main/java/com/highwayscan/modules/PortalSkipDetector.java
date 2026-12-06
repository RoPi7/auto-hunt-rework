package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.data.SusLevels;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.ChunkLoading;
import com.highwayscan.utils.PersistentState;
import com.highwayscan.utils.Reactions;
import com.highwayscan.utils.StateJson;
import com.google.gson.JsonObject;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BlockListSetting;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.misc.input.Input;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.NetherPortalBlock;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Watches for signs that somebody came through a portal near the trail -- a portal skip -- and
 * answers them.
 *
 * Every chunk has a suspicion level, which area-analysis works out from what the area scans find
 * (flow-free areas, spawnless areas, the mobs counted, tunnels with no floor items) and to which
 * every indicator that fires at the chunk adds its weight. The level indicators react once a chunk
 * passes a threshold; every other indicator reacts to its own reading. A reaction logs off, chimes,
 * writes the chunk up at a level, only adds the weight -- or goes to look: flies to the spot,
 * builds a portal there with auto-portal, counts the old ground on the overworld side, and logs off
 * only if there is enough of it, else comes back through and hands the account to the trail
 * follower again.
 *
 * The readings come from chunk-analysis's deep pass (none with its lite-mode on), area-analysis and
 * entity-analysis, which this module switches on with itself.
 */
public class PortalSkipDetector extends Module {
    public final SettingGroup sgGeneral = settings.getDefaultGroup();
    //one group per kind of indicator; each indicator's reaction, weight and fine-tuning stand
    //together in it, in that order
    public final SettingGroup sgLevel = settings.createGroup("Level");
    public final SettingGroup sgEntities = settings.createGroup("Entities");
    public final SettingGroup sgArea = settings.createGroup("Area");
    public final SettingGroup sgTerrain = settings.createGroup("Terrain");
    //readings that only mean something together -- see Indicator.ReturnPortalSpot, HiddenPortalSpot
    public final SettingGroup sgCombinations = settings.createGroup("Combinations");
    //what tunes the analysis without belonging to one indicator
    public final SettingGroup sgConfig = settings.createGroup("Config");
    public final SettingGroup sgPortal = settings.createGroup("Portal check");

    private final ChatLog chat = ChatLog.both(this);

    /** What an indicator does when it fires. */
    public enum Reaction {
        LogOff,
        Portal,
        Ping,
        //the chunk is written up at that suspicion level, and the level's own indicator answers for it
        MarkHigh,
        MarkVeryHigh,
        MarkExtreme,
        //the weight goes on the chunk's level and nothing else happens
        WeightOnly,
        Ignore
    }

    /** What becomes of an indicator's weight. */
    public enum Weighing {
        //added to the chunk's suspicion level when the indicator fires
        OnFire,
        //area-analysis adds it itself while it works the level out, so firing adds nothing more
        ByAnalysis,
        //a reading of the level cannot feed the level
        None
    }

    /** The kinds the indicators are listed under, one settings group each, in this order. */
    public enum Group { Level, Entities, Area, Terrain, Combinations }

    /** Every indicator, in the order they are listed. */
    public enum Indicator {
        HighSusLvl("high-sus-lvl", "A chunk's suspicion level passes logOnHighSusLvlThresh.", Reaction.LogOff, Weighing.None, Group.Level),
        Surrounded("surrounded", "Every chunk within surrounded-radius of a suspicious chunk is suspicious itself. surrounded-weight is what the closed ring adds to the chunk's level unless this is set to Ignore.", Reaction.Ignore, Weighing.ByAnalysis, Group.Area),
        Surrounded2("surrounded-2", "The same for the wider ring, surrounded-radius-2, which is the stronger reading.", Reaction.Ignore, Weighing.ByAnalysis, Group.Area),
        VeryHighSusLvl("very-high-sus-lvl", "A chunk's suspicion level passes veryHighSusLvlThresh.", Reaction.LogOff, Weighing.None, Group.Level),
        ExtremelyHighSusLvl("extremely-high-sus-lvl", "A chunk's suspicion level passes extremelyHighSusLvlThresh.", Reaction.LogOff, Weighing.None, Group.Level),
        HighAmountOfEntities("high-amount-of-entities", "The mobs seen in an old chunk add up past highAmountOfEntitiesThreshold.", Reaction.LogOff, Weighing.OnFire, Group.Entities),
        VeryHighAmountOfEntities("very-high-amount-of-entities", "The same past veryHighAmountOfEntitiesThreshold.", Reaction.LogOff, Weighing.OnFire, Group.Entities),
        HighLocalMobDensity("high-local-mob-density", "A cluster of at least localMobDensityThreshold mobs within localMobDensityDistance of each other.", Reaction.LogOff, Weighing.OnFire, Group.Entities),
        SpawnlessArea("spawnless-area", "An area nothing spawns in. spawnlessAreaWeight is what area-analysis adds to the level for it (twice that with a closed ring of flow around it) unless this is set to Ignore.", Reaction.LogOff, Weighing.ByAnalysis, Group.Area),
        SusLava("sus-lava", "Lava where lava does not come from.", Reaction.LogOff, Weighing.OnFire, Group.Terrain),
        SusBlocks("sus-blocks", "One of the susBlocks in a chunk.", Reaction.LogOff, Weighing.OnFire, Group.Terrain),
        GapsInFloorItems("gaps-in-floor-items", "Despawned floor items in a tunnel. gaps-in-floor-items-weight is what area-analysis adds to the level for it unless this is set to Ignore.", Reaction.Ignore, Weighing.ByAnalysis, Group.Area),
        ReturnPortalSpot("return-portal-spot", "A chunk that is a packet-area centre and a flow-area centre with more mobs counted than veryHighAmountOfEntitiesThreshold: somebody built a portal, came back through it (which loaded the 7x7 around it), took it down while the lava flowed out, and stood there long enough for the mobs to gather.", Reaction.LogOff, Weighing.OnFire, Group.Combinations),
        HiddenPortalSpot("hidden-portal-spot", "A trail centre on a spawnless area with a cave-air disturbance (chunk-analysis's cave-disturbances), and no flowing lava in the outer ring of the 5x5 chunks around it: a portal built in a crevice of the ceiling over a spawnless area and never come back through.", Reaction.LogOff, Weighing.OnFire, Group.Combinations),
        SusPillar("sus-pillar", "A pillar somebody built.", Reaction.Ignore, Weighing.OnFire, Group.Terrain),
        SingularOldChunk("singular-old-chunk", "Stuff that has flown out of a recent trail. Not wired to any detection yet.", Reaction.Ignore, Weighing.OnFire, Group.Area),
        HighAmountOfOnLavaEntities("high-amount-of-on-lava-entities", "More than lavaEntityThreshold entities on the lava.", Reaction.LogOff, Weighing.OnFire, Group.Entities),
        HighUpStrider("high-up-strider", "A strider in a lava column.", Reaction.LogOff, Weighing.OnFire, Group.Entities);

        public final String id;
        public final String what;
        public final Reaction defaultReaction;
        public final Weighing weighing;
        public final Group group;

        Indicator(String id, String what, Reaction defaultReaction, Weighing weighing, Group group) {
            this.id = id;
            this.what = what;
            this.defaultReaction = defaultReaction;
            this.weighing = weighing;
            this.group = group;
        }
    }

    private static final String REACTION_HELP = " LogOff logs the account off, Portal looks at the overworld side first (see the Portal check group) and logs off only if that says so, Ping chimes, MarkHigh / MarkVeryHigh / MarkExtreme write the chunk up at that suspicion level so the level's own indicator reacts to it, WeightOnly only adds the weight to the chunk's level, Ignore does nothing at all. Every reaction but Ignore adds the weight.";

    //--- general -------------------------------------------------------------------------------------

    public final Setting<Boolean> adaptiveMode = sgGeneral.add(new BoolSetting.Builder()
        .name("adaptive-mode")
        .description("Decide between a chime and a logoff by whether anybody is there: real keyboard or mouse input in the last minute means the chime, and the account is left where it is for whoever is watching to deal with; no input means the logoff, as if it were running unattended. The minute, and the watch behind it, are better-auto-log's own. Off, every indicator does what its reaction says.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> deactivateOnHighway = sgGeneral.add(new BoolSetting.Builder()
        .name("deactivateOnHighway")
        .description("Within ten blocks of a highway, no indicator fires and none adds weight.")
        .defaultValue(false)
        .build()
    );

    //how far out, on either axis of the nether, the overworld on the other side stops being new ground
    public static final int DEEP_NETHER_FROM = 3750000;

    public final Setting<Boolean> filterInDeepNether = sgGeneral.add(new BoolSetting.Builder()
        .name("filter-in-deep-nether")
        .description("Past " + DEEP_NETHER_FROM + " blocks from spawn on either axis of the nether, where there is no new overworld on the other side any more, switch off the indicators that read what has been built or spawned nearby: the suspicion levels and rings, the mob counts and densities, the spawnless areas, the lava and blocks, the lava-entity count, the high strider and the combinations. The rest keep working out there.")
        .defaultValue(true)
        .build()
    );

    //--- the reactions and the weights, one of each per indicator ----------------------------------------

    private final EnumMap<Indicator, Setting<Reaction>> reactions = new EnumMap<>(Indicator.class);
    //the weight of the indicators that have one: not the level readings
    private final EnumMap<Indicator, Setting<Integer>> weights = new EnumMap<>(Indicator.class);
    //the fine-tuning of each indicator, laid out under it
    private final EnumMap<Indicator, List<Setting<?>>> tuning = new EnumMap<>(Indicator.class);

    //--- the fine-tuning, built here and placed under its indicator below --------------------------------

    public final Setting<Integer> highSusLvlThresh = new IntSetting.Builder()
        .name("logOnHighSusLvlThresh")
        .description("The suspicion level a chunk has to pass to be somewhat suspicious.")
        .defaultValue(80)
        .sliderMax(190)
        .build();

    public final Setting<Integer> surroundedRadius = new IntSetting.Builder()
        .name("surrounded-radius")
        .description("How far around a chunk every chunk has to be suspicious for the first weight to be added, in chunks. 1 is the eight it touches.")
        .defaultValue(1)
        .min(1)
        .sliderMax(8)
        .build();

    public final Setting<Boolean> surroundedDiamond = new BoolSetting.Builder()
        .name("surrounded-diamond")
        .description("Ask about the diamond of chunks within that radius by Manhattan distance rather than the square of them. At a radius of 1 the diamond is the four chunks sharing a side.")
        .defaultValue(false)
        .build();

    public final Setting<Integer> surroundedWeight = new IntSetting.Builder()
        .name("surrounded-weight")
        .description("How much the first ring adds to the chunk's level, in the same units as the thresholds. 0 is a ring that counts for nothing.")
        .defaultValue(10)
        .min(0)
        .sliderMax(190)
        .build();

    public final Setting<Integer> surroundedRadius2 = new IntSetting.Builder()
        .name("surrounded-radius-2")
        .description("The radius of a second, wider ring, which adds its own weight on top of the first. 2 is the twenty-four chunks of a 5x5 square. 0 asks about no second ring at all.")
        .defaultValue(2)
        .min(0)
        .sliderMax(8)
        .build();

    public final Setting<Boolean> surroundedDiamond2 = new BoolSetting.Builder()
        .name("surrounded-diamond-2")
        .description("The diamond of chunks within the second radius rather than the square of them, by Manhattan distance.")
        .defaultValue(false)
        .build();

    public final Setting<Integer> surroundedWeight2 = new IntSetting.Builder()
        .name("surrounded-weight-2")
        .description("How much the wider ring adds, on top of the first. With the defaults the two rings together add 30. 0 turns this one off, as does a radius of 0.")
        .defaultValue(20)
        .min(0)
        .sliderMax(190)
        .build();

    public final Setting<Integer> veryHighSusLvlThresh = new IntSetting.Builder()
        .name("veryHighSusLvlThresh")
        .description("The suspicion level a chunk has to pass to be very suspicious.")
        .defaultValue(146)
        .sliderMax(190)
        .build();

    public final Setting<Integer> extremelyHighSusLvlThresh = new IntSetting.Builder()
        .name("extremelyHighSusLvlThresh")
        .description("The suspicion level a chunk has to pass to be extremely suspicious.")
        .defaultValue(250)
        .sliderMax(400)
        .build();

    public final Setting<Integer> highAmountOfEntitiesThreshold = new IntSetting.Builder()
        .name("highAmountOfEntitiesThreshold")
        .description("The weighed count of mobs seen in an old chunk that is a high amount.")
        .defaultValue(68)
        .sliderMax(190)
        .build();

    public final Setting<Integer> veryHighAmountOfEntitiesThreshold = new IntSetting.Builder()
        .name("veryHighAmountOfEntitiesThreshold")
        .description("The weighed count that is a very high amount.")
        .defaultValue(108)
        .sliderMax(190)
        .build();

    public final Setting<Double> localMobDensityDistance = new DoubleSetting.Builder()
        .name("localMobDensityDistance")
        .description("How near two mobs have to be, in blocks, to count as one cluster.")
        .defaultValue(5)
        .sliderMax(12)
        .build();

    public final Setting<Integer> localMobDensityThreshold = new IntSetting.Builder()
        .name("localMobDensityThreshold")
        .description("How many mobs a cluster needs.")
        .defaultValue(6)
        .sliderMax(12)
        .build();

    public final Setting<Integer> spawnlessAreaWeight = new IntSetting.Builder()
        .name("spawnlessAreaWeight")
        .description("What a spawnless area adds to the level of its chunk; twice that when the ring of flow around it is complete.")
        .defaultValue(150)
        .sliderMax(300)
        .build();

    public final Setting<Integer> flowlessAreaWeight = new IntSetting.Builder()
        .name("flowlessAreaWeight")
        .description("What an area with no flow in it adds to the level of its chunk.")
        .defaultValue(68)
        .sliderMax(120)
        .build();

    public final Setting<List<Block>> suspiciousBlocks = new BlockListSetting.Builder()
        .name("susBlocks")
        .description("The blocks that fire sus-blocks.")
        .build();

    public final Setting<Integer> gapsInFloorItemsWeight = new IntSetting.Builder()
        .name("gaps-in-floor-items-weight")
        .description("What despawned floor items in a tunnel add to the level of the chunk.")
        .defaultValue(120)
        .min(0)
        .sliderMax(300)
        .build();

    public final Setting<Integer> floorItemGapRadius = new IntSetting.Builder()
        .name("floorItemGapRadius")
        .description("How far around the chunk, in chunks, the floor items are looked at for gaps.")
        .defaultValue(2)
        .sliderMax(10)
        .build();

    public final Setting<Integer> lavaEntityThreshold = new IntSetting.Builder()
        .name("lavaEntityThreshold")
        .description("How many entities on the lava are too many.")
        .defaultValue(10)
        .sliderMax(40)
        .build();

    {
        for (Indicator indicator : Indicator.values()) {
            reactions.put(indicator, new EnumSetting.Builder<Reaction>()
                .name(indicator.id)
                .description(indicator.what + REACTION_HELP)
                .defaultValue(indicator.defaultReaction)
                .build());
        }

        tune(Indicator.HighSusLvl, highSusLvlThresh);
        weightOf(Indicator.Surrounded, surroundedWeight);
        tune(Indicator.Surrounded, surroundedRadius, surroundedDiamond);
        weightOf(Indicator.Surrounded2, surroundedWeight2);
        tune(Indicator.Surrounded2, surroundedRadius2, surroundedDiamond2);
        tune(Indicator.VeryHighSusLvl, veryHighSusLvlThresh);
        tune(Indicator.ExtremelyHighSusLvl, extremelyHighSusLvlThresh);
        weightOf(Indicator.HighAmountOfEntities, newWeight(Indicator.HighAmountOfEntities));
        tune(Indicator.HighAmountOfEntities, highAmountOfEntitiesThreshold);
        weightOf(Indicator.VeryHighAmountOfEntities, newWeight(Indicator.VeryHighAmountOfEntities));
        tune(Indicator.VeryHighAmountOfEntities, veryHighAmountOfEntitiesThreshold);
        weightOf(Indicator.HighLocalMobDensity, newWeight(Indicator.HighLocalMobDensity));
        tune(Indicator.HighLocalMobDensity, localMobDensityDistance, localMobDensityThreshold);
        weightOf(Indicator.SpawnlessArea, spawnlessAreaWeight);
        //the flow-free area has no indicator of its own: it stays under Config
        sgConfig.add(flowlessAreaWeight);
        weightOf(Indicator.SusLava, newWeight(Indicator.SusLava));
        weightOf(Indicator.SusBlocks, newWeight(Indicator.SusBlocks));
        tune(Indicator.SusBlocks, suspiciousBlocks);
        weightOf(Indicator.GapsInFloorItems, gapsInFloorItemsWeight);
        tune(Indicator.GapsInFloorItems, floorItemGapRadius);
        weightOf(Indicator.ReturnPortalSpot, newWeight(Indicator.ReturnPortalSpot));
        weightOf(Indicator.HiddenPortalSpot, newWeight(Indicator.HiddenPortalSpot));
        weightOf(Indicator.SusPillar, newWeight(Indicator.SusPillar));
        weightOf(Indicator.SingularOldChunk, newWeight(Indicator.SingularOldChunk));
        weightOf(Indicator.HighAmountOfOnLavaEntities, newWeight(Indicator.HighAmountOfOnLavaEntities));
        tune(Indicator.HighAmountOfOnLavaEntities, lavaEntityThreshold);
        weightOf(Indicator.HighUpStrider, newWeight(Indicator.HighUpStrider));

        for (Group group : Group.values()) {
            SettingGroup sg = groupFor(group);
            for (Indicator indicator : Indicator.values()) {
                if (indicator.group != group) continue;
                sg.add(reactions.get(indicator));
                if (weights.containsKey(indicator)) sg.add(weights.get(indicator));
                for (Setting<?> setting : tuning.getOrDefault(indicator, List.of())) sg.add(setting);
            }
        }
    }

    private SettingGroup groupFor(Group group) {
        return switch (group) {
            case Level -> sgLevel;
            case Entities -> sgEntities;
            case Area -> sgArea;
            case Terrain -> sgTerrain;
            case Combinations -> sgCombinations;
        };
    }

    private Setting<Integer> newWeight(Indicator indicator) {
        return new IntSetting.Builder()
            .name(indicator.id + "-weight")
            .description("What " + indicator.id + " firing adds to the suspicion level of the chunk it fired at, in the units of the thresholds, under every reaction but Ignore. 0 adds nothing.")
            .defaultValue(0)
            .min(0)
            .sliderMax(300)
            .build();
    }

    private void weightOf(Indicator indicator, Setting<Integer> weight) {
        weights.put(indicator, weight);
    }

    private void tune(Indicator indicator, Setting<?>... fineTuning) {
        tuning.computeIfAbsent(indicator, k -> new ArrayList<>()).addAll(List.of(fineTuning));
    }

    //--- the portal check's settings ---------------------------------------------------------------------

    public final Setting<Boolean> noPortalOn112 = sgPortal.add(new BoolSetting.Builder()
        .name("no-portal-on-1.12")
        .description("Skip the Portal reaction when the spot that fired lies on 1.12-era or older terrain: no errand there, the account carries on and the spot keeps its very-suspicious mark. Ground whose age is not recorded yet is not skipped.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Integer> portalScanRange = sgPortal.add(new IntSetting.Builder()
        .name("scan-range")
        .description("How far around the account, in chunks, to look for very suspicious chunks when a Portal reaction fires. The portal goes where one covers the most of them at once (see cover-radius), nearest such spot first. 0 means trail-follower's close follow range (max-follow-range in the nether, max-follow-range-ow in the overworld).")
        .defaultValue(0)
        .min(0)
        .sliderMax(128)
        .build()
    );

    public final Setting<Integer> portalCoverRadius = sgPortal.add(new IntSetting.Builder()
        .name("cover-radius")
        .description("How many chunks on each side of the portal's chunk its overworld side is taken to load, which is what one portal gets to look at: 1 is the chunk and the eight round it. The portal goes on the spot where that square holds the most suspicious chunks, the higher level always deciding.")
        .defaultValue(1)
        .min(0)
        .sliderMax(3)
        .build()
    );

    public final Setting<Integer> portalRescanSeconds = sgPortal.add(new IntSetting.Builder()
        .name("rescan-seconds")
        .description("How often, on the way to the chosen spot, the scan is run again: chunks written up since the errand began can make a spot that covers more, and the flight is turned to it. 0 never looks again.")
        .defaultValue(5)
        .min(0)
        .sliderMax(60)
        .build()
    );

    public final Setting<Integer> portalOldChunkThreshold = sgPortal.add(new IntSetting.Builder()
        .name("old-chunks-to-log-off")
        .description("How many old chunks on the other side are enough to log off: 1.12-era terrain and chunks that were already generated when first seen, counted together within check-radius of where the portal comes out.")
        .defaultValue(10)
        .min(1)
        .sliderMax(200)
        .build()
    );

    public final Setting<Integer> portalCheckRadius = sgPortal.add(new IntSetting.Builder()
        .name("check-radius")
        .description("How far around the overworld end of the portal, in chunks, to wait for and then count. Keep it inside the render distance -- chunks beyond it never load, so they would hold the wait open until it times out and then count as nothing.")
        .defaultValue(8)
        .min(1)
        .sliderMax(32)
        .build()
    );

    public final Setting<Double> portalLoadedFraction = sgPortal.add(new DoubleSetting.Builder()
        .name("loaded-fraction")
        .description("How much of that radius has to be loaded before the count is taken. Not quite 1 by default: the corners of the square sit outside a round render distance and may never arrive.")
        .defaultValue(0.95)
        .sliderRange(0.1, 1)
        .build()
    );

    public final Setting<Integer> portalClearanceChunks = sgPortal.add(new IntSetting.Builder()
        .name("portal-clearance-chunks")
        .description("How far the portal this errand builds has to be from the nearest portal already recorded, in nether chunks on each axis. A new nether portal looks for an overworld end within 128 blocks of where it maps to and takes an existing one if it finds it -- build inside somebody else's square and the account comes out at their portal instead of over the spot it meant to look at. The nearest chunk outside every such square is used instead. 0 builds at the marked chunk whatever is next to it.")
        .defaultValue(4)
        .min(0)
        .sliderMax(16)
        .build()
    );

    public final Setting<Integer> portalStepTimeout = sgPortal.add(new IntSetting.Builder()
        .name("step-timeout-seconds")
        .description("How long any one leg of the errand may take -- the flight to the marked chunk, the portal, the way back through -- before it is given up and the account logs off after all, which is what it would have done without the check.")
        .defaultValue(180)
        .min(10)
        .sliderMax(600)
        .build()
    );

    public final Setting<Integer> portalLoadTimeout = sgPortal.add(new IntSetting.Builder()
        .name("load-timeout-seconds")
        .description("How long to wait for the chunks on the other side before counting whatever has arrived.")
        .defaultValue(30)
        .min(1)
        .sliderMax(120)
        .build()
    );

    public final Setting<Integer> walkBackSeconds = sgPortal.add(new IntSetting.Builder()
        .name("walk-back-seconds")
        .description("How long the walk back to the portal may take when the step out ended somewhere else -- down a hole, in water -- before a portal of the account's own is built where it stands to get back to the nether.")
        .defaultValue(45)
        .min(5)
        .sliderMax(300)
        .build()
    );

    public final Setting<Double> walkOutSeconds = sgPortal.add(new DoubleSetting.Builder()
        .name("walk-out-seconds")
        .description("The longest the step out of the overworld portal may take before it turns round, in seconds: the walk onto the chosen block, the last of the distance to the middle of it, and the second the account then stands still there. The errand gives up rather than turning round still inside a portal that will not take it back.")
        .defaultValue(8)
        .min(0.1)
        .sliderMax(10)
        .build()
    );

    public PortalSkipDetector() {
        super(HighwayScanAddon.CATEGORY, "portal-skip-detector", "Reacts to signs that somebody came through a portal near the trail, and can go and look at the overworld side.");
    }

    public static PortalSkipDetector get() {
        return Modules.get().get(PortalSkipDetector.class);
    }

    private ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    //the readings' modules come on with the first tick: Meteor calls onActivate for every active
    //module at each world join from inside the loop that subscribes them
    private boolean armCompanionsNextTick = false;

    @Override
    public void onActivate() {
        armCompanionsNextTick = true;
    }

    private void armCompanions() {
        for (Class<? extends Module> type : List.of(ChunkDataManager.class, ChunkAnalysis.class, AreaAnalysis.class, EntityAnalysis.class)) {
            Module module = Modules.get().get(type);
            if (module != null && !module.isActive()) {
                module.toggle();
                chat.debug("[PortalSkipDetector] switched " + module.name + " on: the readings come from it");
            }
        }
    }

    @Override
    public void onDeactivate() {
        //whoever switched this off did not ask for the account to go on walking into a portal
        resetPortalCheck();
        huntWasActive = false;
        pendingSpot = null;
        pendingReason = null;
    }

    //--- which indicators may fire where -----------------------------------------------------------------

    /** Whether the account is in the nether past DEEP_NETHER_FROM on either axis. */
    public boolean inDeepNether() {
        if (mc.player == null || PlayerUtils.getDimension() != Dimension.Nether) return false;
        return Math.abs(mc.player.getX()) > DEEP_NETHER_FROM || Math.abs(mc.player.getZ()) > DEEP_NETHER_FROM;
    }

    //the indicators filter-in-deep-nether covers: the ones that read what has been built or spawned
    //nearby, which out there means nothing
    private static final EnumSet<Indicator> DEEP_NETHER_FILTERED = EnumSet.of(
        Indicator.HighSusLvl, Indicator.Surrounded, Indicator.Surrounded2, Indicator.VeryHighSusLvl, Indicator.ExtremelyHighSusLvl,
        Indicator.HighAmountOfEntities, Indicator.VeryHighAmountOfEntities,
        Indicator.HighLocalMobDensity, Indicator.SpawnlessArea,
        Indicator.SusLava, Indicator.SusBlocks,
        Indicator.HighAmountOfOnLavaEntities, Indicator.HighUpStrider,
        Indicator.ReturnPortalSpot, Indicator.HiddenPortalSpot);

    private boolean silenced(Indicator indicator) {
        if (deactivateOnHighway.get() && Reactions.onHighway()) return true;
        return DEEP_NETHER_FILTERED.contains(indicator) && filterInDeepNether.get() && inDeepNether();
    }

    /** What an indicator does if it fires here: its reaction setting, or Ignore where it is silenced or the module is off. */
    public Reaction reaction(Indicator indicator) {
        if (!isActive()) return Reaction.Ignore;
        if (silenced(indicator)) return Reaction.Ignore;
        return reactions.get(indicator).get();
    }

    /**
     * What an indicator adds to a chunk's level here: its weight setting under every reaction but
     * Ignore (WeightOnly included -- that is what it is for), 0 when set to Ignore or silenced, and
     * 0 for the level readings, which have no weight.
     */
    public int weight(Indicator indicator) {
        if (reaction(indicator) == Reaction.Ignore) return 0;
        Setting<Integer> weight = weights.get(indicator);
        return weight == null ? 0 : weight.get();
    }

    /** Whether the detection behind an indicator is worth running: it reacts. */
    public boolean enabled(Indicator indicator) {
        return reaction(indicator) != Reaction.Ignore;
    }

    /** An indicator that could not say where it fired is taken to have fired at the account's own chunk. */
    public void pingOrDc(Indicator indicator, String status) {
        pingOrDc(indicator, status, null);
    }

    /**
     * Answers an indicator that fired at a chunk. Ignore -- set, or forced by the highway or the deep
     * nether -- ends it before anything is done, the weight included. Otherwise first the weight goes
     * on the chunk's level (for the indicators whose weight is added on firing), then the reaction:
     * WeightOnly is done; a Mark writes the chunk up at its level and lets the level's own indicator
     * answer; anything else writes the chunk up as very suspicious and then chimes (Ping, or adaptive
     * mode with somebody at the keyboard), goes to look (Portal), or logs off.
     */
    public void pingOrDc(Indicator indicator, String status, ChunkPos where) {
        if (!isActive()) return;

        Reaction reaction = reaction(indicator);
        if (reaction == Reaction.Ignore) return;

        ChunkPos spot = where != null ? where : (mc.player != null ? mc.player.getChunkPos() : null);

        //a chunk the indicator names outside trail-follower's filter: not weighed, marked or reacted to;
        //a reading at the account's own position stands whatever the filter says about where it is
        if (TrailFollower.filteredOut("PortalSkipDetector", status, where)) return;

        //ground seen in the overworld is no suspicious spot any more, whatever fires at it
        if (spot != null && chunkData().dismissed(spot)) return;

        int weight = weight(indicator);
        if (spot != null && weight > 0 && indicator.weighing == Weighing.OnFire) addIndicatorWeight(spot, weight, indicator.id);
        if (reaction == Reaction.WeightOnly) return;

        if (reaction == Reaction.MarkHigh || reaction == Reaction.MarkVeryHigh || reaction == Reaction.MarkExtreme) {
            if (spot != null) markAtLevel(spot, markThreshold(reaction), status);
            return;
        }

        if (spot != null) markVerySuspicious(spot, status);

        if (reaction != Reaction.Ping && adaptiveMode.get() && Reactions.somebodyWatching()) {
            chat.important("[PortalSkipDetector] adaptive: somebody is at the keyboard, chiming rather than logging off.");
            reaction = Reaction.Ping;
        }

        switch (reaction) {
            case Ping -> {
                chat.important("[PortalSkipDetector] " + status + (spot != null ? " at " + spot : ""));
                Reactions.chime();
            }
            case Portal -> {
                //the logoff is not cancelled, only deferred: what the other side of a portal at the
                //marked chunk looks like decides it. With no errand possible from here, the logoff.
                if (!startPortalCheck(status, spot)) disconnect(status);
            }
            default -> disconnect(status);
        }
    }

    private int markThreshold(Reaction reaction) {
        return switch (reaction) {
            case MarkHigh -> highSusLvlThresh.get();
            case MarkVeryHigh -> veryHighSusLvlThresh.get();
            default -> extremelyHighSusLvlThresh.get();
        };
    }

    //=== the suspicion level =================================================================================

    /**
     * Writes a chunk's suspicion level. Reported, the level indicators react to it, and the rings
     * around it are asked whether this level closed one. A chunk seen in the overworld gets no level,
     * nor does one in or beside a portal: a portal is somebody having been here already, which
     * explains everything a level is built from.
     */
    public void putSusLvl(ChunkPos chunkPos, double val, boolean report) {
        ChunkDataManager chunkData = chunkData();
        if (chunkData.dismissed(chunkPos) || chunkData.portaled(chunkPos)) return;
        chunkData.putSusLvlValue(chunkPos, val);

        //a mark rather than a measurement: it counts towards the rings but answers for nothing
        if (!report) return;

        if (enabled(Indicator.ExtremelyHighSusLvl) && val > extremelyHighSusLvlThresh.get()) {
            pingOrDc(Indicator.ExtremelyHighSusLvl, "Extremely suspicious spot found", chunkPos);
        } else if (enabled(Indicator.VeryHighSusLvl) && val > veryHighSusLvlThresh.get()) {
            pingOrDc(Indicator.VeryHighSusLvl, "Very suspicious spot found", chunkPos);
        } else if (enabled(Indicator.HighSusLvl) && val > highSusLvlThresh.get()) {
            pingOrDc(Indicator.HighSusLvl, "Somewhat suspicious spot found", chunkPos);
        }

        reportSurroundedSuspicion(chunkPos, val);
    }

    /**
     * Writes a chunk up as somewhat suspicious without an indicator firing: ground that could not be
     * reached is a reading of its own but not a measurement, so nothing answers for it. A chunk
     * already at least that suspicious is left as measured.
     */
    public void markSuspicious(ChunkPos chunkPos, String why) {
        double level = highSusLvlThresh.get() + 1;
        if (chunkData().portaled(chunkPos) || chunkData().getSusLvl(chunkPos) >= level) return;

        putSusLvl(chunkPos, level, false);
        HighwayScanAddon.LOG.info("PortalSkipDetector: {} marked suspicious -- {}", chunkPos, why);
    }

    /**
     * Writes a chunk up as very suspicious because an indicator fired at it, unreported so the mark
     * does not answer for itself again. A chunk already over the threshold is left as measured.
     */
    public void markVerySuspicious(ChunkPos chunkPos, String why) {
        double threshold = veryHighSusLvlThresh.get();
        if (chunkData().portaled(chunkPos) || chunkData().getSusLvl(chunkPos) > threshold) return;

        putSusLvl(chunkPos, threshold + 1, false);
        HighwayScanAddon.LOG.info("PortalSkipDetector: {} marked very suspicious -- {}", chunkPos, why);
    }

    /**
     * Writes a chunk up past a threshold because an indicator set to a Mark reaction fired at it,
     * reported, so the level's own indicator answers for it. A chunk already past it is left alone.
     */
    public void markAtLevel(ChunkPos chunkPos, int threshold, String why) {
        if (chunkData().portaled(chunkPos) || chunkData().getSusLvl(chunkPos) > threshold) return;

        HighwayScanAddon.LOG.info("PortalSkipDetector: {} marked past level {} -- {}", chunkPos, threshold, why);
        putSusLvl(chunkPos, threshold + 1, true);
    }

    /**
     * Adds what an indicator that fired at a chunk weighs to the chunk's level, and keeps the
     * addition so area-analysis's next working out of the level still has it. Reported.
     */
    public void addIndicatorWeight(ChunkPos chunkPos, int weight, String indicator) {
        ChunkDataManager chunkData = chunkData();
        if (chunkData.portaled(chunkPos)) return;
        chunkData.putIndicatorWeight(chunkPos, chunkData.getIndicatorWeight(chunkPos) + weight);

        double level = Math.max(0, chunkData.getSusLvl(chunkPos)) + weight;
        HighwayScanAddon.LOG.info("PortalSkipDetector: {} +{} from {} -> level {}", chunkPos, weight, indicator, (int) level);

        putSusLvl(chunkPos, level, true);
    }

    /**
     * Whether every chunk of one ring around this one is suspicious. A chunk with nothing stored is
     * not, so a ring with a gap in it is no ring at all; old ground anywhere in the area explains the
     * ring by itself, so there is none then either.
     */
    private boolean surroundedBySuspicion(ChunkPos chunkPos, int radius, boolean diamond, boolean mayCountRings) {
        if (radius <= 0) return false;

        ChunkDataManager chunkData = chunkData();
        boolean asked = false;

        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (diamond && Math.abs(x) + Math.abs(z) > radius) continue;

                ChunkPos around = new ChunkPos(chunkPos.x + x, chunkPos.z + z);
                if (chunkData.oldTerrain(around)) return false;
                if (x == 0 && z == 0) continue;
                if (!suspiciousChunk(around, mayCountRings)) return false;

                asked = true;
            }
        }

        return asked;
    }

    //its own level over the somewhat threshold, or that with its own rings' weight on it -- one ring deep
    private boolean suspiciousChunk(ChunkPos chunkPos, boolean mayCountRings) {
        double own = chunkData().getSusLvl(chunkPos);
        if (own > highSusLvlThresh.get()) return true;

        return mayCountRings && own + surroundingWeight(chunkPos, false) > highSusLvlThresh.get();
    }

    /** The two rings with their weights, for reading levels straight off a region: the radar, and the skip modes. */
    public SusLevels ringsOver(double threshold) {
        return new SusLevels(threshold, surroundedRadius.get(), surroundedDiamond.get(), surroundedWeight.get(),
            surroundedRadius2.get(), surroundedDiamond2.get(), surroundedWeight2.get());
    }

    /** What the suspicion around a chunk adds to its own level: each closed ring its weight. */
    public double surroundingWeight(ChunkPos chunkPos) {
        return surroundingWeight(chunkPos, true);
    }

    private double surroundingWeight(ChunkPos chunkPos, boolean mayCountWeights) {
        double weight = 0;
        if (surroundedBySuspicion(chunkPos, surroundedRadius.get(), surroundedDiamond.get(), mayCountWeights)) weight += weight(Indicator.Surrounded);
        if (surroundedBySuspicion(chunkPos, surroundedRadius2.get(), surroundedDiamond2.get(), mayCountWeights)) weight += weight(Indicator.Surrounded2);
        return weight;
    }

    //the middles already reported, so a ring is announced once
    private final Set<ChunkPos> reportedSurrounded = ConcurrentHashMap.newKeySet();

    /**
     * Answers a ring that has just closed, for the surrounded indicators that are not set to Ignore.
     * The chunk in the middle is not the one being measured when the ring closes -- the last of its
     * neighbours is -- so the neighbourhood is asked as well.
     */
    private void reportSurroundedSuspicion(ChunkPos chunkPos, double val) {
        boolean inner = enabled(Indicator.Surrounded);
        boolean outer = enabled(Indicator.Surrounded2);
        if (!inner && !outer) return;

        //a level that is not suspicious cannot have closed any ring
        if (val <= highSusLvlThresh.get()) return;

        int innerRadius = surroundedRadius.get();
        int outerRadius = surroundedRadius2.get();
        int radius = Math.max(inner ? innerRadius : 0, outer ? outerRadius : 0);
        ChunkDataManager chunkData = chunkData();

        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                ChunkPos middle = new ChunkPos(chunkPos.x + x, chunkPos.z + z);
                if (chunkData.portaled(middle)) continue;

                //the wider one first: it is the stronger reading
                int closed = 0;
                if (outer && surroundedBySuspicion(middle, outerRadius, surroundedDiamond2.get(), true)) {
                    closed = outerRadius;
                } else if (inner && surroundedBySuspicion(middle, innerRadius, surroundedDiamond.get(), true)) {
                    closed = innerRadius;
                }

                if (closed == 0) continue;
                if (!reportedSurrounded.add(middle)) continue;

                pingOrDc(closed == outerRadius && outer ? Indicator.Surrounded2 : Indicator.Surrounded,
                    "Very suspicious spot found: every chunk within " + closed + " of " + middle + " is suspicious", middle);
                return;
            }
        }
    }

    /**
     * Where a portal goes for a suspicious spot, and what it covers: the chunks of each level inside
     * cover-radius of it, and how many suspicious chunks were in range at all.
     */
    public record PortalPick(ChunkPos chunk, int extreme, int very, int high, int total) {
        /** The higher level always decides: more extreme beats any number of very, more very any number of plain. */
        public long score() {
            return extreme * 1_000_000L + very * 1_000L + high;
        }

        public String describeCovered() {
            return extreme + " extremely, " + very + " very, " + high + " plain suspicious";
        }
    }

    //3 extreme, 2 very, 1 suspicious, 0 nothing
    private int susGrade(ChunkPos chunk) {
        double lvl = chunkData().getSusLvl(chunk);
        if (lvl > extremelyHighSusLvlThresh.get()) return 3;
        if (lvl > veryHighSusLvlThresh.get()) return 2;
        if (lvl > highSusLvlThresh.get()) return 1;
        return 0;
    }

    /**
     * The chunk a portal covers the most from, among those within radius chunks of center: its
     * overworld side loads the chunks round it, so one portal on the middle of a cluster looks at the
     * whole cluster. A spot is only considered where its cover takes in a very or extremely
     * suspicious chunk; ties go to the nearer spot.
     */
    public PortalPick bestPortalChunk(ChunkPos center, int radius, int coverRadius) {
        Map<ChunkPos, Integer> graded = new HashMap<>();
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                ChunkPos chunk = new ChunkPos(center.x + x, center.z + z);
                int grade = susGrade(chunk);
                if (grade > 0) graded.put(chunk, grade);
            }
        }
        if (graded.isEmpty()) return null;

        Set<ChunkPos> candidates = new HashSet<>();
        for (Map.Entry<ChunkPos, Integer> e : graded.entrySet()) {
            if (e.getValue() < 2) continue;
            for (int x = -coverRadius; x <= coverRadius; x++) {
                for (int z = -coverRadius; z <= coverRadius; z++) {
                    candidates.add(new ChunkPos(e.getKey().x + x, e.getKey().z + z));
                }
            }
        }
        if (candidates.isEmpty()) return null;

        PortalPick best = null;
        double bestDistance = Double.MAX_VALUE;
        for (ChunkPos c : candidates) {
            int extreme = 0, very = 0, high = 0;
            for (int x = -coverRadius; x <= coverRadius; x++) {
                for (int z = -coverRadius; z <= coverRadius; z++) {
                    Integer grade = graded.get(new ChunkPos(c.x + x, c.z + z));
                    if (grade == null) continue;
                    if (grade == 3) extreme++;
                    else if (grade == 2) very++;
                    else high++;
                }
            }
            PortalPick pick = new PortalPick(c, extreme, very, high, graded.size());
            double distance = Math.hypot(c.x - center.x, c.z - center.z);
            if (best == null || pick.score() > best.score() || (pick.score() == best.score() && distance < bestDistance)) {
                best = pick;
                bestDistance = distance;
            }
        }
        return best;
    }

    //=== the portal check =====================================================================================
    //
    //An indicator says something was here. Logging off answers that by leaving. The other answer is
    //to go and look: fly to the chunk that is marked, put a portal in at it, and see what the
    //overworld has at the other end. Too much old ground over there and it logs off with that in the
    //reason; too little and it walks back through and the trail follower picks the trail up again.

    private enum PortalStep {
        None,
        Flying,
        Portaling,
        Loading,
        WalkingOut,
        WalkingBack,
        PortalingBack,
        SteppingClear
    }

    private PortalStep portalStep = PortalStep.None;
    private int stepTicks = 0;

    /** Whether the portal errand is under way. */
    public boolean portalCheckRunning() {
        return portalStep != PortalStep.None;
    }

    //how near the flight has to have got, in chunks, before the rest is walked, and whether that
    //walk has been asked for
    private static final int PORTAL_WALK_IN_CHUNKS = 3;
    private boolean walkingOntoTarget = false;

    //what set the errand off, so the logoff at the end of it still says what it was about
    private String portalReason = "";
    private ChunkPos portalTarget = null;
    //what the portal on portalTarget covers -- what a rescan has to beat (PortalPick.score)
    private long portalScore = 0;
    private BlockPos overworldPortal = null;
    private boolean huntWasActive = false;

    //the scan's reach in chunks: scan-range, or trail-follower's close follow range when that is 0
    private int portalScanChunks() {
        if (portalScanRange.get() > 0) return portalScanRange.get();

        TrailFollower follower = TrailFollower.get();
        int range = follower == null ? 257
            : PlayerUtils.getDimension() == Dimension.Nether ? follower.maxFollowRange.get() : follower.maxFollowRangeOw.get();
        return Math.max(1, (int) Math.round(range / 16.0));
    }

    /**
     * Starts the errand, or says it cannot. False hands the decision back to pingOrDc, which logs
     * off: from the overworld there is no nether side to look at. True with one already running is
     * deliberate -- the flight to a marked chunk crosses more marked chunks.
     */
    private boolean startPortalCheck(String reason, ChunkPos spot) {
        if (portalStep != PortalStep.None) {
            chat.debug("[PortalSkipDetector] " + reason + " -- already looking at the other side, leaving this one");
            return true;
        }

        if (mc.player == null || mc.world == null) return false;
        if (PlayerUtils.getDimension() != Dimension.Nether) return false;

        //only just joined: whoever had the account before the disconnect is asked first
        if (PersistentState.holding()) {
            pendingReason = reason;
            pendingSpot = spot != null ? spot : mc.player.getChunkPos();
            pendingSince = mc.player.age;
            return true;
        }

        //on the way to somewhere a person sent it: no errand and no logoff -- the spot keeps its mark
        if (flyingToPlayerGoal()) {
            if (mc.player.age - playerGoalSaidAt > PLAYER_GOAL_SAY_TICKS) {
                playerGoalSaidAt = mc.player.age;
                chat.important("[PortalSkipDetector] " + reason + " -- on the way to a goal somebody set; no errand, the spot stays marked");
            }
            return true;
        }

        //1.12 ground, when the setting says no portal there: the account carries on
        if (noPortalOn112.get()) {
            ChunkDataManager chunks = chunkData();
            ChunkPos at = spot != null ? spot : mc.player.getChunkPos();
            boolean old = chunks.oldTerrain(at) || (chunks.getTerrainAge(at) == -1 && chunks.oldTerrain(mc.player.getChunkPos()));

            if (old) {
                chat.important("[PortalSkipDetector] " + reason + " -- on 1.12 ground, no portal there (no-portal-on-1.12); the spot stays marked");
                return true;
            }
        }

        //no errand without the obsidian for it; the spot stays marked for the next time
        int obsidian = InvUtils.find(Items.OBSIDIAN).count();
        if (obsidian < AutoPortal.OBSIDIAN_FOR_A_PORTAL) {
            chat.important("[PortalSkipDetector] " + reason + " -- only " + obsidian + " obsidian, a portal needs " + AutoPortal.OBSIDIAN_FOR_A_PORTAL + "; no errand, the spot stays marked");
            return true;
        }

        portalReason = reason;

        //not the nearest very suspicious chunk but the spot a portal covers the most of them from
        ChunkPos fired = spot != null ? spot : mc.player.getChunkPos();
        ChunkPos wanted = fired;
        portalScore = 1_000L;

        PortalPick pick = bestPortalChunk(mc.player.getChunkPos(), portalScanChunks(), portalCoverRadius.get());
        if (pick != null) {
            wanted = pick.chunk();
            portalScore = pick.score();

            if (pick.total() > 1 || !wanted.equals(fired)) {
                chat.debug("[PortalSkipDetector] a portal on " + wanted + " covers " + pick.describeCovered() + " chunks of the "
                    + pick.total() + " suspicious within " + portalScanChunks() + " chunks");
            }
        }

        portalTarget = clearOfPortals(wanted);
        walkingOntoTarget = false;

        //the trail follower would keep handing baritone goals of its own; it comes back at the end
        TrailFollower follower = TrailFollower.get();
        huntWasActive = follower != null && follower.isActive();
        if (huntWasActive) follower.toggle();

        chat.important("[PortalSkipDetector] " + reason + " -- flying to " + portalTarget + " to look at the other side");

        flyTo(portalTarget);

        portalStep = PortalStep.Flying;
        stepTicks = 0;

        return true;
    }

    //--- a goal somebody set comes first --------------------------------------------------------------

    private int playerGoalSaidAt = -100000;
    private static final int PLAYER_GOAL_SAY_TICKS = 20 * 30;

    /** Whether the account is on its way to somewhere a person sent it: the website's goal, or trail-follower's PlayerGoal mode. */
    private boolean flyingToPlayerGoal() {
        TrailFollower follower = TrailFollower.get();
        if (follower == null || !follower.isActive()) return false;

        if (follower.currentMode() == TrailFollower.FollowMode.PlayerGoal) return true;

        RemoteFoundation remote = RemoteFoundation.get();
        return !follower.ignoreWebsiteGoal.get() && remote != null && remote.remoteGoalHere() != null;
    }

    //--- the tick --------------------------------------------------------------------------------------------

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (armCompanionsNextTick && mc.player != null) {
            armCompanionsNextTick = false;
            armCompanions();
        }

        if (PersistentState.holding()) return;

        if (portalStep == PortalStep.None && pendingSpot != null && mc.player != null && mc.world != null) {
            if (mc.player.age - pendingSince > PENDING_GIVE_UP_TICKS) {
                chat.important("[PortalSkipDetector] the errand to " + pendingSpot + " waited ten minutes for a takeoff -- dropped");
                pendingSpot = null;
                pendingReason = null;
            } else if (mc.player.isGliding() && PlayerUtils.getDimension() == Dimension.Nether && mc.player.age - pendingSince > 40) {
                String reason = pendingReason;
                ChunkPos spot = pendingSpot;
                pendingSpot = null;
                pendingReason = null;
                chat.debug("[PortalSkipDetector] in the air again -- back to the errand");
                startPortalCheck(reason, spot);
            }
        }
        if (portalStep == PortalStep.None) return;

        if (mc.player == null || mc.world == null) {
            //the world went away mid-errand, and whatever this was is over
            resetPortalCheck();
            return;
        }

        //back in the nether, whatever overworld step the errand thought it was on: through, and what
        //is left is to step out of the portal it stands in
        if (overworldSideStep() && PlayerUtils.getDimension() == Dimension.Nether) enterSteppingClear();

        stepTicks++;

        switch (portalStep) {
            case Flying -> tickFlying();
            case Portaling -> tickPortaling();
            case Loading -> tickLoading();
            case WalkingOut -> tickWalkingOut();
            case PortalingBack -> tickPortalingBack();
            case SteppingClear -> tickSteppingClear();
            case WalkingBack -> tickWalkingBack();
            default -> {
            }
        }
    }

    private void tickFlying() {
        //already through: the marked chunk had a portal of its own, and the flight walked into it
        if (PlayerUtils.getDimension() == Dimension.Overworld) {
            enterLoading();
            return;
        }

        ChunkPos at = mc.player.getChunkPos();
        int chunksOff = Math.abs(at.x - portalTarget.x) + Math.abs(at.z - portalTarget.z);

        //On the ground with the target more than a walk away: baritone's elytra process does not take
        //off by itself, and with the follower off nothing else does. A jump, the glide packet a few
        //ticks later, the flight asked for again; after MAX_TAKEOFF_ATTEMPTS the follower gets the
        //account back to get it into the air by its own means -- see pendingSpot.
        if (chunksOff > PORTAL_WALK_IN_CHUNKS && takeoffStartedAt < 0 && mc.player.isOnGround() && !mc.player.isGliding()
            && stepTicks - lastTakeoffEndedAt >= TAKEOFF_ATTEMPT_GAP_TICKS) {
            if (takeoffAttempts >= MAX_TAKEOFF_ATTEMPTS) {
                handBackForTakeoff();
                return;
            }
            takeoffAttempts++;
            takeoffStartedAt = stepTicks;
            if (takeoffAttempts == 1) chat.debug("[PortalSkipDetector] on the ground on the way to " + portalTarget + " -- taking off");
            setPressed(mc.options.jumpKey, true);
        }

        if (takeoffStartedAt >= 0) {
            int since = stepTicks - takeoffStartedAt;
            if (since == 2) setPressed(mc.options.jumpKey, false);
            if (since == 6 && !mc.player.isOnGround()) {
                mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
            }
            if (since == 10) flyTo(portalTarget);

            if (mc.player.isGliding()) {
                if (flyingSince < 0) flyingSince = stepTicks;
                //airborne for real only once the elytra has stayed open a while
                if (stepTicks - flyingSince >= TAKEOFF_SUSTAINED_TICKS) {
                    takeoffStartedAt = -1;
                    takeoffAttempts = 0;
                    lastTakeoffEndedAt = stepTicks;
                    flyingSince = -1;
                } else {
                    if (timedOut(portalStepTimeout.get())) abandonPortalCheck("could not get to " + portalTarget);
                    return;
                }
            } else if (since >= TAKEOFF_ATTEMPT_TICKS || flyingSince >= 0) {
                //landed again, or the attempt ran out
                flyingSince = -1;
                takeoffStartedAt = -1;
                lastTakeoffEndedAt = stepTicks;
                if (takeoffAttempts == 1 || takeoffAttempts == MAX_TAKEOFF_ATTEMPTS) {
                    chat.debug("[PortalSkipDetector] takeoff " + takeoffAttempts + " of " + MAX_TAKEOFF_ATTEMPTS + " did not stay in the air at " + mc.player.getBlockPos().toShortString());
                }
            } else {
                if (timedOut(portalStepTimeout.get())) abandonPortalCheck("could not get to " + portalTarget);
                return;
            }
        }

        //Standing on the chunk itself, not one beside it: a chunk off here is eight chunks off on the
        //other side. The flight lands somewhere near; the last stretch is walked.
        if (chunksOff > 0 && chunksOff <= PORTAL_WALK_IN_CHUNKS && mc.player.isOnGround() && !mc.player.isGliding()) {
            if (!walkingOntoTarget || stepTicks % 100 == 0) {
                walkingOntoTarget = true;
                Pathing.pathTo(new Pathing.XZ(portalTarget.getCenterX(), portalTarget.getCenterZ()));
                chat.debug("[PortalSkipDetector] " + chunksOff + " chunk(s) short of " + portalTarget + " -- walking onto it");
            }

            if (timedOut(portalStepTimeout.get())) abandonPortalCheck("could not get onto " + portalTarget);
            return;
        }

        if (chunksOff == 0) {
            chat.debug("[PortalSkipDetector] on " + portalTarget + ", building a portal");
            Pathing.cancel();
            startAutoPortalFresh();

            portalStep = PortalStep.Portaling;
            stepTicks = 0;
            return;
        }

        //the scan again every rescan-seconds on the way: chunks written up since the errand began can
        //make a spot that covers more of them
        if (portalRescanSeconds.get() > 0 && stepTicks % (20 * portalRescanSeconds.get()) == 0 && !walkingOntoTarget) {
            PortalPick again = bestPortalChunk(mc.player.getChunkPos(), portalScanChunks(), portalCoverRadius.get());
            if (again != null && again.score() > portalScore) {
                ChunkPos better = clearOfPortals(again.chunk());
                if (!better.equals(portalTarget)) {
                    chat.debug("[PortalSkipDetector] " + better + " covers " + again.describeCovered() + " chunks now, more than "
                        + portalTarget + " -- flying there instead");
                    portalTarget = better;
                    flyTo(portalTarget);
                }
                portalScore = again.score();
            }
        }

        //asked again every five seconds: baritone's elytra process gives a flight up on its own account
        if (stepTicks % 100 == 0 && !walkingOntoTarget) flyTo(portalTarget);

        if (timedOut(portalStepTimeout.get())) abandonPortalCheck("could not get to " + portalTarget);
    }

    private void tickPortaling() {
        //auto-portal switches itself off once the frame is lit and it is walking in, so its going
        //quiet is not the end of this -- the dimension changing is
        if (PlayerUtils.getDimension() == Dimension.Overworld) {
            enterLoading();
            return;
        }

        AutoPortal building = Modules.get().get(AutoPortal.class);
        if (!building.isActive()) {
            //done or given up. On the ground with no portal under the feet for a while means the
            //account fell out of the frame, or short of it: back into a portal block in sight,
            //otherwise another portal from where it stands
            boolean inPortal = mc.world.getBlockState(mc.player.getBlockPos()).getBlock() == Blocks.NETHER_PORTAL;
            if (!inPortal && mc.player.isOnGround()) {
                portalingGroundTicks++;
                if (portalingGroundTicks == PORTALING_FALLEN_TICKS) {
                    BlockPos portalBlock = nearestPortalBlock();
                    if (portalBlock != null) {
                        chat.debug("[PortalSkipDetector] on the ground " + (PORTALING_FALLEN_TICKS / 20) + " s after the frame with the portal at "
                            + portalBlock.toShortString() + " in sight -- walking back into it");
                        Pathing.pathTo(new Pathing.Block(portalBlock));
                    } else if (portalRebuilds < MAX_PORTAL_REBUILDS) {
                        portalRebuilds++;
                        chat.debug("[PortalSkipDetector] on the ground with no portal in sight -- building another one here (" + portalRebuilds + " of " + MAX_PORTAL_REBUILDS + ")");
                        building.toggle();
                        stepTicks = 0;
                        portalingGroundTicks = 0;
                    }
                } else if (portalingGroundTicks > PORTALING_FALLEN_TICKS + 20 * 30 && portalRebuilds < MAX_PORTAL_REBUILDS) {
                    portalRebuilds++;
                    chat.debug("[PortalSkipDetector] still on the ground 30 s after walking back -- building another portal here (" + portalRebuilds + " of " + MAX_PORTAL_REBUILDS + ")");
                    Pathing.cancel();
                    building.toggle();
                    stepTicks = 0;
                    portalingGroundTicks = 0;
                }
            } else {
                portalingGroundTicks = 0;
            }
        }

        if (timedOut(portalStepTimeout.get())) abandonPortalCheck("no portal came of it");
    }

    private void tickLoading() {
        boolean loaded = ChunkLoading.loadedRatio(portalCheckRadius.get()) >= portalLoadedFraction.get();
        if (!loaded && !timedOut(portalLoadTimeout.get())) return;

        //1.12 terrain and already-generated chunks together: both are ground that was here before
        int[] counts = chunkData().countTrailChunksNear(mc.player.getX(), mc.player.getZ(), portalCheckRadius.get() * 16.0);
        int found = counts[0] + counts[1];

        if (found >= portalOldChunkThreshold.get()) {
            String reason = portalReason + " -- " + found + " old chunks through the portal at " + mc.player.getChunkPos();
            resetPortalCheck();
            huntWasActive = false;
            disconnect(reason);
            return;
        }

        chat.important("[PortalSkipDetector] " + found + " old chunks through the portal, under " + portalOldChunkThreshold.get() + " -- going back");

        portalStep = PortalStep.WalkingOut;
        stepTicks = 0;

        //picked fresh for this errand -- see pickStepOut()
        stepOutTo = null;
        stepOutFrom = null;
        centeredTicks = 0;

        //nothing of the flight is left pathing: from here to the nether is this module's own keys
        Pathing.cancel();
    }

    private void tickWalkingOut() {
        //carried away from the portal while stepping out -- down a hole, into water: the way back is
        //a walk, not a step. Water ends it at the first touch.
        if (mc.player.isTouchingWater() || (stepOutFrom != null && (Math.abs(mc.player.getY() - stepOutFrom.getY()) > 3
            || Math.hypot(stepOutFrom.getX() + 0.5 - mc.player.getX(), stepOutFrom.getZ() + 0.5 - mc.player.getZ()) > 6))) {
            chat.debug("[PortalSkipDetector] " + (mc.player.isTouchingWater() ? "stepped out into water" : "carried away from the portal while stepping out") + " -- going back");
            Pathing.cancel();
            releaseStepKeys();
            portalStep = PortalStep.WalkingBack;
            stepTicks = 0;
            return;
        }

        //one block out, stood on at the middle of it, by a yaw and the forward key
        if (atStepOutSpot()) {
            Pathing.cancel();
            releaseStepKeys();
            portalStep = PortalStep.WalkingBack;
            stepTicks = 0;
            return;
        }

        if (inStepOutSpot()) {
            centerOnStepOutSpot();
        } else {
            walkToStepOutSpot();
        }

        if (stepTicks >= walkOutSeconds.get() * 20) {
            //the way back is only a way back from outside the portal: the hitbox, not the feet
            if (!hitboxClearOfPortals()) {
                abandonPortalCheck("could not step out of the portal");
                return;
            }

            Pathing.cancel();
            releaseStepKeys();
            portalStep = PortalStep.WalkingBack;
            stepTicks = 0;
        }
    }

    private void tickPortalingBack() {
        //off with no portal around and not the obsidian for one is a build that never began
        if (!Modules.get().get(AutoPortal.class).isActive() && portalBlocksAround().isEmpty()
            && InvUtils.find(Items.OBSIDIAN).count() < AutoPortal.OBSIDIAN_FOR_A_PORTAL) {
            abandonPortalCheck("no portal of its own came of it -- not the obsidian to build one with");
            return;
        }

        //the frame is lit and auto-portal has handed over, but the account stands beside it on the
        //ground: two seconds of that hands the way in to the walk back, twice at the most
        if (!Modules.get().get(AutoPortal.class).isActive()
            && mc.world.getBlockState(mc.player.getBlockPos()).getBlock() != Blocks.NETHER_PORTAL
            && mc.player.isOnGround()) {
            BlockPos lit = nearestPortalBlock();

            if (lit != null && ++portalingBackGroundTicks >= PORTALING_BACK_GROUND_TICKS) {
                portalingBackGroundTicks = 0;

                if (portalingBackWalkIns >= MAX_PORTALING_BACK_WALK_INS) {
                    abandonPortalCheck("beside a lit portal it could not get into, " + MAX_PORTALING_BACK_WALK_INS + " times");
                    return;
                }

                portalingBackWalkIns++;
                enterWalkingBack(lit, "the portal at " + lit.toShortString() + " is lit but the account stands beside it on the ground -- walking in");
                return;
            }
        } else {
            portalingBackGroundTicks = 0;
        }

        if (timedOut(portalStepTimeout.get())) abandonPortalCheck("no portal of its own came of it either");
    }

    private void tickSteppingClear() {
        //Out of the nether portal, by hand: along the axis the portal's plane does not run on, until
        //the hitbox is a block clear of every portal block. Not before a portal block can be seen --
        //the chunk arrived in is not on the client the tick the dimension changes.
        if (PlayerUtils.getDimension() != Dimension.Nether) {
            //taken back through: out of this one and back in, the same as the first time
            chat.debug("[PortalSkipDetector] the portal took the account back to the " + PlayerUtils.getDimension() + " -- stepping out and back in again");
            releaseStepKeys();
            portalStep = PortalStep.WalkingOut;
            stepTicks = 0;
            stepOutTo = null;
            stepOutFrom = null;
            centeredTicks = 0;
            return;
        }

        if (!stepClearPortalSeen) {
            if (portalBlocksAround().isEmpty()) {
                releaseStepKeys();
                if (timedOut(portalLoadTimeout.get())) {
                    chat.debug("[PortalSkipDetector] no portal around after " + portalLoadTimeout.get() + "s in the nether -- handing back");
                    finishPortalCheck();
                }
                return;
            }

            //the walk's own clock starts here, not on arrival
            stepClearPortalSeen = true;
            stepTicks = 0;
        }

        if (hitboxClearOfPortals(STEP_CLEAR_MARGIN)) {
            releaseStepKeys();
            finishPortalCheck();
            return;
        }

        stepClearOfPortal();

        if (timedOut(portalStepTimeout.get())) {
            //handed back anyway: the other side has been looked at, and the follower has more ways out
            chat.debug("[PortalSkipDetector] still in the portal after " + portalStepTimeout.get() + "s -- handing back anyway");
            releaseStepKeys();
            finishPortalCheck();
        }
    }

    private void tickWalkingBack() {
        //the portal the step out left from, else the one the account arrived through, else whatever
        //portal block is in sight
        BlockPos back = stepOutFrom != null ? stepOutFrom : overworldPortal != null ? overworldPortal : nearestPortalBlock();
        if (back == null) {
            enterPortalingBack("no portal block known from " + mc.player.getBlockPos().toShortString());
            return;
        }

        //standing in the frame: hands off, or a key still held walks it out of the other side
        if (mc.world.getBlockState(mc.player.getBlockPos()).getBlock() == Blocks.NETHER_PORTAL) {
            if (walkingBackByBaritone) {
                walkingBackByBaritone = false;
                Pathing.cancel();
            }
            releaseStepKeys();
            mc.player.setVelocity(0, mc.player.getVelocity().y, 0);
            if (timedOut(portalStepTimeout.get())) enterPortalingBack("stood in the portal for " + portalStepTimeout.get() + " s and it never took");
            return;
        }

        double off = Math.hypot(back.getX() + 0.5 - mc.player.getX(), back.getZ() + 0.5 - mc.player.getZ());
        double drop = Math.abs(back.getY() - mc.player.getY());
        boolean inWater = mc.player.isTouchingWater();

        if (inWater || off > WALK_BACK_STEP_BLOCKS || drop > 1.5) {
            //not on the doorstep, or in the water: baritone's own goto to a portal block, asked again
            //only once it has stopped; after walk-back-seconds a portal of its own is built here
            setPressed(mc.options.forwardKey, false);
            boolean idle = !Pathing.isPathing() && !Pathing.getToBlockActive();
            if (!walkingBackByBaritone || (idle && stepTicks % 40 == 0)) {
                walkingBackByBaritone = true;
                Pathing.getToBlock(Blocks.NETHER_PORTAL);
                chat.debug("[PortalSkipDetector] " + (inWater ? "in the water, " : "") + (int) off + " blocks across and " + (int) drop
                    + " up or down from the portal -- baritone goes to the nearest portal block");
            }
            if (timedOut(walkBackSeconds.get())) enterPortalingBack("could not walk back to the portal in " + walkBackSeconds.get() + " s");
            return;
        }

        if (walkingBackByBaritone) {
            walkingBackByBaritone = false;
            Pathing.cancel();
        }

        //straight back in, by hand: the account stands at the middle of the block in front of the
        //portal, so the way in is one step forward -- a jump when the frame's floor is a block up
        setPressed(mc.options.sneakKey, false);
        faceTowards(back);
        setPressed(mc.options.forwardKey, true);
        setPressed(mc.options.jumpKey, back.getY() > mc.player.getY() + 0.6);

        if (timedOut(portalStepTimeout.get())) enterPortalingBack("could not get back through the portal in " + portalStepTimeout.get() + " s");
    }

    //the errand's own takeoff on the way to the target: how long one attempt is given, the gap
    //between two, how many before the follower gets the account back, and the attempt under way
    private static final int TAKEOFF_ATTEMPT_TICKS = 30;
    private static final int TAKEOFF_ATTEMPT_GAP_TICKS = 20;
    private static final int MAX_TAKEOFF_ATTEMPTS = 8;
    //how long the elytra has to stay open before a takeoff counts as one
    private static final int TAKEOFF_SUSTAINED_TICKS = 15;
    private int takeoffStartedAt = -1;
    private int lastTakeoffEndedAt = -1000;
    private int takeoffAttempts = 0;
    private int flyingSince = -1;
    //an errand handed back to the follower for the takeoff, started again once it is in the air
    private String pendingReason = null;
    private ChunkPos pendingSpot = null;
    private int pendingSince = 0;
    private static final int PENDING_GIVE_UP_TICKS = 20 * 600;

    /** The follower gets the account back to get it into the air; the errand waits in pendingSpot. */
    private void handBackForTakeoff() {
        chat.important("[PortalSkipDetector] " + MAX_TAKEOFF_ATTEMPTS + " takeoffs came to nothing -- the trail follower gets the account back to get it into the air; the errand to "
            + portalTarget + " waits for that");
        pendingReason = portalReason;
        pendingSpot = portalTarget;
        pendingSince = mc.player.age;
        resetPortalCheck();

        TrailFollower follower = TrailFollower.get();
        if (huntWasActive && follower != null && !follower.isActive()) follower.toggle();
        huntWasActive = false;
    }

    private static final double WALK_BACK_STEP_BLOCKS = 2.5;
    private boolean walkingBackByBaritone = false;
    //the ground time after auto-portal is done that counts as having fallen out of the frame, and
    //how many portals an errand may build again for it
    private static final int PORTALING_FALLEN_TICKS = 20 * 5;
    private static final int MAX_PORTAL_REBUILDS = 2;
    private int portalingGroundTicks = 0;
    private int portalRebuilds = 0;

    //the way back's frame lit with the account on the ground beside it
    private static final int PORTALING_BACK_GROUND_TICKS = 40;
    private static final int MAX_PORTALING_BACK_WALK_INS = 2;
    private int portalingBackGroundTicks = 0;
    private int portalingBackWalkIns = 0;

    //the walk into a portal block this knows of: baritone from further off, the forward key from the doorstep
    private void enterWalkingBack(BlockPos portal, String say) {
        stepOutFrom = new BlockPos(portal.getX(), portalFloorY(portal), portal.getZ());
        stepOutTo = null;
        walkingBackByBaritone = false;
        releaseStepKeys();
        Pathing.cancel();

        chat.debug("[PortalSkipDetector] " + say);

        portalStep = PortalStep.WalkingBack;
        stepTicks = 0;
    }

    /** The way back when the portal cannot be walked back into: a portal of the account's own, built where it stands. */
    private void enterPortalingBack(String why) {
        releaseStepKeys();
        Pathing.cancel();
        chat.debug("[PortalSkipDetector] " + why + " -- building a portal of its own here to get to the nether");
        startAutoPortalFresh();
        portalStep = PortalStep.PortalingBack;
        stepTicks = 0;
        walkingBackByBaritone = false;
    }

    //auto-portal on from a clean start: one already running is a leftover with another place in it
    private void startAutoPortalFresh() {
        AutoPortal autoPortal = Modules.get().get(AutoPortal.class);
        if (autoPortal.isActive()) autoPortal.toggle();
        autoPortal.toggle();
    }

    private void stopAutoPortal() {
        AutoPortal autoPortal = Modules.get().get(AutoPortal.class);
        if (autoPortal != null && autoPortal.isActive()) autoPortal.toggle();
    }

    private boolean overworldSideStep() {
        return portalStep == PortalStep.Loading
            || portalStep == PortalStep.WalkingOut
            || portalStep == PortalStep.WalkingBack
            || portalStep == PortalStep.PortalingBack;
    }

    /** Through, and standing in the portal on the nether side -- which is not somewhere to be handed back from. */
    private void enterSteppingClear() {
        stopAutoPortal();

        portalStep = PortalStep.SteppingClear;
        stepTicks = 0;
        stepClearWay = null;
        stepClearPortalSeen = false;

        releaseStepKeys();
        Pathing.cancel();
    }

    private boolean timedOut(int seconds) {
        return stepTicks > seconds * 20;
    }

    //far enough around to see the whole frame from just outside it
    private static final int PORTAL_LOOK = 4;

    private BlockPos nearestPortalBlock() {
        BlockPos nearest = null;
        double bestDistance = Double.MAX_VALUE;

        for (BlockPos pos : portalBlocksAround()) {
            double distance = Math.hypot(pos.getX() + 0.5 - mc.player.getX(), pos.getZ() + 0.5 - mc.player.getZ());
            if (distance < bestDistance) {
                bestDistance = distance;
                nearest = pos;
            }
        }

        return nearest;
    }

    private List<BlockPos> portalBlocksAround() {
        List<BlockPos> found = new ArrayList<>();
        BlockPos at = mc.player.getBlockPos();

        for (BlockPos pos : BlockPos.iterate(at.add(-PORTAL_LOOK, -PORTAL_LOOK, -PORTAL_LOOK), at.add(PORTAL_LOOK, PORTAL_LOOK, PORTAL_LOOK))) {
            if (mc.world.getBlockState(pos).getBlock() == Blocks.NETHER_PORTAL) found.add(pos.toImmutable());
        }

        return found;
    }

    //the step out: the block it goes to and the portal block that block is in front of, once per errand
    private BlockPos stepOutTo = null;
    private BlockPos stepOutFrom = null;

    //the middle of the block to within two hundredths
    private static final double CENTER_TOLERANCE = 0.02;
    //how long it stands on that middle before stepping back in
    private static final int CENTER_SETTLE_TICKS = 20;
    //the furthest the nudge onto the middle moves the account in one tick
    private static final double CENTER_STEP = 0.1;
    private int centeredTicks = 0;

    /**
     * Picks the block to step out onto and the portal block it stands in front of: one of the four
     * in front of the frame's two bottom blocks, along the axis the plane does not run on, at the
     * portal's floor height -- a block up or down only when none of the four is somewhere to stand.
     */
    private boolean pickStepOut() {
        BlockPos nearest = nearestPortalBlock();
        if (nearest == null) return false;

        Direction.Axis plane = portalPlaneAxis(nearest);
        if (plane == null) return false;

        Direction[] out = plane == Direction.Axis.X
            ? new Direction[]{Direction.NORTH, Direction.SOUTH}
            : new Direction[]{Direction.EAST, Direction.WEST};

        int floor = portalFloorY(nearest);

        for (int dy : new int[]{0, -1, 1}) {
            BlockPos best = null;
            BlockPos from = null;
            double bestDistance = Double.MAX_VALUE;

            for (BlockPos portal : portalBlocksAround()) {
                if (portal.getY() != floor) continue;
                if (Math.abs(portal.getX() - nearest.getX()) > 1) continue;
                if (Math.abs(portal.getZ() - nearest.getZ()) > 1) continue;

                for (Direction side : out) {
                    BlockPos candidate = portal.offset(side).up(dy);
                    if (!standableOutside(candidate)) continue;

                    double distance = Math.hypot(candidate.getX() + 0.5 - mc.player.getX(), candidate.getZ() + 0.5 - mc.player.getZ());
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = candidate;
                        from = portal;
                    }
                }
            }

            if (best != null) {
                stepOutTo = best;
                stepOutFrom = from;
                chat.debug("[PortalSkipDetector] stepping out onto " + best.toShortString() + ", in front of the portal at " + from.toShortString()
                    + (dy == 0 ? "" : " (" + (dy > 0 ? "a block up" : "a block down") + ")"));
                return true;
            }
        }

        return false;
    }

    private Direction.Axis portalPlaneAxis(BlockPos portal) {
        BlockState state = mc.world.getBlockState(portal);
        if (state.getBlock() != Blocks.NETHER_PORTAL) return null;
        if (!state.contains(NetherPortalBlock.AXIS)) return null;
        return state.get(NetherPortalBlock.AXIS);
    }

    private int portalFloorY(BlockPos portal) {
        BlockPos at = portal;
        while (mc.world.getBlockState(at.down()).getBlock() == Blocks.NETHER_PORTAL) at = at.down();
        return at.getY();
    }

    //two blocks of room with something solid under them, no portal and no water in either
    private boolean standableOutside(BlockPos pos) {
        if (mc.world.getBlockState(pos).getBlock() == Blocks.NETHER_PORTAL) return false;
        if (mc.world.getBlockState(pos.up()).getBlock() == Blocks.NETHER_PORTAL) return false;
        if (!mc.world.getBlockState(pos.down()).isSolidBlock(mc.world, pos.down())) return false;
        if (!mc.world.getFluidState(pos).isEmpty() || !mc.world.getFluidState(pos.up()).isEmpty()) return false;

        return mc.world.getBlockState(pos).getCollisionShape(mc.world, pos).isEmpty()
            && mc.world.getBlockState(pos.up()).getCollisionShape(mc.world, pos.up()).isEmpty();
    }

    private void walkToStepOutSpot() {
        if (stepOutTo == null && !pickStepOut()) {
            //nothing in front of the portal to stand in: hold a direction and hope
            setPressed(mc.options.forwardKey, true);
            return;
        }

        faceTowards(stepOutTo);
        setPressed(mc.options.jumpKey, stepOutTo.getY() > mc.player.getBlockPos().getY());
        setPressed(mc.options.sneakKey, false);
        setPressed(mc.options.forwardKey, true);
    }

    /**
     * Puts the account on the middle of the block it stepped out onto, and holds it there: walked out
     * of the portal while still touching it, moved onto the middle once clear (never by more than is
     * left, so it cannot overshoot), and held still there for a second.
     */
    private void centerOnStepOutSpot() {
        faceTowards(stepOutTo);

        if (!hitboxClearOfPortals()) {
            centeredTicks = 0;
            setPressed(mc.options.jumpKey, false);
            setPressed(mc.options.sneakKey, false);
            setPressed(mc.options.forwardKey, true);
            return;
        }

        releaseStepKeys();

        double dx = stepOutTo.getX() + 0.5 - mc.player.getX();
        double dz = stepOutTo.getZ() + 0.5 - mc.player.getZ();
        double away = Math.hypot(dx, dz);

        if (away > CENTER_TOLERANCE) {
            centeredTicks = 0;
            double step = Math.min(CENTER_STEP, away);
            mc.player.setVelocity(dx / away * step, mc.player.getVelocity().y, dz / away * step);
            return;
        }

        mc.player.setVelocity(0, mc.player.getVelocity().y, 0);
        centeredTicks++;
    }

    //which way out of the portal the step is going, and the tick it was settled on
    private Direction stepClearWay = null;
    private int stepClearPickedAt = 0;
    //whether a portal block has been seen since the account arrived
    private boolean stepClearPortalSeen = false;
    //how long one way out is given before the other is tried
    private static final int STEP_CLEAR_FLIP_TICKS = 60;

    private void stepClearOfPortal() {
        if (stepClearWay == null) {
            stepClearWay = wayOutOfPortal();
            stepClearPickedAt = stepTicks;
            if (stepClearWay != null) chat.debug("[PortalSkipDetector] out of the portal: walking " + stepClearWay.asString());
        }

        if (stepClearWay == null) {
            //nothing to read a direction off: hold the one the account is facing
            setPressed(mc.options.forwardKey, true);
            return;
        }

        if (stepTicks - stepClearPickedAt > STEP_CLEAR_FLIP_TICKS) {
            stepClearWay = stepClearWay.getOpposite();
            stepClearPickedAt = stepTicks;
            chat.debug("[PortalSkipDetector] still in the portal -- trying the other side of it");
        }

        faceDirection(stepClearWay);
        setPressed(mc.options.jumpKey, stepUpAhead(stepClearWay));
        //no crouch: walking off the edge is allowed here
        setPressed(mc.options.sneakKey, false);
        setPressed(mc.options.forwardKey, true);
    }

    private void faceDirection(Direction way) {
        mc.player.setYaw((float) Math.toDegrees(Math.atan2(-way.getOffsetX(), way.getOffsetZ())));
    }

    private boolean stepUpAhead(Direction way) {
        BlockPos ahead = mc.player.getBlockPos().offset(way);
        if (mc.world.getBlockState(ahead).getCollisionShape(mc.world, ahead).isEmpty()) return false;

        return mc.world.getBlockState(ahead.up()).getCollisionShape(mc.world, ahead.up()).isEmpty()
            && mc.world.getBlockState(ahead.up(2)).getCollisionShape(mc.world, ahead.up(2)).isEmpty();
    }

    /** Which way out of the portal to walk: the facing way along the free axis first, the other only when it has room and the facing one has none. */
    private Direction wayOutOfPortal() {
        BlockPos portal = nearestPortalBlock();
        if (portal == null) return null;

        Direction.Axis plane = portalPlaneAxis(portal);
        if (plane == null) return null;

        Direction[] out = plane == Direction.Axis.X
            ? new Direction[]{Direction.NORTH, Direction.SOUTH}
            : new Direction[]{Direction.EAST, Direction.WEST};

        Direction facing = mc.player.getHorizontalFacing();
        Direction first = facing == out[0] || facing == out[1] ? facing : out[0];
        Direction second = first.getOpposite();

        BlockPos feet = mc.player.getBlockPos();
        if (roomToStepInto(feet.offset(first))) return first;
        if (roomToStepInto(feet.offset(second))) return second;
        return first;
    }

    private boolean roomToStepInto(BlockPos pos) {
        if (mc.world.getBlockState(pos).getBlock() == Blocks.NETHER_PORTAL) return false;
        if (mc.world.getBlockState(pos.up()).getBlock() == Blocks.NETHER_PORTAL) return false;

        return mc.world.getBlockState(pos).getCollisionShape(mc.world, pos).isEmpty()
            && mc.world.getBlockState(pos.up()).getCollisionShape(mc.world, pos.up()).isEmpty();
    }

    private void releaseStepKeys() {
        setPressed(mc.options.forwardKey, false);
        setPressed(mc.options.sneakKey, false);
        setPressed(mc.options.jumpKey, false);
    }

    private boolean inStepOutSpot() {
        return stepOutTo != null && mc.player.isOnGround() && mc.player.getBlockPos().equals(stepOutTo);
    }

    /** Out of the portal: on the ground, in the chosen block, on the middle of it, hitbox clear, for a second. */
    private boolean atStepOutSpot() {
        if (!inStepOutSpot()) return false;
        if (Math.hypot(stepOutTo.getX() + 0.5 - mc.player.getX(), stepOutTo.getZ() + 0.5 - mc.player.getZ()) > CENTER_TOLERANCE) return false;
        if (!hitboxClearOfPortals()) return false;
        return centeredTicks >= CENTER_SETTLE_TICKS;
    }

    //a portal takes an entity whose box touches it, whatever block its feet are in
    private boolean hitboxClearOfPortals() {
        return hitboxClearOfPortals(0);
    }

    private boolean hitboxClearOfPortals(double margin) {
        Box box = mc.player.getBoundingBox();
        for (BlockPos portal : portalBlocksAround()) {
            if (box.intersects(new Box(portal).expand(margin, 0, margin))) return false;
        }
        return true;
    }

    //how far clear of the frame the step out on the nether side goes
    private static final double STEP_CLEAR_MARGIN = 1;

    private void faceTowards(BlockPos pos) {
        if (pos == null) return;

        double dx = pos.getX() + 0.5 - mc.player.getX();
        double dz = pos.getZ() + 0.5 - mc.player.getZ();
        //standing on it: there is no direction to face
        if (Math.abs(dx) < 1e-4 && Math.abs(dz) < 1e-4) return;

        mc.player.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
    }

    //through to the overworld: the portal to come back through is noted while the account still stands in it
    private void enterLoading() {
        Pathing.cancel();
        stopAutoPortal();
        overworldPortal = portalNear(mc.player.getBlockPos());

        chat.debug("[PortalSkipDetector] through to the overworld at " + mc.player.getChunkPos() + ", waiting for the chunks");

        portalStep = PortalStep.Loading;
        stepTicks = 0;
    }

    private BlockPos portalNear(BlockPos around) {
        if (mc.world.getBlockState(around).getBlock() == Blocks.NETHER_PORTAL) return around;

        for (BlockPos pos : BlockPos.iterateOutwards(around, 4, 4, 4)) {
            if (mc.world.getBlockState(pos).getBlock() == Blocks.NETHER_PORTAL) return pos.toImmutable();
        }

        //none found: where the account came out is the best guess there is
        return around;
    }

    /**
     * The nearest chunk to the one worth looking at that is clear of the portals already recorded,
     * searched outward a ring at a time, or that chunk itself when it already is.
     */
    private ChunkPos clearOfPortals(ChunkPos wanted) {
        int clearance = portalClearanceChunks.get();
        if (clearance <= 0) return wanted;

        int reach = clearance * 3;
        List<ChunkPos> portals = chunkData().portalsNear(wanted, reach + clearance);

        if (!tooCloseToAPortal(wanted, portals, clearance)) return wanted;

        for (int ring = 1; ring <= reach; ring++) {
            for (int x = -ring; x <= ring; x++) {
                for (int z = -ring; z <= ring; z++) {
                    if (Math.max(Math.abs(x), Math.abs(z)) != ring) continue;

                    ChunkPos candidate = new ChunkPos(wanted.x + x, wanted.z + z);
                    if (tooCloseToAPortal(candidate, portals, clearance)) continue;

                    chat.debug("[PortalSkipDetector] " + wanted + " is inside " + clearance + " chunks of a portal -- building at " + candidate + " instead");
                    return candidate;
                }
            }
        }

        chat.debug("[PortalSkipDetector] nothing within " + reach + " chunks of " + wanted + " is clear of a portal -- building there anyway");
        return wanted;
    }

    private boolean tooCloseToAPortal(ChunkPos chunk, List<ChunkPos> portals, int clearance) {
        for (ChunkPos portal : portals) {
            if (Math.abs(portal.x - chunk.x) < clearance && Math.abs(portal.z - chunk.z) < clearance) return true;
        }
        return false;
    }

    private void flyTo(ChunkPos chunk) {
        if (PlayerUtils.getDimension() == Dimension.Nether) {
            Pathing.elytraTo(chunk.getCenterX(), chunk.getCenterZ());
        } else {
            Pathing.pathTo(new Pathing.XZ(chunk.getCenterX(), chunk.getCenterZ()));
        }
    }

    //--- across a disconnect ---------------------------------------------------------------------------------

    /** Whether there is an errand, or one waiting for a takeoff. */
    public boolean errandUnderWay() {
        return portalStep != PortalStep.None || pendingSpot != null;
    }

    /** What {@link PersistentState} keeps: the errand, and the one waiting for a takeoff. Null with neither. */
    public JsonObject saveState() {
        if (!isActive() || !errandUnderWay()) return null;

        JsonObject o = new JsonObject();
        o.addProperty("step", portalStep.name());
        if (portalStep != PortalStep.None) {
            o.addProperty("reason", portalReason);
            StateJson.put(o, "target", portalTarget);
            o.addProperty("score", portalScore);
            StateJson.put(o, "overworldPortal", overworldPortal);
            StateJson.put(o, "stepOutFrom", stepOutFrom);
            o.addProperty("rebuilds", portalRebuilds);
            o.addProperty("huntWasActive", huntWasActive);
        }
        if (pendingSpot != null) {
            StateJson.put(o, "pendingSpot", pendingSpot);
            o.addProperty("pendingReason", pendingReason);
        }
        return o;
    }

    /**
     * Back from a disconnect in the middle of an errand: carried on with from the dimension the account
     * is in now, which is what says how far it got. The trail follower stays off until the errand hands
     * it back, as it would have. Carried off -- a death, a teleport -- or in the end, the errand is
     * dropped and the follower goes back on now. A build auto-portal was on for the errand, switched off
     * with it as the world was left, is switched back on to get its own state back. Says what was picked
     * up, or null.
     */
    public String resumeState(JsonObject o, boolean carriedOff, boolean wasBuilding) {
        ChunkPos waiting = StateJson.chunkPos(o, "pendingSpot");
        if (waiting != null && !carriedOff) {
            pendingSpot = waiting;
            pendingReason = StateJson.string(o, "pendingReason");
            pendingSince = mc.player.age;
        }

        PortalStep saved = StateJson.constant(o, "step", PortalStep.class, PortalStep.None);
        if (saved == PortalStep.None) return pendingSpot == null ? null : "the errand to " + pendingSpot + " waits for a takeoff again";

        pendingSpot = null;
        pendingReason = null;

        TrailFollower follower = TrailFollower.get();
        huntWasActive = StateJson.bool(o, "huntWasActive");
        portalReason = StateJson.string(o, "reason");
        portalTarget = StateJson.chunkPos(o, "target");
        portalScore = (long) StateJson.number(o, "score", 0);
        portalRebuilds = StateJson.integer(o, "rebuilds", 0);

        Dimension here = PlayerUtils.getDimension();
        if (carriedOff || here == Dimension.End || portalTarget == null) {
            stopAutoPortal();
            boolean huntBack = huntWasActive;
            resetPortalCheck();
            huntWasActive = false;
            if (huntBack && follower != null && !follower.isActive()) follower.toggle();
            return "the portal errand is dropped, the account is somewhere else" + (huntBack ? " -- trail-follower back on" : "");
        }

        if (follower != null && follower.isActive()) follower.toggle();

        AutoPortal autoPortal = Modules.get().get(AutoPortal.class);
        boolean buildsHere = saved == (here == Dimension.Nether ? PortalStep.Portaling : PortalStep.PortalingBack);
        if (wasBuilding && buildsHere && !autoPortal.isActive()) autoPortal.toggle();

        if (here == Dimension.Nether) {
            switch (saved) {
                case Flying -> {
                    portalStep = PortalStep.Flying;
                    flyTo(portalTarget);
                }
                //auto-portal builds on with its own state; done or gone, tickPortaling looks for what is left of it
                case Portaling -> portalStep = PortalStep.Portaling;
                //it had been through, or was on its way back: what is left is to step out of the portal
                default -> enterSteppingClear();
            }
        } else {
            overworldPortal = StateJson.blockPos(o, "overworldPortal");
            BlockPos from = StateJson.blockPos(o, "stepOutFrom");

            switch (saved) {
                //through while it was away, or not finished counting
                case Flying, Portaling, Loading -> {
                    BlockPos portal = overworldPortal;
                    enterLoading();
                    if (portal != null) overworldPortal = portal;
                }
                case PortalingBack -> {
                    if (autoPortal.isActive() || nearestPortalBlock() != null) portalStep = PortalStep.PortalingBack;
                    else enterPortalingBack("back from a disconnect on the way home");
                }
                //stepped out from where it stands, with the block picked afresh
                case WalkingOut -> portalStep = PortalStep.WalkingOut;
                case SteppingClear -> portalStep = PortalStep.SteppingClear;
                default -> {
                    stepOutFrom = from;
                    portalStep = PortalStep.WalkingBack;
                }
            }
        }

        stepTicks = 0;
        return "the portal errand to " + portalTarget + " goes on with " + portalStep + (huntWasActive ? ", trail-follower off until it is done" : "");
    }

    /** clear-state: the errand is ended, the one waiting as well. Says what was, or null. */
    public String clearErrand() {
        if (!errandUnderWay()) return null;

        String was = portalStep != PortalStep.None ? "the portal errand to " + portalTarget + " ended at " + portalStep : "the errand waiting for a takeoff dropped";
        if (portalStep != PortalStep.None && huntWasActive) was += ", trail-follower left off";

        resetPortalCheck();
        huntWasActive = false;
        pendingSpot = null;
        pendingReason = null;
        return was;
    }

    //back in the nether with nothing worth logging off for: the follower goes back on
    private void finishPortalCheck() {
        chat.important("[PortalSkipDetector] back in the nether, following the trail again");

        boolean huntBack = huntWasActive;
        resetPortalCheck();
        huntWasActive = false;

        TrailFollower follower = TrailFollower.get();
        if (huntBack && follower != null && !follower.isActive()) follower.toggle();
    }

    //the errand got stuck: log off, which is what would have happened without the check
    private void abandonPortalCheck(String why) {
        String reason = portalReason + " -- " + why;
        resetPortalCheck();
        huntWasActive = false;
        disconnect(reason);
    }

    private void resetPortalCheck() {
        //a build the errand asked for ends with the errand
        if (portalStep == PortalStep.Portaling || portalStep == PortalStep.PortalingBack) stopAutoPortal();
        if (portalStep != PortalStep.None && mc.player != null) Pathing.cancel();

        portalStep = PortalStep.None;
        stepTicks = 0;
        walkingOntoTarget = false;
        portalTarget = null;
        portalScore = 0;
        overworldPortal = null;
        stepOutTo = null;
        stepOutFrom = null;
        stepClearWay = null;
        stepClearPortalSeen = false;
        centeredTicks = 0;
        walkingBackByBaritone = false;
        portalingGroundTicks = 0;
        portalRebuilds = 0;
        portalingBackGroundTicks = 0;
        portalingBackWalkIns = 0;
        takeoffStartedAt = -1;
        lastTakeoffEndedAt = -1000;
        takeoffAttempts = 0;
        flyingSince = -1;

        if (mc.player != null) releaseStepKeys();
    }

    private static void setPressed(KeyBinding key, boolean pressed) {
        key.setPressed(pressed);
        Input.setKeyState(key, pressed);
    }

    private void disconnect(String reason) {
        chat.important("[PortalSkipDetector] LOGOUT: " + reason);
        Reactions.logOff(this, "PortalSkipDetector", reason);
    }

    @Override
    public String getInfoString() {
        return portalStep == PortalStep.None ? null : portalStep.name();
    }
}
