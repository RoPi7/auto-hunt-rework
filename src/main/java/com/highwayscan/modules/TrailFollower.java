package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.CheckoutRoute;
import com.highwayscan.data.SkipPlanner;
import com.highwayscan.data.SkipRoute;
import com.highwayscan.data.TrailGoals;
import com.highwayscan.modules.elytrafly.AddonElytraFly;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.utils.ElytraOpen;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.Heading;
import com.highwayscan.utils.LavaEscape;
import com.highwayscan.utils.PersistentState;
import com.highwayscan.utils.StateJson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import meteordevelopment.meteorclient.events.game.ReceiveMessageEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.widgets.WWidget;
import meteordevelopment.meteorclient.gui.widgets.containers.WHorizontalList;
import meteordevelopment.meteorclient.gui.widgets.pressable.WButton;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.combat.AutoEXP;
import meteordevelopment.meteorclient.systems.modules.combat.AutoTotem;
import meteordevelopment.meteorclient.systems.modules.combat.KillAura;
import meteordevelopment.meteorclient.systems.modules.misc.AutoReconnect;
import meteordevelopment.meteorclient.systems.modules.player.AutoEat;
import meteordevelopment.meteorclient.systems.modules.player.AutoGap;
import meteordevelopment.meteorclient.utils.misc.input.Input;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.meteorclient.utils.world.TickRate;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Blocks;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.s2c.play.EntityDamageS2CPacket;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The trail follower: the old AutoStashHunt without its highway scan, which is highway-scan's now.
 *
 * The account flies after the trail goals the chunk analysis writes -- the recent, 1.12 or ancient
 * trail, per dimension -- picking each time the goal best in line with the way it is heading within
 * follow range. Nothing in range: the nearest goal within max-backtrack-range is flown to
 * (Backtracking); nothing there either and the account is lost, which logs off, stands, or flies off
 * at a random heading until there is something to follow again. A goal passed behind the account is
 * investigated: flown to and followed goal by goal, then back to where the account turned aside.
 *
 * Skip and SkipNew fly the overworld over what the nether data says is worth a look, along a planned
 * route: see SkipFlight.
 *
 * Beside the trail modes: PlayerGoal (a fixed goal), Area (the recent trail's goals nearest a
 * centre), Spiral and Grid (patterns round a centre), Line (a line from the settings), Passive and
 * Stay. The website's goal, set through the remote foundation, takes over from every mode.
 *
 * In the nether Baritone's elytra process flies, and the follower takes off for it; elsewhere the
 * addon's elytra fly in Pitch40, steered at the goal. The old hunt's stuck handling is in
 * TrailUnstuck, which this drives: the stuck check, the walks to somewhere with room to take off
 * from, the digs, the enclosure escape and the takeoff's refusals; too little ground covered for
 * minutes on end logs off (hardstuck-guard). better-auto-log is armed with the run, and every logoff
 * goes through the remote foundation.
 */
public class TrailFollower extends Module {
    public final SettingGroup sgGeneral = settings.getDefaultGroup();
    public final SettingGroup sgFollowing = settings.createGroup("Following");
    public final SettingGroup sgInvestigate = settings.createGroup("Investigate");
    public final SettingGroup sgExploreAreas = settings.createGroup("Explore areas");
    public final SettingGroup sgSkip = settings.createGroup("Skip");
    public final SettingGroup sgArea = settings.createGroup("Player goal, area, spiral, grid");
    public final SettingGroup sgLine = settings.createGroup("Line");
    public final SettingGroup sgFilter = settings.createGroup("Filter");
    public final SettingGroup sgPriority = settings.createGroup("Priority");
    public final SettingGroup sgStuck = settings.createGroup("Stuck handling");
    public final SettingGroup sgSupplies = settings.createGroup("Supplies");
    public final SettingGroup sgSafety = settings.createGroup("Safety");
    public final SettingGroup sgCompanions = settings.createGroup("Companion modules");

    //how many ticks a shortage has to stand before the follower acts on it, and how long after the
    //last rocket a regear may start
    private static final int SHORTAGE_TICKS = 20;
    private static final int REGEAR_DELAY_AFTER_ROCKET = 30;

    //kill aura comes on for a hit below this speed, and goes off this long after the last hit
    private static final double KILL_AURA_MAX_SPEED_KMH = 20;
    private static final int KILL_AURA_OFF_AFTER_TICKS = 20 * 5;

    //how near, in chunks (taxicab), a goal counts as reached: in the nether, elsewhere, the first
    //goal of an investigation in the nether, the way back from an investigation, and a spiral's corner
    private static final int GOAL_REACHED_CHUNKS_NETHER = 10;
    private static final int INVESTIGATE_REACHED_CHUNKS_NETHER = 3;
    private static final int GOAL_REACHED_CHUNKS_OVERWORLD = 13;
    //a phase trail is a run of goals, most of them in view already: one counts as reached where
    //chunk-analysis takes the goals off around the account, not from further away
    private static final int GOAL_REACHED_CHUNKS_PHASE = 5;
    private static final int RETURN_REACHED_CHUNKS = 3;
    private static final int SPIRAL_REACHED_CHUNKS = 7;

    //strict-travel-dir with average-travel-dir: a bearing further off the travel-dir setting than this
    //counts as the setting, and the average bends at most so far from it -- never round the other way
    private static final double STRICT_BEARING_MAX_OFF = 90;
    private static final double STRICT_AVERAGE_MAX_BEND = 45;

    //a PickRandom run's goal: far enough down the heading not to be reached between two decisions,
    //and inside the world wherever it set off from
    private static final int LOST_TRAVEL_DISTANCE = 10_000;
    private static final int WORLD_EDGE = 29_000_000;

    //while a skip route is being planned: the ticks between two looks whether it is there, and how far
    //ahead, in blocks, an account in the air is sent meanwhile
    private static final int SKIP_PLANNING_TICKS = 5;
    private static final int SKIP_PLANNING_AHEAD = 1000;

    //the same goal picked this many times in the last few decisions is one the account cannot get
    //at: it is set aside
    private static final int SAME_GOAL_LIMIT = 3;
    private static final int LAST_GOALS = 8;
    //the line in the nether: how often a goal may have come back, of how many choices, before it is
    //held; how far ahead a held goal lies at least, and how near it counts as reached, in chunks
    private static final int LINE_SAME_GOAL_LIMIT = 3;
    private static final int LINE_LAST_GOALS = 60;
    private static final int LINE_HOLD_MIN_CHUNKS = 8;
    private static final int LINE_HOLD_REACHED_CHUNKS = 5;

    //a world comes a moment before its inventory does
    private static final int JOIN_GRACE_TICKS = 20 * 4;
    private static final int EMPTY_INVENTORY_GRACE_TICKS = 20 * 15;

    //the takeoff for Baritone's elytra: a jump, and the elytra opened on the way down
    private static final int JUMP_RETRY_TICKS = 20;
    private static final int OPEN_WINDOW_TICKS = 20;
    private static final int OPEN_RETRY_TICKS = 3;
    //how long Baritone's elytra process may stay idle before it is asked again for the same goal
    private static final int ELYTRA_RESTART_TICKS = 40;
    //how long after Baritone failed to plan the flight it is asked again, in the air
    private static final int ELYTRA_REPLAN_TICKS = 5;
    private int replanSaidAt = Integer.MIN_VALUE / 2;

    // General

    public enum FollowMode { Recent, Old, OldUnfollowed, Ancient, Phase, PlayerGoal, Area, Spiral, Grid, Line, Skip, SkipNew, Passive, Stay }

    public enum LostBehaviour { LogOff, Stay, PickRandom, NextPrio }

    //Stuck: the stuck check's soft stuck, which the next decision turns back into Following
    public enum Status { Following, Backtracking, Investigating, ExploreArea, Lost, Stuck }

    public enum GridDirection { Positive, Negative }

    public final Setting<FollowMode> netherFollowMode = sgGeneral.add(new EnumSetting.Builder<FollowMode>()
        .name("nether-follow-mode")
        .description("What to follow in the nether. Recent, Old and Ancient: the trail goals of the recent, 1.12 or ancient trail. OldUnfollowed: the 1.12 goals on ground nobody had loaded since 1.19 -- a 1.12 trail nobody has followed. Phase: phase trails, where they were found and where they are predicted to go on (chunk-analysis's Edge scan group). PlayerGoal: player-goal-x/z. Area: the recent trail's goals nearest area-x/z. Spiral, Grid: patterns round area-x/z. Line: the line of the Line group. Passive: no decisions, only the website's goal. Stay: stand. Skip and SkipNew are for the overworld; here they follow the recent trail. increase-priority (Priority group) follows priority levels instead.")
        .defaultValue(FollowMode.Recent)
        .build()
    );

    public final Setting<FollowMode> overworldFollowMode = sgGeneral.add(new EnumSetting.Builder<FollowMode>()
        .name("overworld-follow-mode")
        .description("What to follow in the overworld and the end; the same choices as nether-follow-mode, and the two skip modes, which fly the overworld over what the nether data holds and has not been seen here yet. SkipNew: the suspicious spots, checkout spots and trail centres chosen in the Skip group. Skip: the middles of 1.12 areas. In the end both follow the recent trail.")
        .defaultValue(FollowMode.Recent)
        .build()
    );

    // Priority

    /** Which dimension's priority numbers the settings show: a view switch, the follower goes by the dimension it is in. */
    public enum PriorityDimension { Overworld, Nether }

    public final Setting<Boolean> increasePriority = sgPriority.add(new BoolSetting.Builder()
        .name("increase-priority")
        .description("Follow priority levels instead of the follow mode: of the modes given a number below, the highest level -- the modes sharing a number, followed together -- with something to follow. A higher level takes over once something of it comes within priority-promote-range. With nothing at any level, the dimension's follow mode.")
        .defaultValue(false)
        .build()
    );

    public final Setting<PriorityDimension> priorityDimension = sgPriority.add(new EnumSetting.Builder<PriorityDimension>()
        .name("priority-dimension")
        .description("Which dimension's priority numbers the settings below show. The follower goes by the dimension it is in; the end by the overworld's.")
        .defaultValue(PriorityDimension.Nether)
        .build()
    );

    private static final String PRIORITY_DESCRIPTION = "0 leaves it out. Higher is followed first; modes sharing a number are followed together.";

    private Setting<Integer> priority(String name, int defaultValue, PriorityDimension dimension, String more) {
        return sgPriority.add(new IntSetting.Builder()
            .name(name)
            .description(PRIORITY_DESCRIPTION + more)
            .defaultValue(defaultValue)
            .min(0)
            .sliderMax(20)
            .visible(() -> priorityDimension.get() == dimension)
            .build()
        );
    }

    private Setting<Integer> promoteRange(String name, PriorityDimension dimension) {
        return sgPriority.add(new IntSetting.Builder()
            .name(name)
            .description("How near, in blocks, something of a higher priority level has to come for it to take over from the level being followed. 0: max-follow-range. Never more than max-backtrack-range.")
            .defaultValue(512)
            .min(0)
            .sliderMax(3000)
            .visible(() -> priorityDimension.get() == dimension)
            .build()
        );
    }

    public final Setting<Integer> priorityRecentNether = priority("priority-recent-nether", 10, PriorityDimension.Nether, "");
    public final Setting<Integer> priority1d12Nether = priority("priority-1d12-nether", 10, PriorityDimension.Nether, "");
    public final Setting<Integer> priorityUnfollowed1d12Nether = priority("priority-unfollowed-1d12-nether", 20, PriorityDimension.Nether, " The 1.12 goals on ground nobody had loaded since 1.19.");
    public final Setting<Integer> priorityAncientNether = priority("priority-ancient-nether", 0, PriorityDimension.Nether, "");
    public final Setting<Integer> priorityPhaseNether = priority("priority-phase-nether", 0, PriorityDimension.Nether, "");
    public final Setting<Integer> priorityLineNether = priority("priority-line-nether", 0, PriorityDimension.Nether, " The line always has something ahead: no level below it is reached.");
    public final Setting<Integer> priorityPromoteRangeNether = promoteRange("priority-promote-range-nether", PriorityDimension.Nether);

    public final Setting<Integer> priorityRecentOw = priority("priority-recent-overworld", 10, PriorityDimension.Overworld, "");
    public final Setting<Integer> priority1d12Ow = priority("priority-1d12-overworld", 10, PriorityDimension.Overworld, "");
    public final Setting<Integer> priorityUnfollowed1d12Ow = priority("priority-unfollowed-1d12-overworld", 20, PriorityDimension.Overworld, " The 1.12 goals on ground nobody had loaded since 1.19.");
    public final Setting<Integer> priorityAncientOw = priority("priority-ancient-overworld", 0, PriorityDimension.Overworld, "");
    public final Setting<Integer> priorityPhaseOw = priority("priority-phase-overworld", 0, PriorityDimension.Overworld, "");
    public final Setting<Integer> priorityLineOw = priority("priority-line-overworld", 0, PriorityDimension.Overworld, " The line always has something ahead: no level below it is reached.");
    public final Setting<Integer> prioritySkipOw = priority("priority-old-skips-overworld", 0, PriorityDimension.Overworld, " Skip. Overworld only.");
    public final Setting<Integer> prioritySkipNewOw = priority("priority-new-skips-overworld", 5, PriorityDimension.Overworld, " SkipNew; sharing a number with Skip, both are flown on one route. Overworld only.");
    public final Setting<Integer> priorityPromoteRangeOw = promoteRange("priority-promote-range-overworld", PriorityDimension.Overworld);

    public final Setting<Boolean> useInvestigate = sgGeneral.add(new BoolSetting.Builder()
        .name("use-investigate")
        .description("Investigate trail goals passed behind the account: fly to them, follow that trail and come back to where the account turned aside.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> exploreAreas = sgGeneral.add(new BoolSetting.Builder()
        .name("explore-areas")
        .description("In the nether, following the recent trail, go and look at the spots worth checking out that area-analysis marks -- the middles of loaded areas, spawnless trail centres -- one area at a time, before following the trail on; and explore every new 1.12 area area-analysis finds. Needs area-analysis on. See the Explore areas group.")
        .defaultValue(true)
        .build()
    );

    public final Setting<LostBehaviour> lostBehaviour = sgGeneral.add(new EnumSetting.Builder<LostBehaviour>()
        .name("lost-behaviour")
        .description("What to do when there is nothing left to follow, not even within max-backtrack-range. LogOff: log off. Stay: stand and wait. PickRandom: fly off at a random heading until there is something to follow. NextPrio: switch increase-priority on and follow whichever priority level has something; lost with it on already -- nothing at any level -- log off.")
        .defaultValue(LostBehaviour.LogOff)
        .build()
    );

    public final Setting<Integer> lostGoalsToFollow = sgGeneral.add(new IntSetting.Builder()
        .name("lost-goals-to-follow")
        .description("How many goals have to be inside follow range before a PickRandom run gives up its heading and follows them: one stray chunk is not worth turning round for.")
        .defaultValue(3)
        .min(1)
        .sliderRange(1, 20)
        .visible(() -> lostBehaviour.get() == LostBehaviour.PickRandom)
        .build()
    );

    public final Setting<Boolean> ignoreWebsiteGoal = sgGeneral.add(new BoolSetting.Builder()
        .name("ignore-website-goal")
        .description("Do not fly to the goal the website set through remote-foundation; follow the mode instead.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Integer> scanInterval = sgGeneral.add(new IntSetting.Builder()
        .name("scan-trail-interval")
        .description("Ticks between two decisions.")
        .defaultValue(45)
        .min(1)
        .sliderRange(1, 200)
        .build()
    );

    // Following

    public final Setting<Integer> maxFollowRange = sgFollowing.add(new IntSetting.Builder()
        .name("max-follow-range")
        .description("How far away, in blocks, a goal may be to be followed, in the nether.")
        .defaultValue(257)
        .min(16)
        .sliderRange(16, 2000)
        .build()
    );

    public final Setting<Integer> maxFollowRangeOw = sgFollowing.add(new IntSetting.Builder()
        .name("max-follow-range-ow")
        .description("How far away, in blocks, a goal may be to be followed, in the overworld and the end.")
        .defaultValue(320)
        .min(16)
        .sliderRange(16, 2000)
        .build()
    );

    public final Setting<Integer> maxBacktrackRange = sgFollowing.add(new IntSetting.Builder()
        .name("max-backtrack-range")
        .description("With nothing in follow range, how far away, in blocks, the nearest goal may be to be flown back to (Backtracking). Nothing within it: lost.")
        .defaultValue(2400)
        .min(0)
        .sliderRange(0, 10000)
        .build()
    );

    public final Setting<Integer> backtrackTimeoutSeconds = sgFollowing.add(new IntSetting.Builder()
        .name("backtrack-timeout-seconds")
        .description("How long a flight back to a goal may go without getting any nearer before that goal is set aside and the trail followed again. 0 waits for ever.")
        .defaultValue(45)
        .min(0)
        .sliderRange(0, 300)
        .build()
    );

    public final Setting<Heading> travelDirNether = sgFollowing.add(new EnumSetting.Builder<Heading>()
        .name("travel-dir-nether")
        .description("The direction of travel in the nether: what strict-travel-dir judges goals by, where average-travel-dir starts from, and the side the investigate return area lies on.")
        .defaultValue(Heading.South)
        .build()
    );

    public final Setting<Heading> travelDirOverworld = sgFollowing.add(new EnumSetting.Builder<Heading>()
        .name("travel-dir-overworld")
        .description("The direction of travel in the overworld and the end, as travel-dir-nether.")
        .defaultValue(Heading.South)
        .build()
    );

    public final Setting<Boolean> strictTravelDir = sgFollowing.add(new BoolSetting.Builder()
        .name("strict-travel-dir")
        .description("Judge goals by the travel direction rather than by the way the account is looking. With average-travel-dir the average stays within 45 degrees of the travel-dir setting, and goals followed more than 90 degrees off it do not pull it round.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> averageTravelDir = sgFollowing.add(new BoolSetting.Builder()
        .name("average-travel-dir")
        .description("Take the travel direction from the trail itself: the average bearing from each goal followed to the next, over the last travel-dir-average-count, eased in from the travel-dir setting.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> travelDirAverageCount = sgFollowing.add(new IntSetting.Builder()
        .name("travel-dir-average-count")
        .description("How many goal-to-goal bearings average-travel-dir averages over.")
        .defaultValue(150)
        .min(1)
        .sliderRange(1, 300)
        .visible(averageTravelDir::get)
        .build()
    );

    public final Setting<Boolean> useCloseGoalAveraging = sgFollowing.add(new BoolSetting.Builder()
        .name("use-close-goal-averaging")
        .description("Of the goals within close-goal-average-radius chunks of the one best in line, fly to the one nearest their average, so a single stray goal does not swing the account round.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> closeGoalAverageRadius = sgFollowing.add(new IntSetting.Builder()
        .name("close-goal-average-radius")
        .description("The radius, in chunks, use-close-goal-averaging averages over.")
        .defaultValue(1)
        .min(1)
        .sliderRange(1, 100)
        .visible(useCloseGoalAveraging::get)
        .build()
    );

    // Investigate

    public final Setting<Integer> maxInvestigateRange = sgInvestigate.add(new IntSetting.Builder()
        .name("max-investigate-range")
        .description("How far from where the account turned aside, in blocks, an investigation may go.")
        .defaultValue(1800)
        .min(0)
        .sliderRange(0, 10000)
        .build()
    );

    public final Setting<Integer> minInvestigateRange = sgInvestigate.add(new IntSetting.Builder()
        .name("min-investigate-range")
        .description("How far away, in blocks, a goal behind has to be to count as passed.")
        .defaultValue(400)
        .min(0)
        .sliderRange(0, 10000)
        .build()
    );

    public final Setting<Integer> investigateActivationRange = sgInvestigate.add(new IntSetting.Builder()
        .name("investigate-activation-range")
        .description("How far away, in blocks, a passed goal may be to start an investigation.")
        .defaultValue(600)
        .min(0)
        .sliderRange(0, 10000)
        .build()
    );

    public final Setting<Integer> investigateMinAngle = sgInvestigate.add(new IntSetting.Builder()
        .name("investigate-min-angle")
        .description("How many degrees off the heading a goal has to lie to count as behind.")
        .defaultValue(130)
        .range(0, 180)
        .sliderRange(0, 180)
        .build()
    );

    public final Setting<Integer> investigateTimeoutSeconds = sgInvestigate.add(new IntSetting.Builder()
        .name("investigate-timeout-seconds")
        .description("How long a leg of an investigation may go without getting any nearer to its goal, or the account stand in one chunk, before the investigation is given up and the account goes back. 0 waits for ever.")
        .defaultValue(25)
        .min(0)
        .sliderRange(0, 120)
        .build()
    );

    public final Setting<Boolean> followInvestigatedTrail = sgInvestigate.add(new BoolSetting.Builder()
        .name("follow-investigated-trail")
        .description("On reaching an investigation goal, follow the trail on goal by goal before going back. Off: the first goal is the whole of the investigation.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Double> investigateReturnAreaRadius = sgInvestigate.add(new DoubleSetting.Builder()
        .name("investigate-return-area-radius")
        .description("Radius in chunks of the area ahead of where the account turned aside: ground the trail already covers. An investigation whose next goal lies in it goes back.")
        .defaultValue(58)
        .min(1)
        .sliderRange(1, 200)
        .build()
    );

    public final Setting<Double> returnAreaOffsetDist = sgInvestigate.add(new DoubleSetting.Builder()
        .name("investigate-return-area-offset")
        .description("How far ahead along the travel direction, in chunks, that area is centred; negative puts it behind.")
        .defaultValue(60)
        .sliderRange(-200, 200)
        .build()
    );

    public final Setting<Boolean> logOnInvestigateMax = sgInvestigate.add(new BoolSetting.Builder()
        .name("log-on-investigate-max-range")
        .description("Log off once an investigation reaches max-investigate-range with the trail still going on. Off: the account goes back to where it turned aside.")
        .defaultValue(false)
        .build()
    );

    // Player goal, area, spiral, grid

    // Skip

    private Setting<Boolean> clusterSetting(String name, String what, boolean on) {
        return sgSkip.add(new BoolSetting.Builder()
            .name("cluster-" + name)
            .description("SkipNew: cluster and fly over " + what + ". Off, they are no goals of their own, but still count as ground on the way by their weight.")
            .defaultValue(on)
            .build()
        );
    }

    private Setting<Double> weightSetting(String name, String what, double weight) {
        return sgSkip.add(new DoubleSetting.Builder()
            .name("weight-" + name)
            .description("What flying over " + what + " costs on the way from one cluster to the next, per nether chunk. Extremely and very suspicious spots cost 1, the least there is; the way that costs least altogether is flown.")
            .defaultValue(weight)
            .min(1)
            .sliderRange(1, 20)
            .build()
        );
    }

    public final Setting<Boolean> clusterVeryHighSus = clusterSetting("very-high-sus", "the extremely and very suspicious spots (over portal-skip-detector's very high threshold)", true);
    public final Setting<Boolean> clusterHighSus = clusterSetting("high-sus", "the spots over high-sus-level", true);
    public final Setting<Boolean> clusterNormalSus = clusterSetting("normal-sus", "the spots over normal-sus-level, the yellow ones on the chunk radar", false);
    public final Setting<Boolean> clusterCheckouts = clusterSetting("checkout-spots", "the checkout spots area-analysis marked", true);
    public final Setting<Boolean> clusterPortaled = clusterSetting("portaled", "the portaled chunks: the nine round a chunk with a nether portal in it", false);
    public final Setting<Boolean> clusterTrailCenters = clusterSetting("trail-centers", "the middles of trails five chunks wide and more", false);
    public final Setting<Boolean> clusterThinTrailCenters = clusterSetting("thin-trail-centers", "the middles of thin trails: the diamond of thirteen chunks around them old, rather than the whole 5x5", false);

    public final Setting<Double> weightHighSus = weightSetting("high-sus", "a spot over high-sus-level", 1.2);
    public final Setting<Double> weightNormalSus = weightSetting("normal-sus", "a spot over normal-sus-level", 1.5);
    public final Setting<Double> weightCheckouts = weightSetting("checkout-spots", "a checkout spot", 1.5);
    public final Setting<Double> weightPortaled = weightSetting("portaled", "a portaled chunk", 1.5);
    public final Setting<Double> weightTrailCenters = weightSetting("trail-centers", "the middle of a trail (in Skip, of a 1.12 trail)", 2);
    public final Setting<Double> weightThinTrailCenters = weightSetting("thin-trail-centers", "the middle of a thin trail", 3);
    public final Setting<Double> weightGap = weightSetting("gap", "ground that holds none of these, or has been seen in the overworld already,", 5);

    public final Setting<Double> skipHighSusLvl = sgSkip.add(new DoubleSetting.Builder()
        .name("high-sus-level")
        .description("The suspicion level a spot has to be over to count as high here, the rings round it counted in. The default is the chunk radar's mediumSusThreshold.")
        .defaultValue(68)
        .min(0)
        .sliderMax(150)
        .build()
    );

    public final Setting<Double> skipNormalSusLvl = sgSkip.add(new DoubleSetting.Builder()
        .name("normal-sus-level")
        .description("The suspicion level a spot has to be over to count as normal here. The default is the chunk radar's somewhatSusThreshold, which colours the yellow ones.")
        .defaultValue(2)
        .min(0)
        .sliderMax(100)
        .build()
    );

    public final Setting<Integer> skipClusterGap = sgSkip.add(new IntSetting.Builder()
        .name("skip-cluster-gap")
        .description("How far apart two spots may be, in nether chunks, and still be one cluster. A cluster is flown over whole before the next one.")
        .defaultValue(3)
        .min(1)
        .sliderRange(1, 12)
        .build()
    );

    public final Setting<Integer> skipPathGap = sgSkip.add(new IntSetting.Builder()
        .name("skip-path-gap")
        .description("How far beside a stop of the route, in nether chunks (eight overworld chunks each), a spot counts as covered by it. Keep it inside the render distance; 0 stops at every spot.")
        .defaultValue(1)
        .min(0)
        .sliderMax(4)
        .build()
    );

    public final Setting<Integer> skipRange = sgSkip.add(new IntSetting.Builder()
        .name("skip-range")
        .description("How far around the account, in nether chunks, clusters are looked for and the ways to them planned. 128 is 16384 blocks of overworld. With nothing left in range, lost-behaviour decides.")
        .defaultValue(128)
        .range(16, 256)
        .sliderRange(16, 256)
        .build()
    );

    public final Setting<Boolean> renderSkipRoute = sgSkip.add(new BoolSetting.Builder()
        .name("render-skip-route")
        .description("Draws the skip route in the world while a skip mode is flown in the overworld: the line still to fly, from the account through the stops and turns to come, and an outline round every stop's eight by eight chunks, dimmer once done. At the account's height.")
        .defaultValue(true)
        .build()
    );

    public final Setting<SettingColor> skipRouteColor = sgSkip.add(new ColorSetting.Builder()
        .name("skip-route-color")
        .description("Color of the line still to fly and of the stops to come.")
        .defaultValue(new SettingColor(255, 80, 220, 220))
        .visible(renderSkipRoute::get)
        .build()
    );

    public final Setting<SettingColor> skipRouteDoneColor = sgSkip.add(new ColorSetting.Builder()
        .name("skip-route-color-done")
        .description("Color of the stops that are done.")
        .defaultValue(new SettingColor(102, 32, 88, 140))
        .visible(renderSkipRoute::get)
        .build()
    );

    // Explore areas

    public final Setting<Integer> checkoutDistance = sgExploreAreas.add(new IntSetting.Builder()
        .name("checkoutDistance")
        .description("How far around the account, in chunks, the spot an area's plan starts from is looked for: the one furthest off the travel direction. With none that near, the nearest spot within follow range.")
        .defaultValue(10)
        .sliderRange(0, 20)
        .visible(exploreAreas::get)
        .build()
    );

    public final Setting<Boolean> ignoreAreasOn1d12 = sgExploreAreas.add(new BoolSetting.Builder()
        .name("ignore-on-1d12")
        .description("Collect no spots to check out on 1.12 ground, and pass over the ones already collected there: ground that predates 1.19 has had every version since to gather whatever reads as an area worth exploring. Ancient ground counts as 1.12 here; ground with no age recorded does not.")
        .defaultValue(true)
        .visible(exploreAreas::get)
        .build()
    );

    public final Setting<Integer> checkoutClusterGap = sgExploreAreas.add(new IntSetting.Builder()
        .name("checkout-cluster-gap")
        .description("How far apart two spots may be, in chunks, and still count as one area. The follower plans a walk over one area at a time -- every spot of it, in the order they are flown -- and only then goes back to the trail. The plan is drawn on the chunk radar. 0 plans one spot at a time.")
        .defaultValue(6)
        .min(0)
        .sliderMax(20)
        .visible(exploreAreas::get)
        .build()
    );

    public final Setting<Integer> playerGoalX = sgArea.add(new IntSetting.Builder()
        .name("player-goal-x")
        .description("PlayerGoal: the x to fly to, in blocks.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<Integer> playerGoalZ = sgArea.add(new IntSetting.Builder()
        .name("player-goal-z")
        .description("PlayerGoal: the z to fly to, in blocks.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<Integer> areaX = sgArea.add(new IntSetting.Builder()
        .name("area-x")
        .description("The centre of Area, Spiral and Grid: x, in blocks. The \"Centre here\" button sets it to where the account is.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<Integer> areaZ = sgArea.add(new IntSetting.Builder()
        .name("area-z")
        .description("The centre of Area, Spiral and Grid: z, in blocks.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<Integer> spiralStep = sgArea.add(new IntSetting.Builder()
        .name("spiral-step")
        .description("Spiral: the corner flown to next. Counts up as corners are reached; \"Centre here\" puts it back to 0.")
        .defaultValue(0)
        .min(0)
        .sliderRange(0, 1000)
        .build()
    );

    public final Setting<Integer> spiralWidth = sgArea.add(new IntSetting.Builder()
        .name("spiral-width")
        .description("Spiral: how far apart, in chunks, two turns of the spiral are.")
        .defaultValue(32)
        .min(1)
        .sliderRange(1, 1000)
        .build()
    );

    public final Setting<Integer> gridUpper = sgArea.add(new IntSetting.Builder()
        .name("grid-upper")
        .description("Grid: the one edge of the strip, as a chunk coordinate across the grid's direction.")
        .defaultValue(0)
        .sliderRange(-1000, 1000)
        .build()
    );

    public final Setting<Integer> gridLower = sgArea.add(new IntSetting.Builder()
        .name("grid-lower")
        .description("Grid: the other edge of the strip, as a chunk coordinate across the grid's direction.")
        .defaultValue(0)
        .sliderRange(-1000, 1000)
        .build()
    );

    public final Setting<Integer> gridWidth = sgArea.add(new IntSetting.Builder()
        .name("grid-width")
        .description("Grid: how far apart, in chunks, two passes of the grid are.")
        .defaultValue(0)
        .min(0)
        .sliderRange(0, 1000)
        .build()
    );

    public final Setting<Integer> gridStep = sgArea.add(new IntSetting.Builder()
        .name("grid-step")
        .description("Grid: the turn flown to next. Counts up as turns are reached.")
        .defaultValue(0)
        .min(0)
        .sliderRange(0, 1000)
        .build()
    );

    public final Setting<Boolean> gridHorizontal = sgArea.add(new BoolSetting.Builder()
        .name("grid-horizontal")
        .description("Grid: the passes run along x (on) or along z (off).")
        .defaultValue(true)
        .build()
    );

    public final Setting<GridDirection> gridDirection = sgArea.add(new EnumSetting.Builder<GridDirection>()
        .name("grid-direction")
        .description("Grid: which way along its axis the grid advances from the centre.")
        .defaultValue(GridDirection.Positive)
        .build()
    );

    public final Setting<Boolean> gridDiagonal = sgArea.add(new BoolSetting.Builder()
        .name("grid-diagonal")
        .description("Grid: offset the upper edge's turns by the strip's width, so the passes run on the diagonal.")
        .defaultValue(true)
        .build()
    );

    // Line

    public final Setting<Integer> lineFromX = sgLine.add(new IntSetting.Builder()
        .name("line-from-x")
        .description("Start of the line: x, in blocks.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<Integer> lineFromZ = sgLine.add(new IntSetting.Builder()
        .name("line-from-z")
        .description("Start of the line: z, in blocks.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<Boolean> lineTo = sgLine.add(new BoolSetting.Builder()
        .name("line-to")
        .description("One line from line-from to line-to, instead of the axes and diagonals through line-from.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Integer> lineToX = sgLine.add(new IntSetting.Builder()
        .name("line-to-x")
        .description("End of the line: x, in blocks.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .visible(lineTo::get)
        .build()
    );

    public final Setting<Integer> lineToZ = sgLine.add(new IntSetting.Builder()
        .name("line-to-z")
        .description("End of the line: z, in blocks.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .visible(lineTo::get)
        .build()
    );

    public final Setting<Integer> linePredict = sgLine.add(new IntSetting.Builder()
        .name("line-predict")
        .description("How many chunks ahead along the line the goal is put, measured from where the account meets the line; ahead is the travel direction's way along it.")
        .defaultValue(8)
        .min(1)
        .sliderRange(1, 64)
        .build()
    );

    // Filter

    public final Setting<Boolean> useFilter = sgFilter.add(new BoolSetting.Builder()
        .name("use-filter")
        .description("Keep the follower inside the bounds below: no trail goal, area goal, checkout spot or skip target outside them is picked, and portal-skip-detector, indicators and trail-finder do not react to a chunk outside them. Off, the bounds do nothing, whatever they say.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Integer> filterNorth = sgFilter.add(new IntSetting.Builder()
        .name("filter-north")
        .description("Goals north of this Z coordinate (more negative) are filtered out.")
        .defaultValue(-30_000_000)
        .sliderRange(-30_000_000, 30_000_000)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Integer> filterEast = sgFilter.add(new IntSetting.Builder()
        .name("filter-east")
        .description("Goals east of this X coordinate (more positive) are filtered out.")
        .defaultValue(30_000_000)
        .sliderRange(-30_000_000, 30_000_000)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Integer> filterSouth = sgFilter.add(new IntSetting.Builder()
        .name("filter-south")
        .description("Goals south of this Z coordinate (more positive) are filtered out.")
        .defaultValue(30_000_000)
        .sliderRange(-30_000_000, 30_000_000)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Integer> filterWest = sgFilter.add(new IntSetting.Builder()
        .name("filter-west")
        .description("Goals west of this X coordinate (more negative) are filtered out.")
        .defaultValue(-30_000_000)
        .sliderRange(-30_000_000, 30_000_000)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Boolean> trailingFilterNorth = sgFilter.add(new BoolSetting.Builder()
        .name("trailing-filter-north")
        .description("Keep filter-north trailing-filter-offset blocks north of the account: it follows south, never back north.")
        .defaultValue(false)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Boolean> trailingFilterEast = sgFilter.add(new BoolSetting.Builder()
        .name("trailing-filter-east")
        .description("Keep filter-east trailing-filter-offset blocks east of the account: it follows west, never back east.")
        .defaultValue(false)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Boolean> trailingFilterSouth = sgFilter.add(new BoolSetting.Builder()
        .name("trailing-filter-south")
        .description("Keep filter-south trailing-filter-offset blocks south of the account: it follows north, never back south.")
        .defaultValue(false)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Boolean> trailingFilterWest = sgFilter.add(new BoolSetting.Builder()
        .name("trailing-filter-west")
        .description("Keep filter-west trailing-filter-offset blocks west of the account: it follows east, never back west.")
        .defaultValue(false)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Boolean> trailingFilterOverworld = sgFilter.add(new BoolSetting.Builder()
        .name("trailing-filter-in-overworld")
        .description("Let the bounds trail while the account is in the Overworld. The bounds are plain block coordinates for every dimension, so one dragged along in the nether lands eight times too close in the overworld: switch off the dimensions the account only passes through.")
        .defaultValue(true)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Boolean> trailingFilterNether = sgFilter.add(new BoolSetting.Builder()
        .name("trailing-filter-in-nether")
        .description("Let the bounds trail while the account is in the Nether. The bounds are plain block coordinates for every dimension, so one dragged along in the nether lands eight times too close in the overworld: switch off the dimensions the account only passes through.")
        .defaultValue(true)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Boolean> trailingFilterEnd = sgFilter.add(new BoolSetting.Builder()
        .name("trailing-filter-in-end")
        .description("Let the bounds trail while the account is in the End. The bounds are plain block coordinates for every dimension, so one dragged along in the nether lands eight times too close in the overworld: switch off the dimensions the account only passes through.")
        .defaultValue(true)
        .visible(useFilter::get)
        .build()
    );

    public final Setting<Integer> trailingFilterOffset = sgFilter.add(new IntSetting.Builder()
        .name("trailing-filter-offset")
        .description("How far behind the account, in blocks, a trailing bound is kept.")
        .defaultValue(2000)
        .min(0)
        .sliderMax(20_000)
        .visible(useFilter::get)
        .build()
    );

    // Stuck handling

    public final Setting<Integer> stuckDist = sgStuck.add(new IntSetting.Builder()
        .name("stuck-distance")
        .description("The stuck check runs every stuck-interval ticks while the account should be getting somewhere. Covering less than this many blocks since the last time it did counts against it: three checks in a row is a soft stuck (the next decision starts afresh, as Following), nine is a hard stuck, which does something about it -- a goal along the travel direction when in the air, a dig down when high in the nether, a dig onto Baritone's path when one is in reach, otherwise a stuck walk.")
        .defaultValue(15)
        .sliderMax(500)
        .build()
    );

    public final Setting<Integer> stuckInterval = sgStuck.add(new IntSetting.Builder()
        .name("stuck-interval")
        .description("Ticks between two stuck checks.")
        .defaultValue(20)
        .sliderMax(500)
        .build()
    );

    public final Setting<Integer> longStuckDist = sgStuck.add(new IntSetting.Builder()
        .name("long-stuck-dist")
        .description("Covering less than this many blocks in long-stuck-interval checks is a hard stuck as well, however the single checks went.")
        .defaultValue(500)
        .sliderMax(5000)
        .build()
    );

    public final Setting<Integer> longStuckInterval = sgStuck.add(new IntSetting.Builder()
        .name("long-stuck-interval")
        .description("How many stuck checks the long check measures long-stuck-dist over.")
        .defaultValue(300)
        .sliderMax(500)
        .build()
    );

    public final Setting<Integer> unstuckWalkDuration = sgStuck.add(new IntSetting.Builder()
        .name("unstuck-walk-duration")
        .description("Ticks a stuck walk holds the decisions off for: the walk ends at the decision after them, or as soon as it stands somewhere it can take off from, or Baritone has nowhere left to go. A walk still walking under a ceiling is given its time again, up to five times.")
        .defaultValue(180)
        .sliderMax(500)
        .build()
    );

    public final Setting<Integer> digToPathSeconds = sgStuck.add(new IntSetting.Builder()
        .name("dig-to-path-seconds")
        .description("How long a stuck account spends digging onto Baritone's own path -- the red line it draws -- before falling back to a stuck walk. Being stuck usually means the path is fine and the account cannot get onto it: a block in the way, or the line running under the floor. 0 goes straight to the walk.")
        .defaultValue(5)
        .min(0)
        .sliderMax(60)
        .build()
    );

    public final Setting<Integer> digToPathRange = sgStuck.add(new IntSetting.Builder()
        .name("dig-to-path-range")
        .description("How near a node of that path has to be, in blocks, to be worth digging at.")
        .defaultValue(6)
        .min(1)
        .sliderMax(32)
        .build()
    );

    public final Setting<Boolean> takeoffNeedsLine = sgStuck.add(new BoolSetting.Builder()
        .name("takeoff-needs-line")
        .description("In the nether, somewhere only counts as somewhere to take off from when Baritone's line is in sight from it, nothing in the way. Room overhead alone is satisfied by a flat room with a ceiling, which no elytra gets out of. The overworld has no line to ask about.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> takeoffLineTries = sgStuck.add(new IntSetting.Builder()
        .name("takeoff-line-tries")
        .description("How many times to work towards the line -- a flight asked for, a dig onto it, a walk towards the goal -- before jumping anyway without it. On the roof the line runs under the bedrock and no walk brings it into sight. 0 never gives in.")
        .defaultValue(3)
        .min(0)
        .sliderMax(20)
        .visible(takeoffNeedsLine::get)
        .build()
    );

    public final Setting<Integer> takeoffLineRange = sgStuck.add(new IntSetting.Builder()
        .name("takeoff-line-range")
        .description("How far away, in blocks, a piece of that line still counts as in sight.")
        .defaultValue(32)
        .min(4)
        .sliderMax(128)
        .visible(takeoffNeedsLine::get)
        .build()
    );

    public final Setting<Boolean> digDownWhenStuck = sgStuck.add(new BoolSetting.Builder()
        .name("dig-down-when-stuck")
        .description("A stuck account high up in the nether digs down into whatever open space is under it -- through the block it stands on, taking the fall, and the elytra opens in it. An enclosed account digs down from any height, setting or not.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> digDownAboveY = sgStuck.add(new IntSetting.Builder()
        .name("dig-down-above-y")
        .description("Only an account above this digs down to get unstuck; below it the walk and the dig onto Baritone's path are the better answers.")
        .defaultValue(100)
        .min(-64)
        .sliderMax(320)
        .visible(digDownWhenStuck::get)
        .build()
    );

    public final Setting<Integer> digDownSearch = sgStuck.add(new IntSetting.Builder()
        .name("dig-down-search")
        .description("How far down to look for that open space, in blocks. Bedrock and lava end the search where they are found.")
        .defaultValue(64)
        .min(2)
        .sliderMax(256)
        .visible(digDownWhenStuck::get)
        .build()
    );

    public final Setting<Integer> digDownAir = sgStuck.add(new IntSetting.Builder()
        .name("dig-down-air")
        .description("How many blocks of air in a row, straight down, count as somewhere worth dropping into.")
        .defaultValue(3)
        .min(2)
        .sliderMax(16)
        .visible(digDownWhenStuck::get)
        .build()
    );

    public final Setting<Integer> digDownSeconds = sgStuck.add(new IntSetting.Builder()
        .name("dig-down-seconds")
        .description("How long one dig down is given before the account is handed back to the rest of the stuck handling. A shaft part of the way down is dug on from where it stopped the next time.")
        .defaultValue(15)
        .min(1)
        .sliderMax(120)
        .visible(digDownWhenStuck::get)
        .build()
    );

    public final Setting<Integer> midairStuckBlocks = sgStuck.add(new IntSetting.Builder()
        .name("midair-stuck-blocks")
        .description("How far along the travel direction to send an account that is hard stuck in the air, in blocks: hovering, circling or caught under a ceiling, it has nothing under it to dig and nowhere to walk. Flown to as a backtrack, whatever the mode, till reached or no nearer in backtrack-timeout-seconds.")
        .defaultValue(500)
        .min(16)
        .sliderMax(4000)
        .build()
    );

    public final Setting<Double> wallTurnSeconds = sgStuck.add(new DoubleSetting.Builder()
        .name("wall-turn-seconds")
        .description("How long a glide that has hit a wall (the damage taken) aims at the furthest pocket of open air it has a clear line to, within 24 blocks, before Baritone's flight is asked for again from there; it ends sooner on getting there. With no open air in reach, the elytra comes off for two seconds instead.")
        .defaultValue(0.5)
        .min(0.05)
        .sliderMax(3)
        .build()
    );

    public final Setting<Integer> wallWalkDistance = sgStuck.add(new IntSetting.Builder()
        .name("wall-walk-distance")
        .description("After six wall hits within ten seconds in the nether the account stops flying with Baritone: it lands, is got out of any lava it fell into first, and walks this many blocks towards the goal (no further than the goal) before the flight is asked for again.")
        .defaultValue(64)
        .min(1)
        .sliderRange(8, 256)
        .build()
    );

    public final Setting<Integer> unstuckHeadroom = sgStuck.add(new IntSetting.Builder()
        .name("unstuck-headroom")
        .description("How much air a spot needs over it, in blocks, for a stuck walk to make for it to take off from.")
        .defaultValue(6)
        .min(2)
        .sliderMax(20)
        .build()
    );

    public final Setting<Integer> unstuckSpotChunks = sgStuck.add(new IntSetting.Builder()
        .name("unstuck-spot-chunks")
        .description("How far around the account, in chunks (Manhattan, loaded chunks only), to look for somewhere to take off from.")
        .defaultValue(4)
        .min(1)
        .sliderMax(12)
        .build()
    );

    public final Setting<Integer> unstuckSpotCone = sgStuck.add(new IntSetting.Builder()
        .name("unstuck-spot-cone")
        .description("How wide a cone round the direction of the goal that spot may lie in, in degrees. 360 looks all round.")
        .defaultValue(150)
        .min(10)
        .sliderMax(360)
        .build()
    );

    public final Setting<Integer> takeoffFailLimit = sgStuck.add(new IntSetting.Builder()
        .name("takeoff-fail-limit")
        .description("How many nether takeoffs may fail from the same place -- a jump that comes back down without flying -- before the place counts as enclosed, and the account walks and digs its way out instead of jumping again.")
        .defaultValue(3)
        .min(1)
        .sliderMax(10)
        .build()
    );

    public final Setting<Integer> takeoffOpenRange = sgStuck.add(new IntSetting.Builder()
        .name("takeoff-open-range")
        .description("How far a glide needs clear in front of it, in blocks, for a place to count as open: looked along the eight compass directions from eye height. Asked of an enclosure before takeoffs are allowed again, of every spot a stuck walk is sent to, and of the heading a nether jump faces.")
        .defaultValue(10)
        .min(3)
        .sliderMax(40)
        .build()
    );

    public final Setting<Integer> takeoffOpenDirections = sgStuck.add(new IntSetting.Builder()
        .name("takeoff-open-directions")
        .description("How many of those eight directions have to be clear that far. Two is a corridor.")
        .defaultValue(2)
        .min(1)
        .sliderMax(8)
        .build()
    );

    public final Setting<Integer> escapeDistance = sgStuck.add(new IntSetting.Builder()
        .name("escape-distance")
        .description("How far from the enclosure, in blocks, the account has to get before a takeoff is tried again without the place having opened up.")
        .defaultValue(16)
        .min(4)
        .sliderMax(100)
        .build()
    );

    public final Setting<Boolean> digSoulSandWhileWalking = sgStuck.add(new BoolSetting.Builder()
        .name("dig-soul-sand-while-walking")
        .description("Mine the soul sand the account stands in during a stuck walk, so the walk is not slowed by it.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Integer> segmentFailWalkSeconds = sgStuck.add(new IntSetting.Builder()
        .name("segment-fail-walk-seconds")
        .description("How long Baritone may keep saying \"Failed to compute next segment\" (or \"...path to destination\") in the nether before the account walks towards the goal -- to a spot with room to take off from where there is one -- and asks for the flight again from there. In the air the flight is called off first and the account lands. A streak with five quiet seconds in it starts over. 0 never walks for it.")
        .defaultValue(20)
        .min(0)
        .sliderMax(120)
        .build()
    );

    public final Setting<Integer> escapeDigSeconds = sgStuck.add(new IntSetting.Builder()
        .name("escape-dig-seconds")
        .description("How long one dig towards the goal is given when neither walking nor digging down has got the account out of an enclosure: it faces the goal and mines whatever is in front of it. 0 never digs forward.")
        .defaultValue(15)
        .min(0)
        .sliderMax(120)
        .build()
    );

    public final Setting<Boolean> hardstuckGuard = sgStuck.add(new BoolSetting.Builder()
        .name("hardstuck-guard")
        .description("Log off when the account has covered too little ground (overworld scale: nether blocks count eight) in either window below while the follower was driving it -- flying at a goal or working its way out of somewhere.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> shortWindowMinutes = sgStuck.add(new IntSetting.Builder()
        .name("short-window-minutes")
        .description("The short window.")
        .defaultValue(5)
        .min(1)
        .sliderRange(1, 30)
        .visible(hardstuckGuard::get)
        .build()
    );

    public final Setting<Integer> shortDistance = sgStuck.add(new IntSetting.Builder()
        .name("short-window-distance")
        .description("Covering less than this many blocks (overworld scale) in the short window logs off.")
        .defaultValue(250)
        .min(1)
        .sliderRange(16, 2000)
        .visible(hardstuckGuard::get)
        .build()
    );

    public final Setting<Integer> longWindowMinutes = sgStuck.add(new IntSetting.Builder()
        .name("long-window-minutes")
        .description("The long window.")
        .defaultValue(10)
        .min(1)
        .sliderRange(1, 60)
        .visible(hardstuckGuard::get)
        .build()
    );

    public final Setting<Integer> longDistance = sgStuck.add(new IntSetting.Builder()
        .name("long-window-distance")
        .description("Covering less than this many blocks (overworld scale) in the long window logs off.")
        .defaultValue(1000)
        .min(1)
        .sliderRange(16, 5000)
        .visible(hardstuckGuard::get)
        .build()
    );

    // Supplies

    public final Setting<Boolean> refillOnEmpty = sgSupplies.add(new BoolSetting.Builder()
        .name("refill-on-empty")
        .description("Regear from the ender chest when the account is short of something AutoRegear says it has to carry, or of firework rockets: both flights burn them. Started in the air, AutoRegear brakes and puts its ender chest under the account. One regear per shortage.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> logOffWhenUnsupplied = sgSupplies.add(new BoolSetting.Builder()
        .name("log-off-when-unsupplied")
        .description("Log off when the account is short of something and nothing can be done about it: refill-on-empty is off, the regear came back without it, or there is no ender chest to regear from.")
        .defaultValue(true)
        .build()
    );

    // Safety

    public final Setting<Boolean> logOnStandingInPortal = sgSafety.add(new BoolSetting.Builder()
        .name("log-on-standing-in-portal")
        .description("Logs off after standing in a portal for portal-logoff-delay.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Double> portalLogoffDelay = sgSafety.add(new DoubleSetting.Builder()
        .name("portal-logoff-delay")
        .description("Seconds the account has to stand in a portal before it logs off; a portal merely flown through does not count.")
        .defaultValue(2)
        .min(0)
        .sliderRange(0, 5)
        .visible(logOnStandingInPortal::get)
        .build()
    );

    public final Setting<Boolean> lagPause = sgSafety.add(new BoolSetting.Builder()
        .name("lag-pause")
        .description("Pauses the follower while the server has not ticked for a second.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> stayOnWhenDisconnected = sgSafety.add(new BoolSetting.Builder()
        .name("stay-on-when-disconnected")
        .description("Keep the module on through a logoff of its own, so it carries on wherever the account comes back. Off, a logoff switches it off too.")
        .defaultValue(true)
        .build()
    );

    // Companion modules

    public final Setting<Boolean> toggleBlackBox = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-black-box")
        .description("Switch the addon's black-box on with the follower: the trace in the debug folder, and a dump of the situation when a module logs the account off.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleBetterAutoLog = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-better-auto-log")
        .description("Switch the addon's better-auto-log on with the follower: the logoff on low health, totems and players, once nobody has touched the keyboard or mouse for a minute.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleAutoTotem = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-auto-totem")
        .description("Switch Meteor's AutoTotem on with the follower.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleAutoEat = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-auto-eat")
        .description("Switch Meteor's AutoEat on with the follower.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleAutoGap = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-auto-gap")
        .description("Switch Meteor's AutoGap on with the follower.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleAutoReconnect = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-auto-reconnect")
        .description("Switch Meteor's AutoReconnect on with the follower, so a kick or a lag-out is followed by a rejoin.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleAutoExp = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-auto-exp")
        .description("Switch Meteor's AutoEXP on with the follower.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleChunkDataManager = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-chunk-data-manager")
        .description("Switch the addon's chunk-data-manager on with the follower. There are no goals to follow without it.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleChunkAnalysis = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-chunk-analysis")
        .description("Switch the addon's chunk-analysis on with the follower. No trail goals are written without it.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleIndicators = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-indicators")
        .description("Switch the addon's indicators on with the follower: the logoff or chime on suspicious items, particles, entities and mobs deep down.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> togglePortalSkipDetector = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-portal-skip-detector")
        .description("Switch the addon's portal-skip-detector on with the follower: the suspicion levels, mob counts, areas, terrain readings and the portal check.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleStashAlert = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-stash-alert")
        .description("Switch the addon's stash-alert on with the follower: storage blocks, chest entities, alert blocks and chest minecarts.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> toggleAutoTimer = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-auto-timer")
        .description("Switch the addon's auto-timer on with the follower.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> toggleKillAura = sgCompanions.add(new BoolSetting.Builder()
        .name("toggle-kill-aura")
        .description("Switch Meteor's KillAura on when the account takes damage while moving slower than 20 km/h -- on foot, or brought down -- and off again five seconds after the last hit.")
        .defaultValue(true)
        .build()
    );

    private final ChatLog chat = ChatLog.both(this);

    //the old hunt's stuck handling, which this drives
    private final TrailUnstuck unstuck = new TrailUnstuck(this, chat);

    //the skip modes' route -- the radar draws it
    public final SkipFlight skip = new SkipFlight(this, chat);

    //increase-priority's levels
    final Priorities priorities = new Priorities(this, chat);

    /** This module's chat switches, for the helpers that speak while it is on. */
    public ChatLog chatLog() {
        return chat;
    }

    public Status status = Status.Following;

    //the goal flown at, where an investigation turned aside and the way the account was heading
    //there, and the ground ahead of that spot an investigation goes back from
    public ChunkPos goal = null;
    public ChunkPos returnGoal = null;
    public float returnYaw = 0;
    private final Set<ChunkPos> returnArea = new HashSet<>();

    private ChunkDataManager chunkData;
    private TrailGoals trails;

    public TrailFollower() {
        super(HighwayScanAddon.CATEGORY, "trail-follower", "Flies after trails of previously loaded chunks, investigates the ones it passes, and the other follow modes of the old stash hunt.");
    }

    public static TrailFollower get() {
        return Modules.get().get(TrailFollower.class);
    }

    private ChunkDataManager chunkData() {
        if (chunkData == null) chunkData = Modules.get().get(ChunkDataManager.class);
        return chunkData;
    }

    public TrailGoals trails() {
        if (trails == null) trails = new TrailGoals(chunkData());
        return trails;
    }

    private AddonElytraFly efly() {
        return Modules.get().get(AddonElytraFly.class);
    }

    private AutoRegear regear() {
        return Modules.get().get(AutoRegear.class);
    }

    private boolean inNether() {
        return PlayerUtils.getDimension() == Dimension.Nether;
    }

    //--- the mode and the travel direction --------------------------------------------------------------

    //the mode of the last tick: as the world is left there may already be another one
    private FollowMode modeBefore = null;

    /** What is followed: what the priority level being followed comes to, with increase-priority, else the dimension's follow mode. */
    public FollowMode currentMode() {
        FollowMode level = increasePriority.get() ? priorities.mode() : null;
        return level != null ? level : dimensionMode();
    }

    /** The follow mode of the dimension the account is in. The skip modes are the overworld's alone: elsewhere they are Recent. */
    public FollowMode dimensionMode() {
        FollowMode mode = inNether() ? netherFollowMode.get() : overworldFollowMode.get();
        return isSkip(mode) && PlayerUtils.getDimension() != Dimension.Overworld ? FollowMode.Recent : mode;
    }

    public static boolean isSkip(FollowMode mode) {
        return mode == FollowMode.Skip || mode == FollowMode.SkipNew;
    }

    /** The trail goals a mode follows: a priority level's merged trails, while the mode stands for them, else the mode's own. */
    private Set<TrailGoals.Source> sourcesOf(FollowMode mode) {
        Set<TrailGoals.Source> level = increasePriority.get() && mode == priorities.mode() ? priorities.trails() : null;
        if (level != null) return level;

        return EnumSet.of(switch (mode) {
            case Old -> TrailGoals.Source.Old;
            case OldUnfollowed -> TrailGoals.Source.OldUnfollowed;
            case Ancient -> TrailGoals.Source.Ancient;
            case Phase -> TrailGoals.Source.Phase;
            default -> TrailGoals.Source.Recent;
        });
    }

    /** Whether a mode follows trail goals: the ones the follow, backtrack and investigate ranges apply to. */
    public static boolean followsTrail(FollowMode mode) {
        return mode == FollowMode.Recent || mode == FollowMode.Old || mode == FollowMode.OldUnfollowed || mode == FollowMode.Ancient
            || mode == FollowMode.Phase || mode == FollowMode.Area;
    }

    int followRange() {
        return inNether() ? maxFollowRange.get() : maxFollowRangeOw.get();
    }

    private int reachedChunks() {
        //a phase goal, also among the other trails of a priority level
        Set<TrailGoals.Source> sources = sourcesOf(currentMode());
        if (followsTrail(currentMode()) && sources.contains(TrailGoals.Source.Phase)
            && (sources.size() == 1 || goal != null && trails().goals(TrailGoals.Source.Phase).containsKey(goal))) return GOAL_REACHED_CHUNKS_PHASE;
        return inNether() ? GOAL_REACHED_CHUNKS_NETHER : GOAL_REACHED_CHUNKS_OVERWORLD;
    }

    /** The travel-dir setting of the dimension the account is in. */
    public Setting<Heading> travelDirSetting() {
        return inNether() ? travelDirNether : travelDirOverworld;
    }

    //the bearings from each goal followed to the next, oldest first, and the last goal measured from
    private final List<Double> travelBearings = new ArrayList<>();
    private ChunkPos lastBearingGoal = null;

    /**
     * The travel direction as a yaw: the trail's average bearing with average-travel-dir, else the
     * setting's heading. With strict-travel-dir the setting holds the average in: a goal followed the
     * wrong way -- one behind, flown to because nothing lay better -- would otherwise pull the
     * average round, turning what is ahead round with it, until the account followed the trail back
     * the way it came.
     */
    public double travelYaw() {
        double setting = travelDirSetting().get().yaw();
        if (!averageTravelDir.get()) return setting;
        boolean strict = strictTravelDir.get();

        //padded with the setting up to the count, so a fresh run eases into the trail's way
        int count = Math.max(1, travelDirAverageCount.get());
        int missing = Math.max(0, count - travelBearings.size());

        double sumX = 0;
        double sumZ = 0;
        for (double bearing : travelBearings) {
            if (strict && Math.abs(TrailGoals.angleDiff(bearing, setting)) > STRICT_BEARING_MAX_OFF) {
                missing++;
                continue;
            }
            sumX += -Math.sin(Math.toRadians(bearing));
            sumZ += Math.cos(Math.toRadians(bearing));
        }
        sumX += missing * -Math.sin(Math.toRadians(setting));
        sumZ += missing * Math.cos(Math.toRadians(setting));

        double average = MathHelper.wrapDegrees(-Math.toDegrees(Math.atan2(sumX, sumZ)));
        if (!strict) return average;

        double bend = MathHelper.clamp(TrailGoals.angleDiff(average, setting), -STRICT_AVERAGE_MAX_BEND, STRICT_AVERAGE_MAX_BEND);
        return MathHelper.wrapDegrees(setting + bend);
    }

    double travelDirX() {
        return -Math.sin(Math.toRadians(travelYaw()));
    }

    double travelDirZ() {
        return Math.cos(Math.toRadians(travelYaw()));
    }

    /** Records the bearing to a goal newly followed, for average-travel-dir. */
    private void noteFollowedGoal(ChunkPos next) {
        if (next == null) return;
        if (lastBearingGoal != null && !lastBearingGoal.equals(next)) {
            travelBearings.add(TrailGoals.yawTowards(next.getCenterX() - lastBearingGoal.getCenterX(), next.getCenterZ() - lastBearingGoal.getCenterZ()));
            int count = Math.max(1, travelDirAverageCount.get());
            while (travelBearings.size() > count) travelBearings.remove(0);
        }
        lastBearingGoal = next;
    }

    /** The heading goals are judged by: the travel direction with strict-travel-dir, else the way the account looks. */
    private double headingYaw() {
        return strictTravelDir.get() ? travelYaw() : MathHelper.wrapDegrees(mc.player.getYaw());
    }

    //--- activation ------------------------------------------------------------------------------------------

    //package-private for TrailUnstuck: a walk holds the decisions off by setting the interval counter
    //below zero, and its stamps are on the tick counter
    int intervalCounter = 0;
    int tickCounter = 0;
    private boolean armCompanionsNextTick = false;

    @Override
    public void onActivate() {
        if (!Pathing.require(this, chat)) return;

        HighwayScan scan = HighwayScan.get();
        if (scan != null && scan.isActive()) {
            chat.important("[TrailFollower] switching highway-scan off: the two would fight over the account");
            scan.toggle();
        }

        resetState();

        AutoRegear regear = regear();
        if (regear != null) regear.currentlyRegearing = false;

        //the companions come on with the first tick: Meteor calls onActivate for every active module
        //at each world join from inside the loop that subscribes them
        armCompanionsNextTick = true;

        chat.debug("[TrailFollower] starting from a clean slate, following " + currentMode());
    }

    @Override
    public void onDeactivate() {
        if (mc.player != null) {
            Pathing.cancel();
            releaseMovementKeys();
        }
        unstuck.deactivate();

        AddonElytraFly efly = efly();
        if (efly != null && efly.isActive()) efly.toggle();

        KillAura killAura = Modules.get().get(KillAura.class);
        if (fighting && killAura != null && killAura.isActive()) killAura.toggle();

        resetState();
    }

    /** Everything the follower keeps between ticks, back to the start; run on activation and deactivation alike. */
    private void resetState() {
        standingAsideForLava = false;
        status = Status.Following;
        goal = null;
        returnGoal = null;
        returnYaw = 0;
        returnArea.clear();
        trailSpot = null;
        trailSpotYaw = 0;
        investigateInitialGoalReached = false;
        investigationHeld = false;
        heldInvestigateGoal = null;
        heldGoalReached = false;
        setAside.clear();
        lastGoals.clear();
        lineGoals.clear();
        lineHold = LineHold.None;
        route.clear();
        skip.reset();
        priorities.reset();
        skipDriving = false;
        checkoutTries.clear();
        travelBearings.clear();
        lastBearingGoal = null;
        pickedRandomDirection = false;
        lostYaw = 0;
        playerGoalAnnounced = false;
        intervalCounter = scanInterval.get() - 3;
        tickCounter = 0;
        armCompanionsNextTick = false;
        elytraGoal = null;
        elytraAskedAt = Integer.MIN_VALUE / 2;
        elytraPlanFailedAt = Integer.MIN_VALUE / 2;
        lastJumpAt = Integer.MIN_VALUE / 2;
        lastOpenAt = Integer.MIN_VALUE / 2;
        elytraHeldTillLanded = false;
        wasGliding = false;
        stuckGoal = null;
        unstuck.reset();
        lastRocketAt = 0;
        lastRocketCount = 99;
        shortageTicks = 0;
        regearTried = false;
        fighting = false;
        portalTicks = 0;
        lastHealth = -1;
        lastHurtAt = Integer.MIN_VALUE / 2;
        quietReason = null;
        quietTicks = 0;
        trails = null;
        lastWorld = mc.world;
        ticksSinceJoin = JOIN_GRACE_TICKS;
        emptyInventoryTicks = 0;
        loggingOff = false;
        resetInvestigationWatch();
        resetBacktrackWatch();
    }

    //--- across a disconnect -----------------------------------------------------------------------------------

    //a logoff the follower decided on itself: it is done with what it was doing, and the next join starts
    //afresh. The world is only left some ticks later, so it stands until the follower is reset then
    private boolean loggingOff = false;

    //more goals set aside than this are not worth writing every few seconds
    private static final int MAX_KEPT_CHUNKS = 4000;

    /** What {@link PersistentState} keeps of the follower. Null when off. */
    public JsonObject saveState() {
        if (!isActive() || loggingOff) return null;

        JsonObject o = new JsonObject();
        o.addProperty("mode", (modeBefore == null ? overworldFollowMode.get() : modeBefore).name());
        if (priorities.active() != null) o.addProperty("level", priorities.active().number());
        o.addProperty("status", status.name());
        StateJson.put(o, "goal", goal);
        StateJson.put(o, "stuckGoal", stuckGoal);
        StateJson.put(o, "returnGoal", returnGoal);
        o.addProperty("returnYaw", returnYaw);
        StateJson.put(o, "trailSpot", trailSpot);
        o.addProperty("trailSpotYaw", trailSpotYaw);
        o.addProperty("goalReached", investigateInitialGoalReached);
        o.addProperty("investigateYaw", investigateYaw);
        if (status == Status.ExploreArea && investigating()) {
            o.addProperty("investigationHeld", true);
            StateJson.put(o, "heldInvestigateGoal", heldInvestigateGoal);
            o.addProperty("heldGoalReached", heldGoalReached);
        }
        if (pickedRandomDirection) o.addProperty("lostYaw", lostYaw);

        StateJson.put(o, "setAside", setAside, MAX_KEPT_CHUNKS);
        StateJson.put(o, "skipSetAside", skip.setAside(), MAX_KEPT_CHUNKS);

        JsonArray bearings = new JsonArray();
        for (double bearing : travelBearings) bearings.add(bearing);
        o.add("bearings", bearings);
        StateJson.put(o, "lastBearingGoal", lastBearingGoal);

        o.addProperty("regearTried", regearTried);
        return o;
    }

    /**
     * Back from a disconnect: the goal, the investigation or the way back as they were, and what the
     * run had set aside. A follow mode changed since starts afresh. A regear being picked up as well
     * has the account first, and {@link #regearFinished} hands it on. Says what was picked up, or null.
     */
    public String resumeState(JsonObject o, boolean regearing) {
        //without the regear it was for, the shortage gets its regear afresh
        regearTried = regearing && StateJson.bool(o, "regearTried");

        FollowMode savedMode = StateJson.constant(o, "mode", FollowMode.class, null);
        if (increasePriority.get() && savedMode != null && o.has("level") && o.get("level").isJsonPrimitive()) {
            priorities.restore(o.get("level").getAsInt(), savedMode);
        }
        if (savedMode != currentMode()) return null;

        setAside.addAll(StateJson.chunks(o, "setAside"));
        skip.setAside(StateJson.chunks(o, "skipSetAside"));

        if (o.get("bearings") instanceof JsonArray bearings) {
            for (JsonElement bearing : bearings) if (bearing.isJsonPrimitive()) travelBearings.add(bearing.getAsDouble());
        }
        lastBearingGoal = StateJson.chunkPos(o, "lastBearingGoal");

        trailSpot = StateJson.chunkPos(o, "trailSpot");
        trailSpotYaw = (float) StateJson.number(o, "trailSpotYaw", 0);
        pickedRandomDirection = o.has("lostYaw");
        lostYaw = (float) StateJson.number(o, "lostYaw", 0);

        Status saved = StateJson.constant(o, "status", Status.class, Status.Following);
        goal = StateJson.chunkPos(o, "goal");
        returnGoal = StateJson.chunkPos(o, "returnGoal");
        returnYaw = (float) StateJson.number(o, "returnYaw", 0);
        stuckGoal = StateJson.chunkPos(o, "stuckGoal");

        //an investigation is nothing without the spot it turned aside at, nor a way back without a goal
        boolean whole = switch (saved) {
            case Investigating -> goal != null && returnGoal != null;
            case Backtracking, ExploreArea -> goal != null;
            default -> true;
        };
        //a soft stuck is the walk it was in the middle of, which is gone
        status = whole && saved != Status.Stuck ? saved : Status.Following;

        //an area explored in the middle of an investigation, the investigation held for it
        investigationHeld = status == Status.ExploreArea && returnGoal != null && StateJson.bool(o, "investigationHeld");
        if (investigationHeld) {
            heldInvestigateGoal = StateJson.chunkPos(o, "heldInvestigateGoal");
            heldGoalReached = StateJson.bool(o, "heldGoalReached");
        }

        if (status == Status.Investigating || investigationHeld) {
            if (status == Status.Investigating) investigateInitialGoalReached = StateJson.bool(o, "goalReached");
            ChunkPos toward = investigationHeld && heldInvestigateGoal != null ? heldInvestigateGoal : goal;
            investigateFromX = mc.player.getX();
            investigateFromZ = mc.player.getZ();
            investigateYaw = StateJson.number(o, "investigateYaw", TrailGoals.yawTowards(toward.getCenterX() - investigateFromX, toward.getCenterZ() - investigateFromZ));
        }
        if (returnGoal != null) buildReturnArea(returnGoal);

        if (!regearing) regearFinished();
        return "trail-follower is " + status + (goal == null ? "" : " to " + goal)
            + (investigationHeld ? ", the investigation held meanwhile" : "")
            + (investigating() ? ", back to " + returnGoal + " afterwards" : "");
    }

    /** clear-state: the follower starts afresh where it is. Says what was dropped, or null. */
    public String clearTrail() {
        if (!isActive()) return null;

        Status was = status;
        ChunkPos had = goal;
        unstuck.deactivate();
        resetState();

        //a regear under way walks by baritone as well
        AutoRegear regear = regear();
        if (mc.player != null && (regear == null || !regear.currentlyRegearing)) {
            Pathing.cancel();
            releaseMovementKeys();
        }
        return "trail-follower starts afresh" + (had == null ? "" : " instead of " + was + " to " + had);
    }

    /** The regear is over: the follower carries on from where it was, flight and all. */
    public void regearFinished() {
        AutoRegear regear = regear();
        if (regear != null) regear.currentlyRegearing = false;

        intervalCounter = scanInterval.get() - 3;
        shortageTicks = 0;
        fighting = false;
        quietReason = null;
        quietTicks = 0;
        elytraGoal = null;

        if (mc.player == null) return;
        unstuck.abort();
        Pathing.cancel();
        releaseMovementKeys();
    }

    /** A regear that never got going does not count as the one try a shortage gets. */
    public void allowRegearAgain() {
        regearTried = false;
    }

    private void armCompanionModules() {
        arm(BetterAutoLog.class, toggleBetterAutoLog);
        arm(BlackBox.class, toggleBlackBox);
        arm(AutoTotem.class, toggleAutoTotem);
        arm(AutoEat.class, toggleAutoEat);
        arm(AutoGap.class, toggleAutoGap);
        arm(AutoReconnect.class, toggleAutoReconnect);
        arm(ChunkDataManager.class, toggleChunkDataManager);
        arm(ChunkAnalysis.class, toggleChunkAnalysis);
        arm(Indicators.class, toggleIndicators);
        arm(PortalSkipDetector.class, togglePortalSkipDetector);
        arm(StashAlert.class, toggleStashAlert);
        arm(AutoTimer.class, toggleAutoTimer);
        arm(AutoEXP.class, toggleAutoExp);
    }

    private void arm(Class<? extends Module> type, Setting<Boolean> wanted) {
        if (!wanted.get()) return;
        Module module = Modules.get().get(type);
        if (module != null && !module.isActive()) module.toggle();
    }

    @Override
    public WWidget getWidget(GuiTheme theme) {
        WHorizontalList list = theme.horizontalList();

        WButton centre = list.add(theme.button("Centre here")).widget();
        centre.action = () -> {
            //the settings screen is reachable from the title screen, where there is no player
            if (mc.player == null) return;
            areaX.set(mc.player.getBlockX());
            areaZ.set(mc.player.getBlockZ());
            spiralStep.set(0);
            gridStep.set(0);
        };

        return list;
    }

    //--- why the follower is saying nothing --------------------------------------------------------------

    private String quietReason;
    private int quietTicks;
    private static final int QUIET_TICKS = 20 * 20;
    private static final int QUIET_REPEAT_TICKS = 60 * 20;

    void quiet(String reason) {
        if (!reason.equals(quietReason)) {
            quietReason = reason;
            quietTicks = 0;
            return;
        }

        quietTicks++;
        if (quietTicks != QUIET_TICKS && !(quietTicks > QUIET_TICKS && quietTicks % QUIET_REPEAT_TICKS == 0)) return;

        chat.important("[TrailFollower] nothing doing for " + (quietTicks / 20) + "s: " + reason);
        HighwayScanAddon.LOG.info("TrailFollower: quiet for {}s: {}", quietTicks / 20, reason);
    }

    private void working() {
        if (quietReason != null && quietTicks >= QUIET_TICKS) {
            chat.important("[TrailFollower] going again after " + (quietTicks / 20) + "s (" + quietReason + ")");
        }
        quietReason = null;
        quietTicks = 0;
    }

    //--- the tick ------------------------------------------------------------------------------------------------

    private ClientWorld lastWorld = null;
    private int ticksSinceJoin = 0;
    private int emptyInventoryTicks = 0;
    //whether the follower is out of the lava escape's way, so it carries on once the escape is over
    private boolean standingAsideForLava = false;

    /** The skip route in the world, as the radar draws it: the stops as outlines, the line from the account on. */
    @EventHandler
    private void onRender(Render3DEvent event) {
        if (!isActive() || !renderSkipRoute.get() || mc.player == null || PlayerUtils.getDimension() != Dimension.Overworld) return;
        if (!isSkip(currentMode())) return;

        SkipRoute route = skip.route;
        int next = route.index();
        var at = mc.player.getLerpedPos(event.tickDelta);
        double y = at.y;

        for (int i = 0; i < route.steps.size(); i++) {
            SkipPlanner.Step step = route.steps.get(i);
            if (!step.target()) continue;
            double x1 = step.x() * (double) SkipRoute.CELL_BLOCKS;
            double z1 = step.z() * (double) SkipRoute.CELL_BLOCKS;
            double x2 = x1 + SkipRoute.CELL_BLOCKS;
            double z2 = z1 + SkipRoute.CELL_BLOCKS;
            SettingColor color = i < next ? skipRouteDoneColor.get() : skipRouteColor.get();
            event.renderer.line(x1, y, z1, x2, y, z1, color);
            event.renderer.line(x2, y, z1, x2, y, z2, color);
            event.renderer.line(x2, y, z2, x1, y, z2, color);
            event.renderer.line(x1, y, z2, x1, y, z1, color);
        }

        double fromX = at.x;
        double fromZ = at.z;
        for (int i = next; i < route.steps.size(); i++) {
            SkipPlanner.Step step = route.steps.get(i);
            double toX = SkipRoute.centreX(step);
            double toZ = SkipRoute.centreZ(step);
            event.renderer.line(fromX, y, fromZ, toX, y, toZ, skipRouteColor.get());
            fromX = toX;
            fromZ = toZ;
        }
    }

    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        if (!isActive() || mc.world == null || mc.player == null) return;

        if (mc.world != lastWorld) {
            lastWorld = mc.world;
            ticksSinceJoin = 0;
            elytraGoal = null;
            unstuck.abort();
        }
        ticksSinceJoin++;

        if (armCompanionsNextTick) {
            armCompanionsNextTick = false;
            armCompanionModules();
        }

        //only just joined: what it was doing before the disconnect comes first
        if (PersistentState.holding()) {
            if (HighwayScan.inEndLoginLimbo()) {
                stopFlying();
                quiet("sat in the login limbo at " + mc.player.getBlockX() + " " + mc.player.getBlockZ());
            }
            return;
        }

        if (!HighwayScan.inEndLoginLimbo()) trailFilter();

        modeBefore = currentMode();

        //The lava escape has the account: its keys, its Baritone, its elytra, its hotbar slots. The
        //Pitch40 flight goes off once, the stuck handling drops what it had going, and nothing else is
        //done -- the stuck watch and the hardstuck guard included -- until it is out.
        if (LavaEscape.get().isEscaping()) {
            if (!standingAsideForLava) {
                standingAsideForLava = true;
                unstuck.standAside();
                elytraGoal = null;
                AddonElytraFly efly = efly();
                if (efly != null && efly.isActive()) efly.toggle();
                chat.debug("[TrailFollower] the lava escape has the account -- standing aside");
            }
            quiet("standing aside for the lava escape");
            return;
        }

        //out again: carried on from wherever the escape left the account, as after a regear
        if (standingAsideForLava) {
            standingAsideForLava = false;
            chat.debug("[TrailFollower] the lava escape is over -- carrying on from here");
            regearFinished();
        }

        //a glide that has just hit a wall is turned away from it before anything else gets a say
        if (unstuck.tickWallTurn()) {
            quiet("turning away from the wall just hit");
            return;
        }

        //too little ground covered for minutes while the follower drives the account logs off
        if (unstuck.tickHardstuckGuard(drivingTheAccount())) return;

        if (ticksSinceJoin < JOIN_GRACE_TICKS) {
            stopFlying();
            quiet("just arrived in this world -- giving the inventory " + (JOIN_GRACE_TICKS / 20) + "s to come in");
            return;
        }

        if (mc.player.getInventory().isEmpty()) {
            if (++emptyInventoryTicks < EMPTY_INVENTORY_GRACE_TICKS) {
                quiet("the inventory is empty -- waiting for it to come in");
                return;
            }
        } else {
            emptyInventoryTicks = 0;
        }

        AutoRegear regear = regear();
        if (regear != null && regear.currentlyRegearing) {
            quiet("waiting on AutoRegear, which says it is still regearing");
            return;
        }

        if (lagPause.get() && TickRate.INSTANCE.getTimeSinceLastTick() >= 1f) {
            quiet("paused on lag: " + Math.round(TickRate.INSTANCE.getTimeSinceLastTick()) + "s since the server last ticked");
            return;
        }

        tickCounter++;
        if (tickCounter < 10) return;

        working();

        //wedged in a gap too low to stand up in: crawled out of by hand
        if (unstuck.continueGapEscape()) return;

        //Baritone unable to plan the flight from here for too long, and the soul sand of a walk
        unstuck.checkSegmentFailures();
        unstuck.checkWallWalk();
        unstuck.digSoulSandWhileWalking();

        if (!keepSupplied()) return;

        checkToggleKillAura();

        if (logOnStandingInPortal.get() && mc.world.getBlockState(mc.player.getBlockPos()).isOf(Blocks.NETHER_PORTAL)) {
            if (++portalTicks >= portalLogoffDelay.get() * 20) {
                disconnect("standing in a portal for " + portalLogoffDelay.get() + "s");
                return;
            }
        } else {
            portalTicks = 0;
        }

        //a walk that stands somewhere to take off from or has stopped walking is ended, and the digs
        //own the account while they last
        if (unstuck.tickBeforeDecisions()) return;

        //the stuck check, every stuck-interval ticks
        unstuck.tickStuckWatch(!leaveFlightAlone && wantFlight && goal != null);
        watchHover();

        //A stuck walk holds the decisions off: it sets the counter below zero. Where it runs out, a
        //walk still walking under a ceiling is given its time again (the tick is over), and any other
        //walk ends here before the decision.
        intervalCounter++;
        if (intervalCounter > scanInterval.get()) {
            if (unstuck.scanGateHoldsWalk()) return;
            decide();
        }

        //a decision can log off
        if (!isActive() || mc.player == null || mc.world == null) return;

        if (skipDriving) advanceSkip();

        //the walk the stuck check or a refused takeoff asked for
        if (unstuck.startWalkingNextTick) unstuck.startRequestedWalk();

        //a walk is no place for a flight or a takeoff
        if (unstuck.walking()) {
            unstuck.cancelTakeoff();
            return;
        }

        fly();
    }

    /** Whether the follower is driving the account, for the hardstuck guard: flying at a goal, or working its way out of somewhere. */
    private boolean drivingTheAccount() {
        if (HighwayScan.inEndLoginLimbo() || ticksSinceJoin < JOIN_GRACE_TICKS) return false;
        AutoRegear regear = regear();
        if (regear != null && regear.currentlyRegearing) return false;
        if (lagPause.get() && TickRate.INSTANCE.getTimeSinceLastTick() >= 1f) return false;
        return (!leaveFlightAlone && wantFlight && goal != null) || unstuck.working();
    }

    //--- what the stuck handling reads --------------------------------------------------------------

    @EventHandler
    private void onReceiveMessage(ReceiveMessageEvent event) {
        if (event.getMessage() == null || mc.player == null) return;
        String text = event.getMessage().getString();
        //the first failure since the flight was last asked for: the rest of a burst is the same one
        if ((text.contains("Failed to compute path to destination") || text.contains("Failed to compute next segment")
            || text.contains("Failed to recompute segment")) && elytraPlanFailedAt <= elytraAskedAt) {
            elytraPlanFailedAt = tickCounter;
        }
        unstuck.onChatMessage(text);
    }

    @EventHandler
    private void onPacketReceive(PacketEvent.Receive event) {
        if (!(event.packet instanceof EntityDamageS2CPacket packet)) return;
        if (mc.player == null || packet.entityId() != mc.player.getId()) return;

        String type;
        try {
            type = packet.sourceType().value().msgId();
        } catch (Exception e) {
            type = "unknown";
        }
        unstuck.noteHurt(type);
    }

    //--- deciding ------------------------------------------------------------------------------------------------

    //whether the decision just made wants the account in the air; Passive leaves the flight alone
    private boolean wantFlight = false;
    private boolean leaveFlightAlone = false;
    //a goal let go with the next one not picked yet: no reason to end a glide, which would start over
    private boolean betweenGoals = false;

    private void decide() {
        intervalCounter = 0;
        wantFlight = true;
        leaveFlightAlone = false;
        betweenGoals = false;
        skipDriving = false;

        FollowMode mode = currentMode();

        //the end of a travel's leg, else the website's goal, takes over from every mode
        Travel travel = Travel.get();
        ChunkPos travelling = travel == null ? null : travel.flightGoal();
        RemoteFoundation remote = RemoteFoundation.get();
        ChunkPos website = travelling != null ? travelling : ignoreWebsiteGoal.get() || remote == null ? null : remote.remoteGoalHere();
        if (website != null) {
            if (!website.equals(goal)) chat.important("[TrailFollower] flying to " + (travelling != null ? "the end of travel's leg " : "the website's goal ") + website);
            goal = website;
            //whatever the trail had going is dropped: the website's goal is followed afresh after it
            status = Status.Following;
            returnGoal = null;
            returnArea.clear();
            investigateInitialGoalReached = false;
            stuckGoal = null;
            lineHold = LineHold.None;
            return;
        }

        //where the stuck handling sent an account stuck in the air is flown to the end, whatever the mode
        if (holdStuckGoal()) return;

        //the priority level to follow, and what was going on dropped when it is another one
        if (increasePriority.get() && priorities.pick()) {
            levelChanged();
            mode = currentMode();
        }

        //the soft stuck only means something to the trail modes, which follow afresh after it
        if (status == Status.Stuck && !followsTrail(mode)) status = Status.Following;

        switch (mode) {
            case Stay -> {
                goal = null;
                wantFlight = false;
            }
            case Passive -> {
                goal = null;
                leaveFlightAlone = true;
            }
            case PlayerGoal -> decidePlayerGoal();
            case Spiral, Grid -> decidePattern(mode);
            case Line -> decideLine();
            case Skip, SkipNew -> decideSkip(mode);
            default -> decideTrail(mode);
        }

        if (goal == null && status != Status.Lost) wantFlight = false;

        //the next goal is picked with the next tick rather than an interval later
        if (goal == null && status == Status.Following && followsTrail(mode)) {
            betweenGoals = true;
            intervalCounter = scanInterval.get();
        }
    }

    /** Another priority level, or another mode of it: whatever the one before had going is put down. */
    private void levelChanged() {
        status = Status.Following;
        goal = null;
        returnGoal = null;
        returnArea.clear();
        investigateInitialGoalReached = false;
        skipDriving = false;
        lineGoals.clear();
        lineHold = LineHold.None;
        pickedRandomDirection = false;
        route.clear();
    }

    //the goal TrailUnstuck sent an account stuck in the air to -- midair-stuck-blocks along the
    //travel direction -- held over the mode's own decisions until reached or no nearer
    ChunkPos stuckGoal = null;

    /** TrailUnstuck: an account stuck in the air is sent here, as a backtrack, and the flight asked for afresh. */
    void sendToStuckGoal(ChunkPos away) {
        goal = away;
        stuckGoal = away;
        lineHold = LineHold.None;
        skipDriving = false;
        if (followsTrail(currentMode())) status = Status.Backtracking;
        resetBacktrackWatch();
        elytraGoal = null;
        wantFlight = true;
        leaveFlightAlone = false;
    }

    /** True while the stuck goal is still being flown to; reached, given up or replaced, it is let go. */
    private boolean holdStuckGoal() {
        if (stuckGoal == null) return false;

        //a goal held on the line is the line's alone, and flown to properly: the radius goals otherwise
        //count as reached at is more than line-predict is ahead
        boolean onLine = lineHold != LineHold.None;
        boolean done = !stuckGoal.equals(goal) || reached(stuckGoal, onLine ? LINE_HOLD_REACHED_CHUNKS : reachedChunks())
            || onLine && !lineInNether();
        boolean stalled = !done && backtrackStalled();
        if (!done && !stalled) return true;

        if (stalled) chat.important("[TrailFollower] got no nearer to " + stuckGoal + " in " + backtrackTimeoutSeconds.get() + "s -- deciding afresh");
        else chat.debug("[TrailFollower] done with the stuck goal " + stuckGoal);

        if (stuckGoal.equals(goal)) goal = null;
        stuckGoal = null;
        //held and not got to, the line's goal is tried once more from further on, by decideLine()
        lineHold = stalled && lineHold == LineHold.Goal ? LineHold.Stalled : LineHold.None;
        if (status == Status.Backtracking) status = Status.Following;
        resetBacktrackWatch();
        return false;
    }

    //--- the line ------------------------------------------------------------------------------------------

    /** What the line holds on to: nothing, the goal that kept coming back, that one given up, or one further on. */
    private enum LineHold { None, Goal, Stalled, Further }

    private LineHold lineHold = LineHold.None;
    //the goals the line has chosen, one entry each time the choice moved on by more than a chunk
    private final List<ChunkPos> lineGoals = new ArrayList<>();

    private boolean lineInNether() {
        return inNether() && currentMode() == FollowMode.Line;
    }

    /**
     * The line's goal moves with the account. In the nether, where Baritone's way round something can
     * lead back along the line, that pulls the goal back as well, the way to the new goal leads forward
     * again, and so on for good. So a goal that keeps coming back is held and flown to as a backtrack,
     * as the old hunt did; got no nearer to in backtrack-timeout-seconds, one midair-stuck-blocks
     * further along the line is. Flying ahead never brings a goal back, and one detour only twice.
     */
    private void decideLine() {
        goal = nextLineChunkAhead(linePredict.get());

        if (goal == null || !inNether()) {
            lineGoals.clear();
            lineHold = LineHold.None;
            return;
        }

        if (lineHold == LineHold.Stalled) {
            holdOnLine(LineHold.Further, Math.max(linePredict.get() * 2, midairStuckBlocks.get() / 16));
            return;
        }

        if (!lineGoals.isEmpty() && near(goal, lineGoals.get(lineGoals.size() - 1))) return;

        int same = 0;
        for (ChunkPos earlier : lineGoals) if (near(goal, earlier)) same++;

        lineGoals.add(goal);
        while (lineGoals.size() > LINE_LAST_GOALS) lineGoals.remove(0);

        if (same >= LINE_SAME_GOAL_LIMIT) holdOnLine(LineHold.Goal, linePredict.get());
    }

    private void holdOnLine(LineHold hold, int chunksAhead) {
        goal = nextLineChunkAhead(Math.max(chunksAhead, LINE_HOLD_MIN_CHUNKS));
        stuckGoal = goal;
        lineHold = hold;
        lineGoals.clear();
        status = Status.Backtracking;
        resetBacktrackWatch();
        chat.important("[TrailFollower] " + (hold == LineHold.Goal ? "going back and forth on the line" : "further along the line then") + " -- backtracking to " + goal);
    }

    private static boolean near(ChunkPos a, ChunkPos b) {
        return Math.abs(a.x - b.x) <= 1 && Math.abs(a.z - b.z) <= 1;
    }

    //--- the filter ------------------------------------------------------------------------------------------

    /** The filter's bounds as they stand, in blocks; null with use-filter off. */
    public record FilterBounds(int west, int east, int north, int south) {
        public boolean outside(int blockX, int blockZ) {
            return blockX > east || blockX < west || blockZ < north || blockZ > south;
        }
    }

    public FilterBounds filterBounds() {
        return useFilter.get() ? new FilterBounds(filterWest.get(), filterEast.get(), filterNorth.get(), filterSouth.get()) : null;
    }

    /** Whether a chunk of the account's dimension lies outside the filter, tested at its first block; never with use-filter off. */
    public boolean filtered(ChunkPos chunk) {
        FilterBounds bounds = filterBounds();
        return bounds != null && bounds.outside(chunk.getStartX(), chunk.getStartZ());
    }

    //when a filtered chunk an indicator fired at was last said in chat, wall-clock
    private long filteredSaidAtMs = 0;

    /**
     * For portal-skip-detector, indicators and trail-finder: whether a chunk an indicator names lies
     * outside the filter, so nothing is weighed, marked, chimed or logged off over -- what the follower
     * is told not to go for is nothing to react to either. Said in chat at most once every half minute.
     */
    public static boolean filteredOut(String who, String status, ChunkPos where) {
        TrailFollower follower = get();
        if (where == null || follower == null || !follower.filtered(where)) return false;

        HighwayScanAddon.LOG.info("{}: {} at {} is outside trail-follower's filter -- ignored", who, status, where);
        long now = System.currentTimeMillis();
        if (now - follower.filteredSaidAtMs > 30_000) {
            follower.filteredSaidAtMs = now;
            follower.chat.important("[" + who + "] " + status + " at " + where + " is outside trail-follower's filter -- ignored");
        }
        return true;
    }

    private boolean trailingFilterHere() {
        return switch (PlayerUtils.getDimension()) {
            case Overworld -> trailingFilterOverworld.get();
            case Nether -> trailingFilterNether.get();
            case End -> trailingFilterEnd.get();
        };
    }

    //the website's goal the trailing bounds are anchored on while it stands -- see anchorFilterOn()
    private BlockPos filterAnchor = null;

    /**
     * Every tick: the bounds set to trail are kept trailing-filter-offset blocks behind the account,
     * and only ever move towards it, so the band between them only narrows -- ground already covered
     * stops yielding goals to turn back to. While the website's goal stands they trail that goal
     * instead, which anchorFilterOn() has just let back in. Only with use-filter on, so switching it
     * on later starts from the bounds as they were set.
     */
    private void trailFilter() {
        if (!useFilter.get() || !trailingFilterHere()) return;

        int x = (int) Math.floor(mc.player.getX());
        int z = (int) Math.floor(mc.player.getZ());
        if (filterAnchor != null && RemoteFoundation.get().remoteGoal() != null) {
            x = filterAnchor.getX();
            z = filterAnchor.getZ();
        } else {
            filterAnchor = null;
        }

        int offset = trailingFilterOffset.get();
        //north and west are the low ends of their axes and only ever go up; south and east only come down
        if (trailingFilterNorth.get() && z - offset > filterNorth.get()) filterNorth.set(z - offset);
        if (trailingFilterSouth.get() && z + offset < filterSouth.get()) filterSouth.set(z + offset);
        if (trailingFilterWest.get() && x - offset > filterWest.get()) filterWest.set(x - offset);
        if (trailingFilterEast.get() && x + offset < filterEast.get()) filterEast.set(x + offset);
    }

    /**
     * A goal from the website: the trailing bounds moved as if the account already stood there,
     * backwards included -- a bound only ever creeps towards the account, so a goal behind one could
     * not be reached until somebody moved it by hand, and a goal far ahead says the ground between is
     * done with. They stay anchored on the goal until it is reached or dropped. Bounds not set to
     * trail are left alone.
     */
    public void anchorFilterOn(int x, int z) {
        filterAnchor = new BlockPos(x, 0, z);
        if (!useFilter.get() || (mc.world != null && !trailingFilterHere())) return;

        int offset = trailingFilterOffset.get();
        List<String> moved = new ArrayList<>();
        if (trailingFilterNorth.get() && filterNorth.get() != z - offset) { filterNorth.set(z - offset); moved.add("north " + (z - offset)); }
        if (trailingFilterSouth.get() && filterSouth.get() != z + offset) { filterSouth.set(z + offset); moved.add("south " + (z + offset)); }
        if (trailingFilterWest.get() && filterWest.get() != x - offset) { filterWest.set(x - offset); moved.add("west " + (x - offset)); }
        if (trailingFilterEast.get() && filterEast.get() != x + offset) { filterEast.set(x + offset); moved.add("east " + (x + offset)); }

        if (!moved.isEmpty()) {
            chat.important("[TrailFollower] trailing filter moved to the website's goal " + x + " " + z + ": " + String.join(", ", moved));
            HighwayScanAddon.LOG.info("TrailFollower: trailing filter anchored on the website's goal {} {}: {}", x, z, String.join(", ", moved));
        }
    }

    //--- the skip modes --------------------------------------------------------------------------------------

    //whether the goal is a step of the skip route, which moves on between the decisions
    private boolean skipDriving = false;

    private void decideSkip(FollowMode mode) {
        //whatever a trail mode had going before the mode was changed
        if (status != Status.Lost) status = Status.Following;
        returnGoal = null;
        returnArea.clear();

        if (!skip.route.finished() && SkipFlight.middleChunk(skip.route.current()).equals(goal) && backtrackStalled()) {
            chat.important("[TrailFollower] got no nearer to " + goal + " on the skip route in " + backtrackTimeoutSeconds.get() + "s -- leaving that spot out");
            skip.giveUpStep();
            resetBacktrackWatch();
        }

        //a priority level flies its skip modes on one route
        Priorities.Level level = increasePriority.get() ? priorities.active() : null;
        boolean area1d12 = level != null && level.skips() ? level.skip1d12() : mode == FollowMode.Skip;
        boolean newKinds = level != null && level.skips() ? level.skipNew() : mode == FollowMode.SkipNew;

        switch (skip.decide(area1d12, newKinds)) {
            case Flying -> {
                if (status == Status.Lost) chat.important("[TrailFollower] something to skip to again");
                status = Status.Following;
                pickedRandomDirection = false;
                skipDriving = true;
                advanceSkip();
            }
            case Planning -> {
                //a moment's work once the nether data is in, so it is asked after again soon; an account
                //in the air keeps going the way it was, one on the ground waits
                goal = mc.player.isGliding() ? chunkAhead(mc.player.getYaw(), SKIP_PLANNING_AHEAD) : null;
                intervalCounter = Math.max(0, scanInterval.get() - SKIP_PLANNING_TICKS);
            }
            case NothingLeft -> {
                //a priority level with nothing left to skip to: the next decision, at once, picks another
                if (level != null) {
                    skip.noteNothingLeft(area1d12, newKinds);
                    chat.debug("[TrailFollower] nothing left to skip to on priority level " + level.number());
                    goal = null;
                    intervalCounter = scanInterval.get();
                    return;
                }
                status = Status.Lost;
                switch (lostBehaviour.get()) {
                    case LogOff -> disconnect("lost: nothing left to skip to within " + skipRange.get() * SkipRoute.CELL_BLOCKS + " blocks");
                    case Stay -> {
                        goal = null;
                        wantFlight = false;
                    }
                    case PickRandom -> travelLostDirection("there is something to skip to in range");
                    case NextPrio -> nextPriority("lost: nothing left to skip to within " + skipRange.get() * SkipRoute.CELL_BLOCKS + " blocks");
                }
            }
        }
    }

    /** Every tick of a skip flight: on to the next step as soon as one is done, not only with the next decision. */
    private void advanceSkip() {
        ChunkPos next = skip.advance();
        if (next == null) {
            //the end of the route: decided on with the next tick, rather than an interval later -- unless
            //a walk is holding the decisions off
            if (intervalCounter >= 0) intervalCounter = scanInterval.get();
            return;
        }
        if (next.equals(goal)) return;

        goal = next;
        resetBacktrackWatch();
    }

    private ChunkPos chunkAhead(float yaw, int blocks) {
        double x = mc.player.getX() - Math.sin(Math.toRadians(yaw)) * blocks;
        double z = mc.player.getZ() + Math.cos(Math.toRadians(yaw)) * blocks;
        return new ChunkPos(BlockPos.ofFloored(x, 0, z));
    }

    private boolean playerGoalAnnounced = false;

    private void decidePlayerGoal() {
        ChunkPos target = new ChunkPos(playerGoalX.get() >> 4, playerGoalZ.get() >> 4);

        if (reached(target, reachedChunks())) {
            if (!playerGoalAnnounced) chat.important("[TrailFollower] at the player goal " + playerGoalX.get() + " " + playerGoalZ.get() + " -- staying here");
            playerGoalAnnounced = true;
            goal = null;
            return;
        }

        playerGoalAnnounced = false;
        goal = target;
    }

    private void decidePattern(FollowMode mode) {
        ChunkPos target = patternGoal(mode);
        int radius = mode == FollowMode.Spiral ? SPIRAL_REACHED_CHUNKS : GOAL_REACHED_CHUNKS_OVERWORLD;

        if (reached(target, radius)) {
            if (mode == FollowMode.Spiral) spiralStep.set(spiralStep.get() + 1);
            else gridStep.set(gridStep.get() + 1);
            target = patternGoal(mode);
            chat.debug("[TrailFollower] " + mode + " turn reached -- on to " + target);
        }

        goal = target;
    }

    //--- the trail modes -------------------------------------------------------------------------------------

    //goals set aside for this run: reached ones (the analysis clears a goal only once the ground
    //around it has come in, which is nearer than a goal counts as reached), and ones the account
    //could not get at. Kept in memory only; the goal data is not touched
    private final Set<ChunkPos> setAside = new HashSet<>();
    private final List<ChunkPos> lastGoals = new ArrayList<>();

    //where the account last plainly followed the trail, and the way it was heading there: where an
    //investigation comes back to
    private ChunkPos trailSpot = null;
    private float trailSpotYaw = 0;

    private boolean pickedRandomDirection = false;
    private float lostYaw = 0;

    private void decideTrail(FollowMode mode) {
        //a new 1.12 area is flown to and explored first. Over an investigation only one inside its
        //radius, the investigation held meanwhile; one further off waits for the investigation to end
        if (status != Status.ExploreArea && exploreApplies(mode)) {
            AreaAnalysis area = AreaAnalysis.get();
            ChunkPos found = area == null ? null : area.takeLatestAreaGoal1d12(chunk -> !outsideInvestigateRadius(chunk));
            if (found != null) {
                chat.important("[TrailFollower] new 1.12 area at " + found + " -- exploring it");
                route.clear();
                setExploreGoal(found);
            }
        }

        //a goal reached is set aside, whatever the status; an area's spots count by their own radius
        if (goal != null && status != Status.Investigating && status != Status.ExploreArea
            && reached(goal, status == Status.Backtracking && goal.equals(returnGoal) ? RETURN_REACHED_CHUNKS : reachedChunks())) {
            goalReached();
        }

        switch (status) {
            case Following -> following(mode);
            case Backtracking -> backtracking(mode);
            case Investigating -> investigating(mode);
            case ExploreArea -> exploring(mode);
            case Lost -> lost(mode);
            case Stuck -> {
                //the soft stuck: whatever was going on is put down, and the trail followed afresh
                status = Status.Following;
                following(mode);
            }
        }
    }

    //--- explore-areas ---------------------------------------------------------------------------------------

    //the walk planned over the area being checked out -- the radar draws it
    public final CheckoutRoute route = new CheckoutRoute();
    //how often the flight has set off for each spot: a spot set off for four times is given up
    private final Map<ChunkPos, Integer> checkoutTries = new HashMap<>();
    private static final int CHECKOUT_MAX_TRIES = 3;

    /** Whether explore-areas applies: on, in the nether, following the recent trail. */
    private boolean exploreApplies(FollowMode mode) {
        return exploreAreas.get() && inNether() && mode == FollowMode.Recent;
    }

    private boolean isCheckoutSpot(ChunkPos chunk) {
        if (chunk == null || chunkData().getCheckoutCandidate(chunk) != 1 || filtered(chunk)) return false;
        return !(ignoreAreasOn1d12.get() && chunkData().oldTerrain(chunk));
    }

    private boolean spotReached(ChunkPos chunk) {
        return ChunkDataManager.withinCheckoutReach(mc.player.getChunkPos(), chunk);
    }

    /*
     * Baritone's elytra comes no nearer to a spot than the last node of the path it could plan, and
     * when it finds nowhere to land there it circles that node for good. A spot's middle at Y 64 is
     * often in the ground, and the last node then lies three or four chunks off -- outside the reach
     * a spot counts as seen in, while the account hangs in the air with the spot in plain sight
     * until the stuck check gives the spot up as one it could not get to. Gliding slower than
     * HOVER_SPEED for HOVER_TICKS in a row is that circling, and a spot within HOVER_REACH_BLOCKS
     * of it counts as seen -- every reading a spot is checked out for is in sight from there.
     */
    private static final double HOVER_SPEED = 6;   //blocks a second
    private static final int HOVER_TICKS = 40;
    private static final double HOVER_REACH_BLOCKS = 80;
    private int hoverTicks = 0;

    private void watchHover() {
        double speed = Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z) * 20;
        hoverTicks = mc.player.isGliding() && speed < HOVER_SPEED ? hoverTicks + 1 : 0;
    }

    private boolean hoveringNear(ChunkPos chunk) {
        return hoverTicks >= HOVER_TICKS
            && Math.hypot(chunk.getCenterX() - mc.player.getX(), chunk.getCenterZ() - mc.player.getZ()) < HOVER_REACH_BLOCKS;
    }

    private boolean withinFollowRange(ChunkPos chunk) {
        return Math.hypot(chunk.getCenterX() - mc.player.getX(), chunk.getCenterZ() - mc.player.getZ()) < followRange();
    }

    /**
     * The next step of the walk over the area at hand, with a new plan made once the last one is
     * flown to the end. Null when there is no area to check out within follow range.
     */
    private ChunkPos nextCheckoutStep() {
        ChunkPos step = route.pendingStep(this::isCheckoutSpot, this::spotReached, this::outsideInvestigateRadius, this::withinFollowRange);
        if (step != null) return step;

        ChunkPos at = mc.player.getChunkPos();
        ChunkPos seed = checkoutSeed(at, headingYaw());
        if (seed == null) seed = nearestCheckoutSpot(at);
        if (seed == null || !withinFollowRange(seed)) return null;

        route.lay(seed, this::isCheckoutSpot, this::spotReached, checkoutClusterGap.get(), at, travelDirX(), travelDirZ());
        if (!route.isEmpty()) chat.important("[TrailFollower] " + route.plan.size() + " spot" + (route.plan.size() == 1 ? "" : "s") + " to check out, starting at " + route.plan.get(0));

        return route.pendingStep(this::isCheckoutSpot, this::spotReached, this::outsideInvestigateRadius, this::withinFollowRange);
    }

    //the spot within checkoutDistance lying furthest off the heading: what the hunt has just flown past
    private ChunkPos checkoutSeed(ChunkPos from, double yaw) {
        int reach = checkoutDistance.get();
        ChunkPos best = null;
        double bestAngle = 0;

        for (int x = -reach; x <= reach; x++) {
            for (int z = -reach; z <= reach; z++) {
                ChunkPos candidate = new ChunkPos(from.x + x, from.z + z);
                if (!isCheckoutSpot(candidate) || outsideInvestigateRadius(candidate) || spotReached(candidate)) continue;

                double angle = Math.abs(TrailGoals.angleDiff(yaw, -Math.toDegrees(Math.atan2(x, z))));
                if (angle > bestAngle) {
                    bestAngle = angle;
                    best = candidate;
                }
            }
        }

        return best;
    }

    //the nearest spot within follow range, by Manhattan distance; inside the investigate radius while one is under way
    private ChunkPos nearestCheckoutSpot(ChunkPos from) {
        int reach = (int) Math.ceil(followRange() / 16.0);
        ChunkPos nearest = null;
        int bestDistance = Integer.MAX_VALUE;

        for (int x = -reach; x <= reach; x++) {
            for (int z = -reach; z <= reach; z++) {
                int distance = Math.abs(x) + Math.abs(z);
                if (distance >= bestDistance) continue;

                ChunkPos candidate = new ChunkPos(from.x + x, from.z + z);
                if (!isCheckoutSpot(candidate) || spotReached(candidate) || outsideInvestigateRadius(candidate)) continue;

                bestDistance = distance;
                nearest = candidate;
            }
        }

        return nearest;
    }

    private void setExploreGoal(ChunkPos target) {
        if (!target.equals(goal)) {
            resetBacktrackWatch();
            hoverTicks = 0;
        }

        //an investigation is held for the area, not ended: picked up again at its goal afterwards
        if (status == Status.Investigating) {
            investigationHeld = true;
            heldInvestigateGoal = goal;
            heldGoalReached = investigateInitialGoalReached;
            chat.important("[TrailFollower] investigation held while an area is checked out -- back to it afterwards");
        } else if (status != Status.ExploreArea) {
            investigationHeld = false;
        }

        goal = target;
        status = Status.ExploreArea;
    }

    /**
     * Sets off for a spot of the plan. Set off for more than CHECKOUT_MAX_TRIES times without getting
     * there, it is given up instead and false comes back. Only a departure counts, not a scan that
     * finds the flight still on its way.
     */
    private boolean departTo(ChunkPos spot) {
        int tries = checkoutTries.getOrDefault(spot, 0);
        if (tries > CHECKOUT_MAX_TRIES) {
            chat.debug("[TrailFollower] set off for " + spot + " " + tries + " times without getting there -- giving it up");
            chunkData().putCheckoutCandidate(spot, -1);
            return false;
        }

        if (!spot.equals(goal)) checkoutTries.put(spot, tries + 1);
        setExploreGoal(spot);
        return true;
    }

    /** The next spot of the area set off for, a second ask when the first was given up; false with none. */
    private boolean exploreNext() {
        for (int ask = 0; ask < 2; ask++) {
            ChunkPos next = nextCheckoutStep();
            if (next == null) return false;
            if (departTo(next)) return true;
        }
        return false;
    }

    /**
     * Checking an area out. A spot reached is taken off; a trail passed behind is investigated first
     * (it comes back to the trail, not to this spot); then the next spot of the plan. With none left,
     * back to the investigation held for the area, else back to where the trail was left, or following
     * on from here. While an investigation is held, no trail passed behind starts another. A spot the flight gets no nearer to
     * for backtrack-timeout-seconds -- or gets stuck on the way to -- is marked suspicious and given up.
     */
    private void exploring(FollowMode mode) {
        chat.debug(".ExploreArea");

        if (goal != null) {
            boolean checkout = isCheckoutSpot(goal);
            boolean hovered = checkout && !spotReached(goal) && hoveringNear(goal);
            if (checkout ? spotReached(goal) || hovered : reached(goal, reachedChunks())) {
                if (checkout) chunkData().putCheckoutCandidate(goal, -1);
                chat.debug("[TrailFollower] " + (checkout ? "checkout spot" : "area") + " reached: " + goal
                    + (hovered ? " (Baritone circles " + Math.round(Math.hypot(goal.getCenterX() - mc.player.getX(), goal.getCenterZ() - mc.player.getZ())) + " blocks off it)" : ""));
                //the time spent circling is not the next spot's stuck
                if (hovered) unstuck.restartStuckMeasures();
                goal = null;
            } else if (backtrackStalled()) {
                if (!giveUpCheckoutSpot("no nearer in " + backtrackTimeoutSeconds.get() + "s")) {
                    chat.important("[TrailFollower] got no nearer to the area at " + goal + " -- exploring from here");
                    goal = null;
                }
            }
        }

        ChunkPos passed = investigating() ? null : passedGoal(mode);
        if (passed != null) {
            startInvestigation(passed);
            return;
        }

        //on the way to a new 1.12 area: flown to before its spots are planned
        if (goal != null && !isCheckoutSpot(goal)) return;

        if (exploreNext()) return;

        //the area is done with
        route.clear();
        goal = null;

        if (investigating()) {
            resumeInvestigation();
            return;
        }

        if (trailSpot != null && !reached(trailSpot, reachedChunks())) {
            chat.important("[TrailFollower] area explored -- back to the trail at " + trailSpot);
            goal = trailSpot;
            status = Status.Backtracking;
            resetBacktrackWatch();
        } else {
            status = Status.Following;
            intervalCounter = scanInterval.get();
        }
    }

    /**
     * A checkout spot that cannot be got to, while exploring: marked suspicious (something that keeps
     * an account away is usually something somebody built -- no indicator fires, though, since the
     * account found nothing, it only failed to look) and taken off, and the next decision comes at
     * once. False when the goal is no checkout spot.
     */
    boolean giveUpCheckoutSpot(String why) {
        if (status != Status.ExploreArea || !isCheckoutSpot(goal)) return false;

        chat.important("[TrailFollower] " + why + " to " + goal + " -- marking it suspicious and moving on");

        PortalSkipDetector detector = PortalSkipDetector.get();
        if (detector != null) detector.markSuspicious(goal, "could not be reached while checking an area out");
        chunkData().putCheckoutCandidate(goal, -1);

        goal = null;
        unstuck.checkoutGivenUp();
        intervalCounter = scanInterval.get();
        return true;
    }

    private void goalReached() {
        boolean returned = status == Status.Backtracking && goal.equals(returnGoal);
        chat.debug("[TrailFollower] reached " + goal);
        setAside.add(goal);
        goal = null;

        if (returned) {
            chat.debug("[TrailFollower] back where the investigation turned aside");
            mc.player.setYaw(returnYaw);
            returnGoal = null;
            returnArea.clear();
        }

        if (status == Status.Backtracking) {
            status = Status.Following;
            resetBacktrackWatch();
        }
    }

    //the skips every pick shares: goals set aside, and the investigate radius while one is under way
    boolean skipped(ChunkPos chunk) {
        return setAside.contains(chunk) || outsideInvestigateRadius(chunk) || filtered(chunk);
    }

    /** The goal best in line with the heading within follow range, or for Area the one nearest the area's centre. */
    private ChunkPos closeGoal(FollowMode mode) {
        if (mode == FollowMode.Area) {
            ChunkPos near = trails().nearestTo(TrailGoals.Source.Recent, areaX.get(), areaZ.get(), followRange(), this::skipped);
            trails().goalsInRange = near == null ? 0 : 1;
            return near;
        }

        double averageRadius = useCloseGoalAveraging.get() ? closeGoalAverageRadius.get() * 16.0 : 0;
        return trails().closeGoal(headingYaw(), sourcesOf(mode), 0, followRange(), this::skipped, averageRadius);
    }

    /** TrailUnstuck: the trail goal a stuck walk heads for -- the one best in line within follow range -- or null outside the trail modes. */
    ChunkPos closeTrailGoal() {
        FollowMode mode = currentMode();
        return followsTrail(mode) ? closeGoal(mode) : null;
    }

    /** With nothing in follow range: the nearest goal within max-backtrack-range, or for Area the one nearest the centre. */
    private ChunkPos continuationGoal(FollowMode mode) {
        if (mode == FollowMode.Area) {
            return trails().nearestTo(TrailGoals.Source.Recent, areaX.get(), areaZ.get(), maxBacktrackRange.get(), this::skipped);
        }
        return trails().nearestGoal(sourcesOf(mode), maxBacktrackRange.get(), this::skipped);
    }

    /** A goal passed behind the account, worth turning for. */
    private ChunkPos passedGoal(FollowMode mode) {
        if (!useInvestigate.get() || mode == FollowMode.Area) return null;
        return trails().investigationGoal(mc.player.getChunkPos(), headingYaw(), sourcesOf(mode), minInvestigateRange.get(),
            investigateActivationRange.get(), investigateMinAngle.get(), false, false, this::skipped);
    }

    private void following(FollowMode mode) {
        trailSpot = mc.player.getChunkPos();
        trailSpotYaw = (float) headingYaw();
        pickedRandomDirection = false;

        chat.debug(".Following");

        ChunkPos passed = passedGoal(mode);
        if (passed != null) {
            startInvestigation(passed);
            return;
        }

        //an area worth checking out comes before the trail that led to it
        if (exploreApplies(mode) && exploreNext()) {
            chat.debug("[TrailFollower] checking out " + goal);
            return;
        }

        ChunkPos next = closeGoal(mode);
        if (next != null) {
            follow(next);
            return;
        }

        //nothing new in range: the goal in hand is flown on to until it is reached
        if (goal != null && !setAside.contains(goal)) return;

        ChunkPos back = continuationGoal(mode);
        if (back != null) {
            chat.debug("[TrailFollower] nothing in follow range -- back to the nearest goal " + back);
            goal = back;
            status = Status.Backtracking;
            resetBacktrackWatch();
            return;
        }

        status = Status.Lost;
        chat.important("[TrailFollower] lost: no goal within " + maxBacktrackRange.get() + " blocks");
        lost(mode);
    }

    /** A goal followed: recorded for the travel direction, and set aside once it keeps coming back. */
    private void follow(ChunkPos next) {
        int same = 0;
        for (ChunkPos earlier : lastGoals) if (earlier.equals(next)) same++;

        lastGoals.add(next);
        while (lastGoals.size() > LAST_GOALS) lastGoals.remove(0);

        if (same >= SAME_GOAL_LIMIT && !next.equals(goal)) {
            chat.debug("[TrailFollower] " + next + " keeps coming back without being reached -- set aside");
            setAside.add(next);
            lastGoals.clear();
            return;
        }

        if (!next.equals(goal)) noteFollowedGoal(next);
        goal = next;
        status = Status.Following;
    }

    private void backtracking(FollowMode mode) {
        chat.debug(".Backtracking");

        if (goal == null) {
            status = Status.Following;
            intervalCounter = scanInterval.get();
            return;
        }

        boolean returning = goal.equals(returnGoal);

        //on the way to a goal further off, the trail can turn up again in range: it is followed
        if (!returning) {
            ChunkPos next = closeGoal(mode);
            if (next != null && !next.equals(goal)) {
                resetBacktrackWatch();
                follow(next);
                return;
            }
        }

        if (backtrackStalled()) {
            chat.important("[TrailFollower] the flight back to " + goal + " got no nearer in " + backtrackTimeoutSeconds.get() + "s -- following the trail instead");
            setAside.add(goal);
            goal = null;
            if (returning) {
                returnGoal = null;
                returnArea.clear();
            }
            status = Status.Following;
            resetBacktrackWatch();
        }
    }

    private void lost(FollowMode mode) {
        chat.debug(".Lost");

        ChunkPos found = closeGoal(mode);
        boolean enough = lostBehaviour.get() != LostBehaviour.PickRandom || trails().goalsInRange >= lostGoalsToFollow.get();
        if (found == null) found = continuationGoal(mode);
        if (!enough) found = null;

        if (found != null) {
            chat.important("[TrailFollower] something to follow again at " + found);
            pickedRandomDirection = false;
            status = Status.Following;
            follow(found);
            return;
        }

        switch (lostBehaviour.get()) {
            case LogOff -> disconnect("lost: nothing to follow within " + maxBacktrackRange.get() + " blocks");
            case Stay -> {
                goal = null;
                wantFlight = false;
            }
            case PickRandom -> travelLostDirection(lostGoalsToFollow.get() + " goals are within follow range");
            case NextPrio -> nextPriority("lost: nothing to follow within " + maxBacktrackRange.get() + " blocks");
        }
    }

    /**
     * NextPrio: increase-priority switched on, so the next decision follows whichever priority level
     * has something. Lost with it on already, no level had anything (with nothing at any level the
     * dimension's own follow mode is what got lost): a logoff, as LogOff's.
     */
    private void nextPriority(String reason) {
        if (increasePriority.get()) {
            disconnect(reason + ", nor at any priority level");
            return;
        }

        chat.important("[TrailFollower] lost -- switching increase-priority on to follow whichever priority level has something");
        increasePriority.set(true);
        pickedRandomDirection = false;
        status = Status.Following;
        goal = null;
        intervalCounter = scanInterval.get();
    }

    /** PickRandom: a heading picked once per lost run, and a goal far down it, inside the world. */
    private void travelLostDirection(String until) {
        if (!pickedRandomDirection) {
            pickedRandomDirection = true;
            lostYaw = (float) (Math.random() * 360.0 - 180.0);
            chat.important("[TrailFollower] lost: heading off at yaw " + Math.round(lostYaw) + " until " + until);
        }

        double dx = -Math.sin(Math.toRadians(lostYaw));
        double dz = Math.cos(Math.toRadians(lostYaw));

        //the distance is shortened at the world's edge, not the point: a point clamped onto the edge
        //can come out behind an account already near it
        double distance = LOST_TRAVEL_DISTANCE;
        if (dx != 0) distance = Math.min(distance, (Math.copySign(WORLD_EDGE, dx) - mc.player.getX()) / dx);
        if (dz != 0) distance = Math.min(distance, (Math.copySign(WORLD_EDGE, dz) - mc.player.getZ()) / dz);

        if (distance < 16) {
            pickedRandomDirection = false;   //pointing out of the world: another heading next time
            return;
        }

        goal = new ChunkPos(new BlockPos((int) (mc.player.getX() + dx * distance), 0, (int) (mc.player.getZ() + dz * distance)));
    }

    //--- investigating -----------------------------------------------------------------------------------------

    private boolean investigateInitialGoalReached = false;

    //an area being checked out in the middle of an investigation: the investigation is held, not
    //ended -- its way back, return area and radius stay -- with the goal it had and whether that was
    //reached, to be picked up again once the area is done
    private boolean investigationHeld = false;
    private ChunkPos heldInvestigateGoal = null;
    private boolean heldGoalReached = false;

    //the way the trail being investigated has been going: from where the last goal was picked to where
    //the account is, starting as the way from the turning point to the trail
    private double investigateYaw = 0;
    private double investigateFromX = 0;
    private double investigateFromZ = 0;

    private void startInvestigation(ChunkPos passed) {
        status = Status.Investigating;
        returnGoal = trailSpot != null ? trailSpot : mc.player.getChunkPos();
        returnYaw = trailSpot != null ? trailSpotYaw : (float) headingYaw();
        goal = passed;
        investigateInitialGoalReached = false;
        investigateFromX = mc.player.getX();
        investigateFromZ = mc.player.getZ();
        investigateYaw = TrailGoals.yawTowards(passed.getCenterX() - investigateFromX, passed.getCenterZ() - investigateFromZ);
        resetInvestigationWatch();
        buildReturnArea(returnGoal);

        chat.important("[TrailFollower] investigating " + passed + ", passed behind -- back to " + returnGoal + " afterwards");
        HighwayScanAddon.LOG.info("TrailFollower: investigating {} from {}", passed, returnGoal);
    }

    /** The area checked out in the middle of an investigation is done: back to the investigation, at the goal it had. */
    private void resumeInvestigation() {
        investigationHeld = false;
        status = Status.Investigating;
        goal = heldInvestigateGoal;
        investigateInitialGoalReached = heldGoalReached || goal == null;
        heldInvestigateGoal = null;
        //the trail's way is measured on from here, and the time spent on the area does not count against it
        investigateFromX = mc.player.getX();
        investigateFromZ = mc.player.getZ();
        resetInvestigationWatch();

        chat.important("[TrailFollower] area explored -- back to the investigation" + (goal == null ? "" : " at " + goal) + ", then to " + returnGoal);
    }

    /** The disc of chunks ahead of the turning point along the travel direction: ground the trail already covers. */
    private void buildReturnArea(ChunkPos center) {
        returnArea.clear();

        int radius = (int) Math.round(investigateReturnAreaRadius.get());
        int offsetX = (int) (travelDirX() * returnAreaOffsetDist.get());
        int offsetZ = (int) (travelDirZ() * returnAreaOffsetDist.get());

        for (int r1 = -radius; r1 <= radius; r1++) {
            for (int r2 = -radius; r2 <= radius; r2++) {
                if (Math.hypot(r1, r2) > investigateReturnAreaRadius.get()) continue;
                returnArea.add(new ChunkPos(center.x + r1 + offsetX, center.z + r2 + offsetZ));
            }
        }
    }

    /** Whether an investigation is under way: being flown, or held while an area is checked out. */
    public boolean investigating() {
        return returnGoal != null && (status == Status.Investigating || status == Status.ExploreArea && investigationHeld);
    }

    private boolean outsideInvestigateRadius(ChunkPos chunk) {
        if (!investigating()) return false;
        return Math.hypot(chunk.getCenterX() - returnGoal.getCenterX(), chunk.getCenterZ() - returnGoal.getCenterZ()) > maxInvestigateRange.get();
    }

    private boolean beyondInvestigateRadius() {
        if (!investigating()) return false;
        return Math.hypot(mc.player.getX() - returnGoal.getCenterX(), mc.player.getZ() - returnGoal.getCenterZ()) > maxInvestigateRange.get();
    }

    /** The next goal along the trail being investigated: the one in follow range most in line with the way it has been going. */
    private ChunkPos nextInvestigationGoal(FollowMode mode) {
        if (!followInvestigatedTrail.get()) return null;

        double movedX = mc.player.getX() - investigateFromX;
        double movedZ = mc.player.getZ() - investigateFromZ;
        if (Math.hypot(movedX, movedZ) > 16) {
            investigateYaw = TrailGoals.yawTowards(movedX, movedZ);
            investigateFromX = mc.player.getX();
            investigateFromZ = mc.player.getZ();
        }

        return trails().closeGoal(investigateYaw, sourcesOf(mode), 0, followRange(), this::skipped);
    }

    private void investigating(FollowMode mode) {
        chat.debug(".Investigating");

        if (returnGoal == null) {
            status = Status.Following;
            return;
        }

        if (investigateIdle()) {
            goBack("stood in " + mc.player.getChunkPos() + " for " + investigateTimeoutSeconds.get() + "s");
            return;
        }

        if (beyondInvestigateRadius()) {
            ChunkPos inside = nextInvestigationGoal(mode);
            if (inside != null && !returnArea.contains(inside) && !outsideInvestigateRadius(inside)) {
                chat.debug("[TrailFollower] at the edge of the investigate radius -- " + inside + " is still inside it");
                goal = inside;
                investigateInitialGoalReached = false;
                return;
            }

            if (logOnInvestigateMax.get()) {
                disconnect("max investigate range reached, the trail goes on");
                return;
            }

            goBack("max-investigate-range reached");
            return;
        }

        //an area worth checking out inside the radius comes first, the investigation held meanwhile
        if (exploreApplies(mode) && exploreNext()) {
            chat.debug("[TrailFollower] checking out " + goal + " in the middle of the investigation");
            return;
        }

        if (!investigateInitialGoalReached) {
            if (goal != null && reached(goal, inNether() ? INVESTIGATE_REACHED_CHUNKS_NETHER : reachedChunks())) {
                investigateInitialGoalReached = true;
            } else if (investigateLegStalled()) {
                goBack("got no nearer to " + goal + " in " + investigateTimeoutSeconds.get() + "s");
                return;
            } else {
                return;
            }
        }

        if (goal != null) setAside.add(goal);

        ChunkPos next = nextInvestigationGoal(mode);

        if (next == null) {
            goBack("nothing more that way");
            return;
        }

        if (returnArea.contains(next)) {
            goBack("the trail leads back into the ground already covered");
            return;
        }

        goal = next;
        investigateInitialGoalReached = false;
        chat.debug("[TrailFollower] investigate: on along the trail to " + next);
    }

    /**
     * The investigation is over: back to where it turned aside. The goals behind that spot -- the
     * ones a passed-goal pick from there could choose, within max-investigate-range -- are set aside
     * for the run, so the trail just investigated is not turned for again the moment the account is
     * back. In memory only; the goal data is not touched.
     */
    private void goBack(String why) {
        int asideBefore = setAside.size();
        for (ChunkPos chunk : trails().goals(sourcesOf(currentMode())).keySet()) {
            double dx = chunk.getCenterX() - returnGoal.getCenterX();
            double dz = chunk.getCenterZ() - returnGoal.getCenterZ();
            if (Math.hypot(dx, dz) > maxInvestigateRange.get()) continue;
            if (Math.abs(TrailGoals.angleDiff(returnYaw, TrailGoals.yawTowards(dx, dz))) <= investigateMinAngle.get()) continue;
            setAside.add(chunk);
        }
        int aside = setAside.size() - asideBefore;

        chat.important("[TrailFollower] investigation over (" + why + ") -- back to " + returnGoal
            + (aside > 0 ? ", " + aside + " goal" + (aside == 1 ? "" : "s") + " behind it set aside" : ""));
        goal = returnGoal;
        status = Status.Backtracking;
        investigateInitialGoalReached = false;
        resetBacktrackWatch();
    }

    //the leg being watched, the nearest it has got and how long it has been no nearer; and the chunk
    //the account stood in when the investigation last got anywhere
    private ChunkPos legGoal;
    private double legBestDistance = Double.MAX_VALUE;
    private int legNoProgressTicks = 0;
    private ChunkPos idleChunk = null;
    private int idleTicks = 0;
    private static final double PROGRESS_STEP = 16;

    private void resetInvestigationWatch() {
        legGoal = null;
        legBestDistance = Double.MAX_VALUE;
        legNoProgressTicks = 0;
        idleChunk = null;
        idleTicks = 0;
    }

    private boolean investigateLegStalled() {
        if (investigateTimeoutSeconds.get() <= 0 || goal == null) return false;

        if (!goal.equals(legGoal)) {
            legGoal = goal;
            legBestDistance = Double.MAX_VALUE;
            legNoProgressTicks = 0;
        }

        double distance = Math.hypot(goal.getCenterX() - mc.player.getX(), goal.getCenterZ() - mc.player.getZ());
        if (distance < legBestDistance - PROGRESS_STEP) {
            legBestDistance = distance;
            legNoProgressTicks = 0;
            return false;
        }

        legNoProgressTicks += scanInterval.get();
        return legNoProgressTicks > investigateTimeoutSeconds.get() * 20;
    }

    private boolean investigateIdle() {
        if (investigateTimeoutSeconds.get() <= 0) return false;

        ChunkPos at = mc.player.getChunkPos();
        if (!at.equals(idleChunk)) {
            idleChunk = at;
            idleTicks = 0;
            return false;
        }

        idleTicks += scanInterval.get();
        return idleTicks > investigateTimeoutSeconds.get() * 20;
    }

    //the backtrack's watch: the nearest the account has got to its goal, and how long since
    private double backtrackBestDistance = Double.MAX_VALUE;
    private int backtrackNoProgressTicks = 0;

    void resetBacktrackWatch() {
        backtrackBestDistance = Double.MAX_VALUE;
        backtrackNoProgressTicks = 0;
    }

    private boolean backtrackStalled() {
        if (backtrackTimeoutSeconds.get() <= 0 || goal == null) return false;

        double distance = Math.hypot(goal.getCenterX() - mc.player.getX(), goal.getCenterZ() - mc.player.getZ());
        if (distance < backtrackBestDistance - PROGRESS_STEP) {
            backtrackBestDistance = distance;
            backtrackNoProgressTicks = 0;
            return false;
        }

        backtrackNoProgressTicks += scanInterval.get();
        return backtrackNoProgressTicks > backtrackTimeoutSeconds.get() * 20;
    }

    //--- the patterns and the line ---------------------------------------------------------------------------

    /** Spiral: the corners of a square spiral round the centre; Grid: the turns of passes across a strip. */
    private ChunkPos patternGoal(FollowMode mode) {
        ChunkPos center = new ChunkPos(areaX.get() >> 4, areaZ.get() >> 4);

        if (mode == FollowMode.Spiral) {
            int step = spiralStep.get();
            int radius = step / 4 + 1;
            int width = spiralWidth.get();
            return switch (step % 4) {
                case 0 -> new ChunkPos(center.x + radius * width, center.z);
                case 1 -> new ChunkPos(center.x, center.z + radius * width);
                case 2 -> new ChunkPos(center.x - radius * width, center.z);
                default -> new ChunkPos(center.x, center.z - radius * width);
            };
        }

        int step = gridStep.get();
        int upper = gridUpper.get();
        int lower = gridLower.get();
        int width = gridWidth.get();
        int direction = gridDirection.get() == GridDirection.Positive ? 1 : -1;
        int offset = gridDiagonal.get() ? Math.abs(upper - lower) : 0;
        int along = width * ((step / 4) * 4 + step % 4);
        boolean upperEdge = step % 4 < 2;

        if (gridHorizontal.get()) {
            return upperEdge
                ? new ChunkPos(center.x + (offset + along) * direction, upper)
                : new ChunkPos(center.x + along * direction, lower);
        }

        return upperEdge
            ? new ChunkPos(upper, center.z + (offset + along) * direction)
            : new ChunkPos(lower, center.z + along * direction);
    }

    /**
     * The chunk so many chunks ahead of the account along the line, from where the account meets
     * it; ahead is the travel direction's way along it. Without line-to the line is the eight rays
     * out of line-from, and the ray is the one the account is on or nearest to.
     */
    private ChunkPos nextLineChunkAhead(int chunksAhead) {
        int fromX = lineFromX.get() >> 4;
        int fromZ = lineFromZ.get() >> 4;
        ChunkPos here = mc.player.getChunkPos();

        double alongX;
        double alongZ;
        if (lineTo.get()) {
            alongX = (lineToX.get() >> 4) - fromX;
            alongZ = (lineToZ.get() >> 4) - fromZ;
        } else {
            double offX = here.x - fromX;
            double offZ = here.z - fromZ;
            if (offX == 0 && offZ == 0) {
                //on the line's start: the ray nearest the travel direction
                offX = travelDirX();
                offZ = travelDirZ();
            }
            double ray = Math.toRadians(Math.round(Math.toDegrees(Math.atan2(offZ, offX)) / 45.0) * 45.0);
            alongX = Math.round(Math.cos(ray));
            alongZ = Math.round(Math.sin(ray));
        }

        double length = Math.hypot(alongX, alongZ);
        if (length == 0) return null;

        double stepX = alongX / length;
        double stepZ = alongZ / length;
        if (stepX * travelDirX() + stepZ * travelDirZ() < 0) {
            stepX = -stepX;
            stepZ = -stepZ;
        }

        double at = (here.x - fromX) * stepX + (here.z - fromZ) * stepZ;
        double perStep = 1 / Math.max(Math.abs(stepX), Math.abs(stepZ));
        double along = at + perStep * chunksAhead;
        return new ChunkPos((int) Math.round(fromX + stepX * along), (int) Math.round(fromZ + stepZ * along));
    }

    /** How far the account is from the line, in blocks: from the chunk of it the account is level with. */
    double lineDistance() {
        ChunkPos on = nextLineChunkAhead(0);
        return on == null ? Double.MAX_VALUE : Math.hypot(on.getCenterX() - mc.player.getX(), on.getCenterZ() - mc.player.getZ());
    }

    private boolean reached(ChunkPos target, int chunks) {
        if (target == null) return false;
        ChunkPos at = mc.player.getChunkPos();
        return Math.abs(at.x - target.x) + Math.abs(at.z - target.z) < chunks;
    }

    //--- flying ------------------------------------------------------------------------------------------------

    //what Baritone's elytra process was last sent to and when; the last jump and the last try to open
    //the elytra; whether a flight Baritone could not plan is held off until the account has landed;
    //and whether the account glided last tick (package-private for TrailUnstuck)
    ChunkPos elytraGoal = null;
    private int elytraAskedAt = Integer.MIN_VALUE / 2;
    //the first "Failed to compute path to destination", "...next segment" or "Failed to recompute
    //segment" since the flight was last asked for
    private int elytraPlanFailedAt = Integer.MIN_VALUE / 2;
    int lastJumpAt = Integer.MIN_VALUE / 2;
    private int lastOpenAt = Integer.MIN_VALUE / 2;
    boolean elytraHeldTillLanded = false;
    private boolean wasGliding = false;

    /** Every tick: the flight kept going towards the goal, or stopped. */
    private void fly() {
        if (leaveFlightAlone) return;

        if (!wantFlight || goal == null) {
            if (betweenGoals && !inNether() && mc.player.isGliding()) return;
            stopFlying();
            return;
        }

        if (mc.player.isOnGround()) elytraHeldTillLanded = false;

        if (inNether()) {
            AddonElytraFly efly = efly();
            if (efly != null && efly.isActive()) efly.toggle();

            boolean idle = !Pathing.elytraActive() && tickCounter - elytraAskedAt > ELYTRA_RESTART_TICKS;

            //A flight Baritone could not plan ("Failed to compute path to destination", "...next
            //segment", "Failed to recompute segment") does not end its elytra process. With no line at
            //all it stays on and does nothing, never trying again -- the account glides down to the
            //floor and only the takeoff from there gets it a new one; with part of a line it circles
            //the end of it, trying the next stretch from there every tick. In the air it is asked
            //again from where the account is now, ELYTRA_REPLAN_TICKS after the first failure since
            //it was last asked. Not while that ask is still being worked on: only a failure after it
            //counts. A streak of them still lands the account in the end, see
            //TrailUnstuck.checkSegmentFailures.
            boolean unplanned = mc.player.isGliding() && Pathing.elytraActive()
                && elytraPlanFailedAt > elytraAskedAt && tickCounter - elytraPlanFailedAt >= ELYTRA_REPLAN_TICKS;

            if ((!goal.equals(elytraGoal) || idle || unplanned) && !elytraHeldTillLanded) {
                if (unplanned && goal.equals(elytraGoal)) {
                    //said once a few seconds, not at every one of them
                    if (tickCounter - replanSaidAt > 100) chat.debug("[TrailFollower] Baritone could not plan the flight to " + goal + " -- asking again from here, in the air");
                    replanSaidAt = tickCounter;
                } else if (idle && goal.equals(elytraGoal)) {
                    chat.debug("[TrailFollower] Baritone's elytra flight stopped -- asking again for " + goal);
                }
                requestElytraFlight(goal);
            }

            takeOff();
            return;
        }

        //the overworld and the end: Pitch40, steered at the goal
        if (Pathing.elytraActive()) Pathing.cancel();
        elytraGoal = null;

        //on a skip route along its line, not just at its next step: what the radar draws is what is flown
        double[] aim = skipDriving ? skip.aim() : null;
        double aimX = aim == null ? goal.getCenterX() : aim[0];
        double aimZ = aim == null ? goal.getCenterZ() : aim[1];
        mc.player.setYaw((float) TrailGoals.yawTowards(aimX - mc.player.getX(), aimZ - mc.player.getZ()));

        AddonElytraFly efly = efly();

        //Pitch40 takes off by itself; the old hunt's refusals hold it off on the ground -- no room
        //overhead, or a step off a ledge under way -- and work round them
        boolean gliding = mc.player.isGliding();
        if (gliding) {
            if (!wasGliding) unstuck.jumped();   //the glide's start is judged like a jump
            unstuck.flying();
        } else if (mc.player.isOnGround()) {
            if (!unstuck.mayTakeOffOverworld()) {
                if (efly != null && efly.isActive()) efly.toggle();
                wasGliding = false;
                return;
            }
        } else {
            unstuck.steppedOffLedge();
        }
        wasGliding = gliding;

        if (efly != null) efly.flyPitch40();
    }

    /** Baritone's elytra process sent to the goal, and when, so it is not asked again while it works on it. */
    void requestElytraFlight(ChunkPos to) {
        elytraGoal = to;
        elytraAskedAt = tickCounter;
        Pathing.elytraTo(to.getCenterX(), to.getCenterZ());
    }

    void stopFlying() {
        AddonElytraFly efly = efly();
        if (efly != null && efly.isActive()) efly.toggle();

        if (Pathing.elytraActive()) Pathing.cancel();
        elytraGoal = null;
    }

    /**
     * The takeoff for Baritone's elytra, which only flies once the account glides: a jump off the
     * ground, and the elytra opened on the way down, level. Before each jump the old hunt's refusals
     * are asked (TrailUnstuck.mayJump): no room overhead, an enclosure, Baritone's line out of sight,
     * walls all round -- and the thing that might make the takeoff possible is done instead. A step off
     * a ledge counts as the jump once the account is falling.
     */
    private void takeOff() {
        if (mc.player.isGliding()) {
            unstuck.flying();
            return;
        }

        if (mc.player.isOnGround()) {
            if (!unstuck.mayJump()) return;
            if (tickCounter - lastJumpAt >= JUMP_RETRY_TICKS) {
                lastJumpAt = tickCounter;
                mc.player.jump();
                unstuck.jumped();
            }
            return;
        }

        if (unstuck.steppedOffLedge()) lastJumpAt = tickCounter;

        if (tickCounter - lastJumpAt > OPEN_WINDOW_TICKS) return;
        if (mc.player.getVelocity().y >= 0 || tickCounter - lastOpenAt < OPEN_RETRY_TICKS) return;
        if (!wearingElytra()) return;

        lastOpenAt = tickCounter;
        mc.player.setPitch(0);
        //started here as well as asked for: a packet alone, sent again while the server already glides, shuts the elytra
        ElytraOpen.open(mc.player);
    }

    private boolean wearingElytra() {
        return mc.player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA);
    }

    //--- keeping the account supplied ------------------------------------------------------------------------

    private int lastRocketAt = 0;
    private int lastRocketCount = 99;
    private int shortageTicks = 0;
    private boolean regearTried = false;

    /**
     * Rockets brought into the hotbar, a worn elytra swapped for a fresh one the account carries (in
     * the air too: using it swaps the two at once, so the glide goes on), and when the account is
     * short of something -- AutoRegear's regear-items, food with its regear-food, or
     * firework rockets -- one regear with refill-on-empty, in the air or not (AutoRegear's midair
     * brake stops the account and puts the ender chest under it); the logoff of
     * log-off-when-unsupplied when nothing can be done. False when the tick is over.
     */
    private boolean keepSupplied() {
        AutoRegear regear = regear();
        if (regear != null && regear.currentlyRegearing) return true;

        int rockets = noteRocketUse();
        rocketsIntoHotbar();

        if (regear != null && regear.swapElytra.get()) {
            ItemStack worn = mc.player.getEquippedStack(EquipmentSlot.CHEST);
            if (worn.getItem() != Items.ELYTRA || regear.wornOut(worn)) regear.swapInFreshElytra();
        }

        //the end has no ground of the account's to regear on, and the queue's inventory is not its own
        if (PlayerUtils.getDimension() == Dimension.End) return true;

        List<String> shortOf = new ArrayList<>();
        boolean rocketsListed = false;
        if (regear != null) {
            regear.noteHotbar();
            regear.replenishHotbar();
            for (AutoRegear.Need need : regear.missingNeeds()) {
                shortOf.add(need.name());
                if (need.item() == Items.FIREWORK_ROCKET) rocketsListed = true;
            }
        }
        if (rockets == 0 && !rocketsListed) shortOf.add("firework rockets");

        if (shortOf.isEmpty()) {
            shortageTicks = 0;
            regearTried = false;
            return true;
        }

        if (++shortageTicks <= SHORTAGE_TICKS) return true;

        String what = String.join(", ", shortOf);
        boolean hasEnderChest = InvUtils.find(Items.ENDER_CHEST).found();
        boolean canRegear = refillOnEmpty.get() && !regearTried && hasEnderChest && regear != null && !regear.isActive()
            && tickCounter > lastRocketAt + REGEAR_DELAY_AFTER_ROCKET;

        if (canRegear) {
            //started in the air too: AutoRegear brakes and puts its ender chest under the account
            regearTried = true;
            shortageTicks = 0;
            chat.important("[TrailFollower] short of " + what + " -- regearing");
            stopFlying();
            Pathing.cancel();
            regear.toggle();
            return false;
        }

        if (logOffWhenUnsupplied.get() && (!refillOnEmpty.get() || regearTried || !hasEnderChest)) {
            disconnect("short of " + what + (hasEnderChest ? "" : ", and no ender chest to regear from"));
            return false;
        }

        return true;
    }

    /** The rockets carried, wherever they lie; when their number last changed, so a regear does not start right after one is used. */
    private int noteRocketUse() {
        int count = 0;
        for (int i = 0; i < mc.player.getInventory().size(); i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (stack.getItem() == Items.FIREWORK_ROCKET) count += stack.getCount();
        }

        if (count != lastRocketCount) {
            lastRocketCount = count;
            lastRocketAt = tickCounter;
        }
        return count;
    }

    /** Both flights take rockets from the hotbar only: with none there, a stack goes into an empty hotbar slot. */
    private void rocketsIntoHotbar() {
        if (InvUtils.findInHotbar(Items.FIREWORK_ROCKET).found()) return;

        FindItemResult rockets = InvUtils.find(Items.FIREWORK_ROCKET);
        if (!rockets.found() || rockets.isHotbar() || rockets.isOffhand()) return;

        for (int slot = 0; slot < 9; slot++) {
            if (mc.player.getInventory().getStack(slot).isEmpty()) {
                InvUtils.move().from(rockets.slot()).toHotbar(slot);
                chat.debug("[TrailFollower] rockets into hotbar slot " + (slot + 1));
                return;
            }
        }
    }

    //--- kill aura ------------------------------------------------------------------------------------------------

    boolean fighting = false;
    private int portalTicks = 0;
    private float lastHealth = -1;
    private int lastHurtAt = Integer.MIN_VALUE / 2;

    private void checkToggleKillAura() {
        if (!toggleKillAura.get()) return;

        KillAura killAura = Modules.get().get(KillAura.class);
        if (killAura == null) return;

        float health = mc.player.getHealth();
        boolean hit = mc.player.hurtTime > 0 || (lastHealth >= 0 && health < lastHealth);
        lastHealth = health;
        if (hit) lastHurtAt = tickCounter;

        double speedKmh = Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z) * 20 * 3.6;

        if (hit && speedKmh < KILL_AURA_MAX_SPEED_KMH) {
            if (!killAura.isActive()) {
                killAura.toggle();
                fighting = true;
                chat.debug("[TrailFollower] kill aura on: hit at " + (int) speedKmh + " km/h, health " + (int) health);
            }
        } else if (fighting && killAura.isActive() && tickCounter - lastHurtAt > KILL_AURA_OFF_AFTER_TICKS) {
            killAura.toggle();
            fighting = false;
            chat.debug("[TrailFollower] kill aura off: no hit for " + (KILL_AURA_OFF_AFTER_TICKS / 20) + "s");
        }
    }

    //--- logging off ---------------------------------------------------------------------------------------------

    public void disconnect(String why) {
        if (mc.player == null) return;

        chat.important("LOGOUT: " + why);
        HighwayScanAddon.LOG.info("TrailFollower: logging off -- {}", why);

        stopFlying();
        Pathing.cancel();

        loggingOff = true;
        RemoteFoundation.get().logOff("TrailFollower", why);

        if (!stayOnWhenDisconnected.get() && isActive()) toggle();
    }

    void releaseMovementKeys() {
        setPressed(mc.options.forwardKey, false);
        setPressed(mc.options.jumpKey, false);
        setPressed(mc.options.sprintKey, false);
    }

    static void setPressed(KeyBinding key, boolean pressed) {
        key.setPressed(pressed);
        Input.setKeyState(key, pressed);
    }

    @Override
    public String getInfoString() {
        if (mc.world == null) return "";
        FollowMode mode = currentMode();
        Priorities.Level level = increasePriority.get() ? priorities.active() : null;
        String prefix = level != null ? "P" + level.number() + " " : "";
        if (isSkip(mode)) return prefix + mode + " " + (status == Status.Lost ? "Lost" : skip.route.remaining());
        return prefix + (followsTrail(mode) ? mode + " " + status : mode.toString());
    }
}
