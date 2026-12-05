package com.highwayscan.utils;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.modules.AutoRegear;
import com.highwayscan.modules.HighwayScan;
import com.highwayscan.modules.TrailFollower;
import com.highwayscan.pathing.Pathing;

import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.player.AutoGap;
import meteordevelopment.meteorclient.utils.misc.input.Input;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;
import java.util.function.Supplier;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Gets the account out of lava, and does nothing else. A lava lake is the one thing that reliably
 * ends a hunt: baritone plans from the block the player stands in, and there is no standing in
 * lava, so what it does next is a walk through the lake -- and under a lake, where it will not
 * break a block with liquid over it, a tunnel along the bottom of it. The account dies in there.
 *
 * Nothing happens for the first wait-seconds of it. A step into the edge of a lake is not being in
 * one -- baritone walks back out of that by itself and is gone before the count is up -- and what
 * the account is still standing in a few seconds later is the thing worth cancelling a path over.
 *
 * Then five ways out, each one tried until it has nowhere left to be tried at, in this order:
 *
 *  - Rocket out into open air. The account fell in from somewhere, and that somewhere is air a
 *    rocket can reach: the positions it held over the last half-minute before it went in are kept
 *    and asked first, then the column over its head, then whatever baritone's line was doing, then
 *    a coarse sweep of the room around the lake for anywhere with air on every side of it. Nothing
 *    of baritone's has to be in sight for this -- its line is one source of guesses among four, and
 *    a pocket found by the sweep flies just as well. Unfold the elytra, which opens inside the lava
 *    as well as over it, and rocket at the guess. Only rock is in the way: the lava is not, because
 *    an enchanted golden apple is fire resistance and AutoGap eats one before it runs out, so the
 *    flight goes through the lake if that is where the way out runs. One raycast per guess, run
 *    again every retry-seconds, since rising changes what the rock hides.
 *
 *  - Swim to somewhere it can take off from. No air in sight from here is not no air in sight from
 *    twenty blocks along the surface: the overhang hiding it has an edge. Positions at the surface
 *    are tried against the pockets the sweep found, and the nearest one with a line to any of them
 *    is swum at -- with the check above still running every retry, so the take-off happens the
 *    moment it becomes possible rather than on arrival.
 *
 *  - Swim to a shore. Somewhere at the surface with both blocks over it already open: nothing to
 *    break, nothing to place, just a climb out. Looked for over shore-radius-chunks, which is why
 *    that is a good deal further out than anything else here -- it is the last way out that costs
 *    the account nothing but time.
 *
 *  - Swim to the nearest ledge and build out of it. A block placed at the height of the lava's top,
 *    against the face of the ledge, is somewhere to stand level with the surface instead of under
 *    it. Needs a block in the bag and a solid face to click at, which is what the ledge is for:
 *    out in the middle of a lake every neighbour is lava and nothing can be placed at all.
 *
 *  - Dig into the ledge, which is what this used to do first. Two blocks over the one being made
 *    for, because one of them is a ledge with rock at head height, which is somewhere to bob at the
 *    edge of rather than to stand. Last, because it is the slowest way out and the only one the
 *    lake can undo: a pocket opened beside a lavafall fills in behind the pickaxe.
 *
 * A rung is given up on when its search comes back with nowhere, or when what it came back with has
 * not got any nearer in no-progress-seconds -- a shore behind a wall is not a way out however open
 * it is. Giving up is for the rest of the escape: the ladder only goes downwards, the flight
 * excepted, which is asked about again every retry from wherever the account has got to.
 *
 * At a ledge, building and digging both run alongside start-baritone, which hands the account over
 * with a goal a hundred blocks along the way it is looking: being at the ledge at all is often as
 * much as baritone needs, since from a block it can stand on it walks out by itself. With both on
 * it gets a go at intervals and the building or digging fills the gaps.
 *
 * Everything goes through packets and key states rather than screens or the mouse, so it behaves
 * the same with no window: the elytra is a START_FALL_FLYING packet, the rockets are interactItem,
 * and the digging is the held attack key on an aim worked out here, kept alive with no focused
 * window by mixin.BlockBreakingKeepAliveMixin (see breakingByHand).
 *
 * While this is escaping, baritone is kept cancelled: anything it does from inside a fluid fights
 * the keys set here, and its path is copied before it goes so the line stays checkable. That does
 * mean a walk interrupted by a swim through lava has to be sent again. A flight is not a
 * path -- the elytra process flies without one, and isPathing() is false the whole time it does --
 * so that is asked about separately, and a flight already under way is left to get on with it for
 * as long as it is getting anywhere.
 *
 * Every so often the account is let go of entirely for a moment, keys and aim both. Two things
 * moving one player is worse than either of them alone: baritone aiming along its flight while this
 * aims at a block is a player that spins on the spot and a break that is abandoned every tick, and
 * nothing else can ever get a turn while this one holds every key every tick.
 *
 * Nothing here takes a hand off what AutoGap is eating. Swapping the held item or using another
 * one cancels a bite, and the apple is the whole reason the damage can be ignored, so while it is
 * eating no rocket is fired, no pickaxe is picked up and nothing is dug -- the account keeps
 * swimming and aiming and gets its hands back a second and a half later.
 *
 * Not a module and has no settings: it is a helper that listens on Meteor's event bus by itself
 * once {@link #register()} has been called, and does its work only while highway-scan or
 * trail-follower is on -- with both of them off it lets go of everything it holds and sits idle.
 * Those two stand aside for as long as isEscaping() is true. Every old setting is a constant below
 * with the old default, and its old description beside it.
 */
public final class LavaEscape {
    private static final LavaEscape INSTANCE = new LavaEscape();
    private static boolean registered;

    /**
     * Where the chat lines go: a module's ChatLog, set by whoever owns the chat switches. Null (the
     * default) says nothing in chat; the game log gets every line either way.
     */
    public static Supplier<ChatLog> chatSource = null;

    private LavaEscape() {
    }

    /** The one instance. */
    public static LavaEscape get() {
        return INSTANCE;
    }

    /** Subscribes the escape to Meteor's event bus. Once is enough; later calls do nothing. */
    public static void register() {
        if (registered) return;
        registered = true;
        MeteorClient.EVENT_BUS.subscribe(INSTANCE);
    }

    //--- what used to be the settings, at the defaults the old profile used ---------------------

    //log: "Report what the escape is doing in chat. It goes to the log file either way, which is
    //where to read it with no window." -- replaced by chatSource and that module's chat switches.

    //max-y: "Only get the account out of lava below this height. The nether's lava sits at y 31 and
    //under, so lava met above this is something flown through -- a fall off the roof, a pocket in a
    //ceiling -- and not a lake to be got out of. An escape already under way carries on past it."
    private static final int MAX_Y = 32;

    //wait-seconds: "How long to leave the account in the lava before taking it off baritone. A step
    //into the edge of a lake is something baritone walks back out of by itself, and it is only once
    //it is in far enough to be swimming that its plan becomes the tunnel along the bottom. Spent
    //every time, so it is also the damage the escape pays to find out which of the two this is --
    //an account eating apples can afford it, one that is not cannot afford much of it. 0 to take
    //over the moment it touches lava."
    private static final int WAIT_SECONDS = 3;

    //give-up-seconds: "How long the whole escape may run before the account is handed back.
    //Everything else stands aside while this has it -- AutoStashHunt does nothing and says nothing
    //for as long as isEscaping() is true -- so an escape with no end is a hunt that has quietly
    //stopped hunting, which looks from the outside exactly like a client that has died. Past this
    //it lets go for a minute and lets whatever else might work have a turn. 0 to keep trying
    //forever."
    private static final int GIVE_UP_SECONDS = 90;

    //walk-out-above-pool: "Lava above the pool the escape began in -- a flow coming over a ledge, a
    //shallow layer on higher ground -- is walked out of rather than swum out of. There is ground
    //under an account standing in that, which is what the swim's plans spend their time looking
    //for, so baritone is simply pointed away from it."
    private static final boolean WALK_OUT_ABOVE_POOL = true;

    //walk-out-blocks: "How far to walk, in blocks, when walking out of lava above the pool. Far
    //enough to be out of whatever is flowing, and the walk is cancelled as soon as the account is
    //definitely out of the lava anyway."
    private static final int WALK_OUT_BLOCKS = 100;

    //clear-height: "How far above the lava's surface to start looking for air to fly at, so a spot
    //picked over the lake is one with room over it rather than one a gust puts the account back in."
    private static final int CLEAR_HEIGHT = 5;

    //stand-aside-seconds: "How often to let go of the account for a moment: every key released,
    //nothing aimed, baritone left alone, so anything else that wants it gets a turn. Baritone taking
    //off on its elytra is what this is for -- it holds jump and aims along its flight to leave the
    //ground, and with this module aiming somewhere else every tick, neither of them gets anywhere.
    //0 to never let go."
    private static final int STAND_ASIDE_SECONDS = 8;

    //stand-aside-ticks: "How long each of those moments lasts. A takeoff wants about a second of
    //held jump to get going, so much under twenty is not really a turn."
    private static final int STAND_ASIDE_TICKS = 20;

    //elytra-grace-seconds: "How long a baritone elytra flight that is already under way gets to fly
    //the account out before this module takes it off it. Its flight is the better way out when it
    //works, since it has a path and this has a guess; what is worse than either is the two of them
    //pulling at once. A flight that keeps the account off the bottom and out of the lava is not
    //taken off it at all."
    private static final int ELYTRA_GRACE_SECONDS = 3;

    //fly-to-air: "Take off and rocket at open air: where the account was standing before it fell
    //in, the column over its head, or any pocket of air the sweep finds with a clear line to it.
    //This is the first thing tried and the only one that gets the account out in seconds, so off
    //here means the escape is a swim whatever the room over the lake looks like."
    private static final boolean FLY_TO_AIR = true;

    //open-air-radius: "How much air there has to be around a point for it to count as somewhere to
    //fly to: air this far out along all six directions from it. One is a gap in the rock, which a
    //glide clips the edge of; three wants a room."
    private static final int OPEN_AIR_RADIUS = 2;

    //air-search-radius: "How far around the account (blocks) the sweep for pockets of air reaches,
    //and with it how far a take-off spot may be looked for. Every block of this is read every
    //retry, so it is the one setting here that costs anything to raise."
    private static final int AIR_SEARCH_RADIUS = 32;

    //fly-to-path: "Also offer the nodes of baritone's path as somewhere to fly to. They are
    //somewhere it meant to walk, so they are usually in the open -- but the escape no longer waits
    //for one of them to come into sight."
    private static final boolean FLY_TO_PATH = true;

    //path-look-ahead: "How many nodes of baritone's path, from where it was walking, are candidates
    //to fly to."
    private static final int PATH_LOOK_AHEAD = 64;

    //max-fly-distance: "How far away (blocks) anything may be and still be flown to. Bounds the
    //raycasts as much as the flight."
    private static final int MAX_FLY_DISTANCE = 96;

    //rocket-interval: "Ticks between rockets while flying out."
    private static final int ROCKET_INTERVAL = 20;

    //fly-timeout-seconds: "How long to keep trying to fly out before giving up on it and swimming
    //instead."
    private static final int FLY_TIMEOUT_SECONDS = 8;

    //swim-to-takeoff: "When there is nowhere to fly to from here, swim to somewhere there is. The
    //pockets of air the sweep found are tried from positions along the surface, and the nearest one
    //with a line to any of them is swum at -- an overhang hiding the room over the lake has an edge,
    //and this is what goes round it. Before everything below, because it ends in a flight rather
    //than a climb."
    private static final boolean SWIM_TO_TAKEOFF = true;

    //shore-radius-chunks: "How far (chunks) to look for a shore: somewhere at the surface with both
    //blocks over it already open, which is a climb out and nothing else -- no breaking, no placing.
    //Worth reaching a long way for, since it is the last way out that costs the account nothing;
    //past this the escape starts taking the lake apart."
    private static final int SHORE_RADIUS_CHUNKS = 6;

    //search-radius: "How far (blocks) to look around the player for a ledge: a block at the lava's
    //surface to build out of or dig into. Short, because both of those are only worth doing close
    //by -- and because a shore anywhere nearer has already been taken."
    private static final int SEARCH_RADIUS = 24;

    //surface-band: "How far below the lava's surface a block still counts as being at its level.
    //Upwards is not a setting: out of lava the account can step up one block and no more."
    private static final int SURFACE_BAND = 2;

    //lava-free-radius: "How far around the space over a block -- the two it would be standing in --
    //has to be free of lava, flowing or source, for the block to be worth making for. Lava past the
    //level of the lake is what this is about: a lavafall coming down leaves rock behind it that is
    //no use at all, since the pocket dug out of it fills straight back in."
    private static final int LAVA_FREE_RADIUS = 1;

    //build-out: "At a ledge, place a block at the height of the lava's top and stand on that instead
    //of digging into the rock. One block out of the bag against a face that is already there,
    //rather than half a minute of pickaxe work the lake can undo. Needs something to place: any full
    //block that does not fall, sand and gravel excepted for the obvious reason."
    private static final boolean BUILD_OUT = true;

    //dig: "The last way out: dig at the block, what is in the way at head height on the way to it
    //and then the two blocks over it, which is the standing space the escape is for. Never anything
    //under the account and never anything holding lava back."
    private static final boolean DIG_THROUGH = true;

    //start-baritone: "At the block, hand the account to baritone with a goal a hundred blocks along
    //the way it is looking, and leave it alone for a couple of seconds to see whether it walks out.
    //Being at the ledge is often all it needs, and it does in one go what digging a standing space
    //does slowly. With dig on as well it gets a go every start-baritone-seconds and the digging
    //fills the gaps; on its own, a walk that is getting somewhere is left to it."
    private static final boolean START_BARITONE = true;

    //start-baritone-seconds: "How long between those goes. The first one comes as soon as the
    //account is at the block."
    private static final int BARITONE_TRY_SECONDS = 5;

    //no-progress-seconds: "How long the account may swim at something without getting any nearer to
    //it before that way out is written off and the next one down is tried. A shore behind a wall
    //reads as open from here and is not a way out at all, and neither is a ledge on the far side of
    //one -- this is what stops the escape swimming at either of them until it burns."
    private static final int NO_PROGRESS_SECONDS = 12;

    //retry-seconds: "How often to look again -- for somewhere to fly to that has come into sight,
    //and for somewhere to swim at."
    private static final int RETRY_SECONDS = 1;

    private enum Phase { NONE, FLY, SWIM }

    /**
     * The rungs of the ladder, in the order they are tried. LIFTOFF swims at a position to take off
     * from, SHORE at somewhere already open, BUILD and DIG both at a ledge -- the difference being
     * which way the standing space gets made once the account is there.
     */
    private enum Plan { LIFTOFF, SHORE, BUILD, DIG }

    //how long the escape keeps the account after it is out of the lava, waiting for it to settle
    //How long out of the lava counts as out of it. A few ticks rather than one: the head comes out
    //on the way up and goes back under, and handing back on that flicker would end an escape that is
    //still swimming.
    private static final int OUT_OF_LAVA_TICKS = 10;

    //How soon after an escape going back into the lava counts as the same lake taking the account
    //back rather than a new one it has walked into.
    private static final int REENTRY_TICKS = 10 * 20;
    //how often to say, in a long escape, where it has got to
    private static final int REPORT_INTERVAL_TICKS = 200;
    //where the old addon kept rockets (AutoStashHunt.replenishRockets), and a slot of this one's own
    //for something to build with -- 1 and 3 are the elytra and the obsidian that the hunt and
    //AutoPortal move about, and standing on either of those is not the plan
    private static final int ROCKET_HOTBAR_SLOT = 0;
    private static final int BUILD_HOTBAR_SLOT = 4;

    //how far a block may be and still be broken, and how long to keep at one before giving it up
    private static final double DIG_REACH = 4.4;
    private static final int DIG_TIMEOUT_TICKS = 200;

    //how far ahead the goal handed to baritone sits, and how long baritone is left alone with it
    private static final int BARITONE_GOAL_DISTANCE = 100;
    private static final int BARITONE_TRY_TICKS = 40;

    /**
     * The trail: where the account was before it fell in, which is the first place asked for air to
     * fly at. Sampled while nothing is going on and only when it has moved a couple of blocks since
     * the last one, so a minute spent standing still does not fill it with one position.
     */
    private static final int TRAIL_SAMPLE_TICKS = 10;
    private static final int TRAIL_POINTS = 48;
    private static final double TRAIL_SPACING = 2.0;

    /**
     * What the searches are allowed to cost. Raycasts are cheap one at a time and not in their
     * hundreds, and the sweep for air reads a block per point, so both are capped: an escape that
     * spends a tick and a half looking for a way out is an escape the lava wins.
     */
    private static final int MAX_FLY_CASTS = 48;
    private static final int MAX_TAKEOFF_CASTS = 160;
    private static final int MAX_SPOT_COLUMNS = 40000;

    //how many flights an escape gets before it stops offering to fly at all
    private static final int MAX_FLY_ATTEMPTS = 3;

    //the sweep for air, and the grid of surface positions a take-off is looked for from: every
    //nth block rather than every one, since a pocket worth flying at is bigger than the step
    private static final int AIR_STEP = 4;
    private static final int AIR_RISE = 24;
    private static final int TAKEOFF_STEP = 3;
    private static final int TAKEOFF_POCKETS = 6;

    //how much nearer counts as getting nearer, for no-progress-seconds
    private static final double PROGRESS_STEP = 0.5;

    //how near a take-off spot counts as standing on it, and how many written-off targets are
    //remembered so a search cannot hand back the one that just failed
    private static final double TAKEOFF_ARRIVED = 2.5;
    private static final int WRITTEN_OFF_MAX = 32;

    //how long the placed block is waited for before the placing is tried again, how long the aim at
    //it is held before the click goes out -- the look packet leaves in the tick after this one --
    //and how many refused clicks it takes before building is written off as not going to happen
    private static final int PLACE_COOLDOWN_TICKS = 10;
    private static final int PLACE_AIM_TICKS = 2;
    private static final int MAX_PLACE_FAILS = 10;

    /**
     * How close to whatever it is making for the account has to be before there is no direction
     * left to steer in, and how far it has to drift back out before there is one again.
     *
     * From on top of a block the way to its middle is whichever way the account has just drifted,
     * and it turns right round as it crosses it: aimed at that every tick, the account spins on the
     * spot and drives back and forth across the block it is trying to climb onto. Inside the first
     * distance the yaw is left alone and forward is let go of -- the jump is what finishes it -- and
     * it is only taken up again past the second, which is what keeps it from flapping between the
     * two a block at a time.
     */
    private static final double AIM_HOLD_DISTANCE = 0.8;
    private static final double AIM_RESUME_DISTANCE = 1.6;

    /**
     * Whether a block is being broken by a held attack key right now, for the mixin that keeps the
     * break alive -- see BlockBreakingKeepAliveMixin. Vanilla only breaks blocks while the cursor is
     * captured, which on a client nobody is looking at it is not.
     */
    public static volatile boolean breakingByHand;

    private Phase phase = Phase.NONE;

    //where baritone's path ran when the escape started, one point per node -- its own copy,
    //because the path is cancelled below and the check is made again every retry
    private List<Vec3d> pathPoints;

    private Vec3d flyTarget;
    //the shore a flight out of the pool carries on to while there is only lava under the account,
    //and how long it has been over lava since it left the pool -- see flyOnToShore()
    private Vec3d shoreTarget;
    private int overLavaTicks;
    private BlockPos standTarget;

    //which rung of the ladder the swim is on, the ones already written off for this escape, and the
    //targets that turned out not to be reachable -- see replan() and giveUp()
    private Plan plan;
    private final EnumSet<Plan> exhausted = EnumSet.noneOf(Plan.class);
    private final List<BlockPos> writtenOff = new ArrayList<>();

    /** Which phase and rung the escape is on, for BlackBox's state trace. */
    public String phaseName(){
        return phase.name() + (plan == null ? "" : "/" + plan.name());
    }

    //where a LIFTOFF swim is heading: a position at the surface with a line to open air, and the
    //pocket it had a line to, which is only kept to say where it is going
    private BlockPos takeoffTarget;
    private Vec3d takeoffPocket;

    //the block being placed, the aim held at it, how long until the next attempt, and how many have
    //come to nothing -- see build()
    private BlockPos buildTarget;
    private int buildAimTicks;
    private int placeCooldown;
    private int placeFails;

    //how near the swim has got to what it is making for, and how long it has been no nearer
    private double bestDistance;
    private int noProgressTicks;

    //flights tried this escape, and how long until another one may be. A line that raycasts clear
    //but flies nowhere raycasts just as clear a second later, so a flight that timed out has to be
    //kept off for a while or the escape spends itself taking off over and over -- see tickFly()
    private int flyAttempts;
    private int flyCooldown;

    //where the account was before it fell in -- newest first, see TRAIL_SAMPLE_TICKS
    private final Deque<Vec3d> trail = new ArrayDeque<>();
    private int trailCooldown;

    //how long the account has been in lava with nothing done about it -- see wait-seconds -- and how
    //long this module is staying off it after an escape that got nowhere, see give-up-seconds
    private int lavaWaitTicks;

    /**
     * Ticks the wait has read "out of the lava" for in a row.
     *
     * One tick out is not out. inLava() leans on the vanilla flag, which flickers as a glide bobs at
     * the surface of a lake, and it reads false outright while the elytra is open and no swim has
     * started -- which is how an account arrives in lava in the first place. A wait that started
     * again on every flicker was a wait that never finished: every LavaEscape line in the log said
     * "leaving it to baritone for 3s", over and over, from the same block, and nothing else ever
     * happened -- no rung of the ladder, nothing mined, no escape at all.
     *
     * So the wait only starts again once the account has read clear for this long together.
     */
    private int lavaClearTicks;

    private static final int LAVA_WAIT_FORGIVE_TICKS = 20;
    private int handBackTicks;

    //how long that is: long enough for the hunt to get a proper turn at it, not so long that a
    //second escape is out of the question if the account is somehow still alive in there
    private static final int HAND_BACK_TICKS = 60 * 20;

    //the block being broken, and the aim for it -- see chooseDigTarget()
    private BlockPos digTarget;
    private float digYaw, digPitch;
    private int digTicks;

    //the top of the lava the account went into: what clear-height is measured from
    private int startSurfaceY;

    //the aim is latched on top of what it is making for -- see AIM_HOLD_DISTANCE
    private boolean aimHeld;

    //ticks a baritone elytra flight has had to itself, and whether the account is somebody else's
    //right this tick
    private int elytraGraceTicks;
    private boolean standingAside;

    //the hand-over to baritone at the block: how long until the next go, and what is left of the
    //current one -- see baritoneTry()
    private int baritoneCooldown;
    private int baritoneTryTicks;

    private int phaseTicks;
    private int escapeTicks;
    private int outOfLavaTicks;

    //ticks since the last escape ended, counted whether or not one is running -- see the wait below
    private int sinceFinish = REENTRY_TICKS;

    //How many escapes from the same lake in a row before the account is handed back instead. One
    //after another is not a series of escapes, it is one escape that is not working, and with the
    //hands-off wait skipped on a re-entry there is nothing else to slow it down.
    private static final int MAX_ESCAPES_IN_A_ROW = 5;

    private int escapesInARow = 0;
    private int rocketCooldown;
    private int searchCooldown;

    /**
     * Whether the account is being got out of lava right now. highway-scan and trail-follower stand
     * aside for this.
     */
    public boolean isEscaping(){
        return phase != Phase.NONE;
    }

    //whether highway-scan or trail-follower was on last tick: the escape works only while one is
    private boolean running;

    //Whether highway-scan or trail-follower is on, which is the only time this does anything.
    private static boolean huntRunning(){
        if(Modules.get() == null) return false;

        HighwayScan scan = HighwayScan.get();
        TrailFollower follower = TrailFollower.get();

        return (scan != null && scan.isActive()) || (follower != null && follower.isActive());
    }

    /**
     * Back to idle, as the old module's onDeactivate was: keys up, AutoGap given back, and the
     * baritone goal this started -- the walk out of a flow or a go at walking out from a ledge --
     * called off. With nothing of this one's under way the keys are left alone, since they are
     * somebody else's.
     */
    private void stop(){
        boolean goal = walkingOutOfLava || baritoneTryTicks > 0;

        if(phase != Phase.NONE || walkingOutOfLava || heldAutoGap){
            reset();
        } else {
            lavaWaitTicks = 0;
            lavaClearTicks = 0;
            handBackTicks = 0;
        }

        if(goal) Pathing.cancel();
    }

    //A disconnect in the middle of an escape leaves the keys held and isEscaping() true, and
    //the hunt stands aside for as long as it is: the next world starts with neither.
    @EventHandler
    private void onGameLeft(GameLeftEvent event){
        stop();

        //positions in the world just left are not somewhere to fly to in the next one
        trail.clear();
    }

    @EventHandler
    private void onTick(TickEvent.Pre event){
        if(mc.player == null || mc.world == null) return;

        //Only while highway-scan or trail-follower is on: with both off this is the old module
        //switched off, and lets go of whatever it held the once.
        if(!huntRunning()){
            if(running){
                running = false;
                stop();
            }

            return;
        }

        running = true;

        //An inventory exchange under way: keys pressed at it would make a mess of it. The old
        //AutoRegear gave up by itself on finding the account in lava, which is what ended this wait
        //there; this one has no such give-up, so a regear in lava holds the escape off until it ends.
        AutoRegear regear = Modules.get().get(AutoRegear.class);
        if(regear != null && regear.currentlyRegearing) return;

        if(handBackTicks > 0) handBackTicks--;
        if(sinceFinish < REENTRY_TICKS) sinceFinish++;

        boolean inLava = inLava();

        if(phase == Phase.NONE){
            //nothing to escape from: keep a note of where the account is, because that is where the
            //air is once it is in the lava and looking for some
            if(!inLava){
                sampleTrail();

                //a flicker out does not undo the wait -- see lavaClearTicks
                if(lavaWaitTicks > 0 && ++lavaClearTicks <= LAVA_WAIT_FORGIVE_TICKS) return;

                lavaWaitTicks = 0;
                lavaClearTicks = 0;

                return;
            }

            lavaClearTicks = 0;

            //Above max-y the lava is something the account passed through rather than something it
            //is in, and the way out of it is to carry on flying. Only the start is asked: an
            //escape that climbs past the height on its way out is not abandoned halfway.
            //
            //Unless the account is standing in it. A flow over a ledge it has landed in is as much
            //of a trap as the pool: nine minutes in one at y 75 on 12 Nov 2026, the takeoff refused
            //for the lava overhead and baritone refusing every walk out of lava, while this module
            //looked the other way (stuck-20261112-123935). On the ground and not gliding, the
            //height does not count.
            boolean standingInIt = mc.player.isOnGround() && !mc.player.isGliding();
            if(mc.player.getY() >= MAX_Y && !standingInIt) return;

            //an escape that has just been given up on: the account is somebody else's for a minute
            //whether it is still in the lava or not
            if(handBackTicks > 0) return;

            /*
             * Hands off for the first wait-seconds of it. Stepping into the edge of a lake is not
             * being in one: baritone walks back out of that by itself, and the account is out again
             * before this has finished counting. Only what it is still standing in a few seconds
             * later is a lake, and that is the one worth cancelling its path over.
             *
             * Not twice over, though. A lake that has the account back within seconds of an escape
             * is not an edge it walked into, and waiting there is sinking: the log of one of these
             * went in at y31, came out, went back in at y30 and was at y24 by the time the wait was
             * up. A hand-back is a different matter -- that is deliberately somebody else's turn,
             * and handBackTicks above is what holds this off through it.
             */
            if(sinceFinish >= REENTRY_TICKS && ++lavaWaitTicks <= WAIT_SECONDS * 20){
                if(lavaWaitTicks == 1){
                    HighwayScanAddon.LOG.info("LavaEscape: in lava at {} {} {} -- leaving it to baritone for {}s",
                        mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ(), WAIT_SECONDS);
                }

                return;
            }

            if(!begin()) return;
        }

        escapeTicks++;
        phaseTicks++;

        if(flyCooldown > 0) flyCooldown--;

        //Long enough. Everything else stands aside for as long as isEscaping() is true -- the hunt
        //does nothing and says nothing the whole time -- so an escape that cannot finish is not a
        //slow escape, it is a hunt that has quietly stopped. Let go, and stay off the account long
        //enough for whatever else might work to have a turn at it.
        if(GIVE_UP_SECONDS > 0 && escapeTicks > GIVE_UP_SECONDS * 20){
            important("Nothing has worked in " + GIVE_UP_SECONDS + "s (" + phase + (plan == null ? "" : "/" + plan)
                + ", " + Math.round(mc.player.getHealth()) + " health) -- handing the account back for " + (HAND_BACK_TICKS / 20) + "s.");

            reset();
            handBackTicks = HAND_BACK_TICKS;

            return;
        }

        //Whether the escape is over is asked before anything is stood aside for. It is the one
        //thing that still has to happen on a tick this module is keeping its hands off: a flight of
        //baritone's it yielded to would otherwise fly the account out and leave the escape running,
        //and the hunt stands aside for as long as it is.
        if(!inLava){
            outOfLavaTicks++;

            /*
             * Out is out.
             *
             * This used to hold the account until it was clear of the lake: a glide clear-height
             * above the surface, or feet on the ground. Holding on meant steering at the spot it had
             * picked for as long as that took -- and once it got there, circling it, because every
             * tick aimed back at a block it had already reached.
             *
             * The spot was never anything but a direction to leave in. Whether where the account
             * ends up is any good is the hunt's business; going back into the lava is this module's,
             * and the conditions at the top of the tick say when that has happened. So there is
             * nothing to hold on for: out of the lava, hand it back, and if the lake takes it again
             * it starts again -- without the hands-off wait the second time, see sinceFinish.
             */
            //...but out over the lake is not out. A flight that left the pool straight up and was
            //let go of there dropped straight back in -- 85 minutes of that on 11 Nov 2026 at
            //1219410 3750062 (stuck-20261111-112223), the lake wider than any spot the escape
            //looks for. While the flight is up and there is nothing but lava under the account it
            //carries on to a shore, see flyOnToShore(), and is handed back over ground -- or after
            //OVER_LAVA_GIVE_UP_TICKS of finding none, which is the old behaviour, later.
            if(outOfLavaTicks > OUT_OF_LAVA_TICKS){
                if(phase == Phase.FLY && mc.player.isGliding() && overLava() && ++overLavaTicks <= OVER_LAVA_GIVE_UP_TICKS){
                    flyOnToShore();
                    return;
                }
                finish(overLavaTicks > OVER_LAVA_GIVE_UP_TICKS
                    ? "still over lava, no shore reached in " + (OVER_LAVA_GIVE_UP_TICKS / 20) + "s"
                    : "out of it");
                return;
            }

        } else {
            outOfLavaTicks = 0;
        }

        if(escapeTicks % REPORT_INTERVAL_TICKS == 0){
            HighwayScanAddon.LOG.info("LavaEscape: still going after {}s: {}{}, at {} {} {}, {} health",
                escapeTicks / 20, phase, phase == Phase.SWIM && plan != null ? "/" + plan : "",
                mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ(), Math.round(mc.player.getHealth()));
        }

        //lava above the pool is a walk, not a swim -- see walkOutOfLava()
        if(walkOutOfLava(inLava)) return;

        //hands off: a walk of baritone's this module asked for, a flight of baritone's that is
        //getting somewhere, and a moment every so often for anything else that wants the account
        if(baritoneTry()) return;
        if(standAside(inLava)) return;

        //Baritone doing anything of its own would fight every key set below -- and from in here its
        //path is the tunnel along the bottom of the lake. Its line is worth keeping a copy of
        //before it goes, which is what makes it still checkable once the account surfaces.
        if(baritoneHasTheAccount()){
            snapshotPath();
            cancelBaritone();
        }

        if(!inLava){
            //Out, with a few ticks to go before it hands back. A glide keeps its rockets, so it
            //carries on away from the surface rather than falling back into it; a swim lets go,
            //since it is either on the shore or about to be back in the lava and starting again.
            if(phase == Phase.FLY) tickFly(false);
            else releaseKeys();

            return;
        }

        if(phase == Phase.FLY) tickFly(true);
        else tickSwim();
    }

    private boolean begin(){
        /*
         * Unless this lake has had enough goes at it.
         *
         * Out of the lava hands the account back, and a lake that takes it straight back gets no
         * hands-off wait the second time, which is what stops it sinking while it waits. The two
         * together are also a loop with nothing bounding it: in, out, in, out, for as long as the
         * account keeps landing back in the same lake. give-up-seconds bounds one escape and this
         * bounds a run of them, the same way and with the same hand-back.
         */
        if(sinceFinish >= REENTRY_TICKS){
            escapesInARow = 0;
        } else if(++escapesInARow > MAX_ESCAPES_IN_A_ROW){
            important(escapesInARow + " escapes from the same lake in a row -- handing the account back for " + (HAND_BACK_TICKS / 20) + "s.");

            escapesInARow = 0;
            reset();
            handBackTicks = HAND_BACK_TICKS;

            return false;
        }

        releaseKeys();

        phase = Phase.SWIM;
        phaseTicks = 0;
        escapeTicks = 0;
        outOfLavaTicks = 0;
        rocketCooldown = 0;
        searchCooldown = 0;
        flyTarget = null;
        standTarget = null;
        pathPoints = null;
        aimHeld = false;
        elytraGraceTicks = 0;
        standingAside = false;
        baritoneCooldown = 0;
        baritoneTryTicks = 0;
        startSurfaceY = lavaSurfaceY();

        plan = null;
        exhausted.clear();
        writtenOff.clear();
        takeoffTarget = null;
        takeoffPocket = null;
        buildTarget = null;
        buildAimTicks = 0;
        placeCooldown = 0;
        placeFails = 0;
        flyAttempts = 0;
        flyCooldown = 0;
        shoreTarget = null;
        overLavaTicks = 0;
        forgetProgress();

        //read before it is cancelled: the line is one of the things the escape asks about
        snapshotPath();

        //A flight already under way is not stopped here. It has a path out of the lake and this
        //module has a guess at one, so it gets its grace first -- see standAside().
        if(!baritoneFlying()) cancelBaritone();

        important("In lava at " + mc.player.getBlockX() + " " + mc.player.getBlockY() + " " + mc.player.getBlockZ() + ", surface at y " + startSurfaceY + ".");

        //not this one's to switch on -- highway-scan and trail-follower arm it with the rest -- but
        //worth saying, since everything below is written as though the damage did not matter
        AutoGap autoGap = autoGap();
        if(autoGap == null || !autoGap.isActive()) important("AutoGap is off: nothing is going to eat, so the lava is doing damage the whole way out.");

        Vec3d target = findFlyTarget();

        if(target != null){
            startFly(target);
            return true;
        }

        debug("Nothing to fly at from in here -- looking for somewhere to swim to.");
        replan();

        return true;
    }

    private void startFly(Vec3d target){
        releaseKeys();
        digTarget = null;
        buildTarget = null;
        aimHeld = false;

        phase = Phase.FLY;
        phaseTicks = 0;
        rocketCooldown = 0;
        flyTarget = target;
        flyAttempts++;

        debug("Open air at " + format(target) + ", " + Math.round(mc.player.getEyePos().distanceTo(target)) + " blocks off with a clear line to it -- flying at it.");
    }

    private void startSwim(String why){
        releaseKeys();

        phase = Phase.SWIM;
        phaseTicks = 0;
        searchCooldown = 0;
        flyTarget = null;
        aimHeld = false;
        baritoneCooldown = 0;
        baritoneTryTicks = 0;

        debug("Swimming instead: " + why + ".");

        replan();
    }

    private void finish(String why){
        important("Out after " + (escapeTicks / 20) + "s (" + why + ").");

        sinceFinish = 0;

        reset();
    }

    private void reset(){
        releaseKeys();
        holdAutoGap(false);

        //the walk out of a flow was this module's, and the escape is over
        if(walkingOutOfLava){
            walkingOutOfLava = false;
            cancelBaritone();
        }

        phase = Phase.NONE;
        lavaWaitTicks = 0;
        lavaClearTicks = 0;
        handBackTicks = 0;
        flyTarget = null;
        standTarget = null;
        digTarget = null;
        pathPoints = null;
        aimHeld = false;
        standingAside = false;
        elytraGraceTicks = 0;
        baritoneCooldown = 0;
        baritoneTryTicks = 0;
        phaseTicks = 0;
        escapeTicks = 0;
        outOfLavaTicks = 0;

        plan = null;
        exhausted.clear();
        writtenOff.clear();
        takeoffTarget = null;
        takeoffPocket = null;
        buildTarget = null;
        buildAimTicks = 0;
        placeCooldown = 0;
        placeFails = 0;
        flyAttempts = 0;
        flyCooldown = 0;
        shoreTarget = null;
        overLavaTicks = 0;
        forgetProgress();
    }

    /**
     * Whether the account is somebody else's for this tick, and nothing here is to touch it.
     *
     * Two reasons it might be. One is a baritone elytra flight already under way: it has a path out
     * and this module has a guess at one, so it gets elytra-grace-seconds to do the job, and for as
     * long as it keeps the account actually flying it keeps them -- only a flight that cannot get
     * off the bottom spends them, and once they are gone it is cancelled and this takes over. The
     * other is the moment every stand-aside-seconds when everything is let go of on purpose, so
     * whatever else wants a turn can have one: a takeoff needs a second of held jump and a steady
     * aim, neither of which it can have while this sets both every tick.
     *
     * Standing aside is doing nothing whatever -- no keys, no aim, baritone left alone. The keys go
     * up once on the way in rather than every tick, so whatever takes them next keeps them.
     */
    private boolean standAside(boolean inLava){
        boolean flying = baritoneFlying();

        //Spent for as long as the account is still in the lava, whether the flight has it off the
        //bottom or not: a glide through a lake is a way out and a glide around inside one is not,
        //and the difference between them is whether it is out of it a few seconds later. Out of the
        //lava it costs nothing -- there is nothing left to escape from, and the tick above has
        //already started counting the escape out.
        if(flying && inLava) elytraGraceTicks++;

        boolean forBaritone = flying && elytraGraceTicks <= ELYTRA_GRACE_SECONDS * 20;

        //at the end of each interval rather than the start of it: the escape gets on with it first
        //and lets go afterwards, instead of opening with a second of nothing
        int interval = STAND_ASIDE_SECONDS * 20;
        boolean forAnyone = interval > 0 && escapeTicks % interval >= Math.max(1, interval - STAND_ASIDE_TICKS);

        if(!forBaritone && !forAnyone){
            standingAside = false;
            return false;
        }

        if(!standingAside){
            standingAside = true;
            releaseKeys();
            digTarget = null;
            aimHeld = false;

            HighwayScanAddon.LOG.info("LavaEscape: hands off {}s in, for {}{}", escapeTicks / 20,
                forBaritone ? "baritone's elytra" : "anything else that wants the account",
                flying ? " (its flight is running)" : "");
        }

        return true;
    }

    /**
     * Whether baritone is having its go at walking the account out, and for how much longer.
     *
     * Being at the ledge is often all it needs: from a block it can stand on it walks out by itself,
     * and it does in one go what digging a standing space out does slowly. So at the block, every
     * start-baritone-seconds, it is handed a goal a hundred blocks along the way the account is
     * looking and then left alone -- no keys, no aim, and none of the cancelling below, because a
     * path cancelled on the next tick is no path at all. That is what makes this a window rather
     * than a call.
     *
     * At the block only, never out in the lake. Baritone plans from the block the account is standing
     * in, and from inside a lake what it plans is a tunnel along the bottom of it -- the thing this
     * module exists to stop it doing.
     */
    private boolean baritoneTry(){
        if(baritoneTryTicks > 0){
            baritoneTryTicks--;

            //A walk that is out of the lava and still going gets the rest of it: it is on its way
            //and the finish check above ends the escape the moment it is standing. Still in the lava
            //it does not, however long it has been pathing, and whether or not digging is on -- a
            //path planned from inside a lake is the tunnel along the bottom of it, and two seconds of
            //that is all this window is willing to pay to find out.
            if(baritoneTryTicks == 0 && !inLava() && Pathing.isPathing()){
                baritoneTryTicks = BARITONE_TRY_TICKS;
            }

            return true;
        }

        if(!START_BARITONE || phase != Phase.SWIM) return false;
        if(standTarget == null || !inDigReach(standTarget)) return false;

        //standing on the block, not afloat beside it: within reach of the shore while still in the
        //lake, every try let the keys go for two seconds and the swim never got its push in
        if(!mc.player.isOnGround()) return false;

        //counted in ticks spent at the block, and starting at zero, so the first go comes on arriving
        if(--baritoneCooldown > 0) return false;

        baritoneCooldown = BARITONE_TRY_SECONDS * 20;

        releaseKeys();
        digTarget = null;

        //folded, or there is nothing to walk with: the elytra may still be open from the flight, and
        //a glide does not follow a path
        if(mc.player.isGliding()) mc.player.stopGliding();

        Vec3d look = Vec3d.fromPolar(0, mc.player.getYaw());
        int goalX = (int) Math.round(mc.player.getX() + look.x * BARITONE_GOAL_DISTANCE);
        int goalZ = (int) Math.round(mc.player.getZ() + look.z * BARITONE_GOAL_DISTANCE);

        //cancels whatever it was doing and sets the goal, as the old cancelEverything + setGoalAndPath
        Pathing.pathTo(new Pathing.XZ(goalX, goalZ));

        baritoneTryTicks = BARITONE_TRY_TICKS;

        debug("Letting baritone try to walk out of it, towards " + goalX + " " + goalZ + ".");

        return true;
    }

    /** Whether baritone is flying the account on its elytra, which is not a path and never was. */
    private boolean baritoneFlying(){
        return Pathing.elytraActive();
    }

    /**
     * Whether baritone is doing anything with the account at all.
     *
     * Its elytra flight is asked about on its own because it is not a path: the process flies
     * without one, so isPathing() is false the whole way, and a check that only asked about paths
     * left the flight running underneath the swim. Two things aiming the same player every tick is a
     * player that spins where it stands, and a break whose block is somewhere else by the time the
     * next tick looks at it.
     */
    private boolean baritoneHasTheAccount(){
        return Pathing.isPathing() || baritoneFlying();
    }

    //How much lava may stand over the account's feet for it to count as a flow rather than a pool,
    //and how far above the pool's own surface is above it rather than at it.
    private static final int ABOVE_POOL_MARGIN = 1;

    //whether the walk below is this module's, so that it is called off with the escape
    private boolean walkingOutOfLava = false;

    /**
     * Whether the lava the account is in is above the pool rather than the pool itself.
     *
     * Two ways that is true, and the first is the one that happens. Standing on something with no
     * more than a block of lava over its feet is a flow or a puddle, whatever height it is at:
     * there is ground underneath, which is the thing the swim's plans spend their time looking for.
     * The bottom of a deep pool is standing on something too, which is why the depth over the feet
     * is asked about -- down there the surface is many blocks up.
     *
     * The other is the literal one: higher than the surface the escape began at, which is an account
     * that has got above the pool and found more lava up there.
     */
    private boolean abovePool(){
        int feet = mc.player.getBlockY();

        if(mc.player.isOnGround() && lavaSurfaceY() - feet <= ABOVE_POOL_MARGIN) return true;

        return mc.player.getY() > startSurfaceY + ABOVE_POOL_MARGIN;
    }

    /**
     * Lava above the pool is walked out of.
     *
     * The plans the swim works through -- a spot to take off from, a shore to reach, a ledge to
     * build or dig to -- are all about getting out of a body of lava deep enough to be in. Lava a
     * block or more above the surface the escape began at is not that: it is a flow coming over a
     * ledge, or a shallow layer on higher ground, and there is something solid under the account
     * standing in it. All it has to do is leave, and the one thing it knows about which way is
     * where it is looking.
     *
     * So baritone is pointed walk-out-blocks that way and left to it. The walk is called off the
     * moment the escape finishes, which is the module's own "definitely out of it" -- a few ticks
     * clear of the lava rather than one, so the step out of a flow does not end it half way.
     */
    private boolean walkOutOfLava(boolean inLava){
        if(!WALK_OUT_ABOVE_POOL) return false;
        //a flight climbing out through the surface is in lava above the pool for a tick or two;
        //it is not something to walk out of, and the walk it asked baritone for from mid-air went
        //nowhere every time (stuck-20261111-112223)
        if(phase == Phase.FLY) return false;
        if(!inLava) return false;
        if(!abovePool()) return false;

        //already walking: baritone's goal process stops both on arriving and on finding no way, and
        //either is a reason to point it somewhere again rather than to stand in the lava
        if(walkingOutOfLava && Pathing.goalActive()){
            return true;
        }

        double yaw = Math.toRadians(mc.player.getYaw());
        int blocks = WALK_OUT_BLOCKS;

        //minecraft look direction: (-sin(yaw), cos(yaw))
        int toX = (int)Math.round(mc.player.getX() - Math.sin(yaw) * blocks);
        int toZ = (int)Math.round(mc.player.getZ() + Math.cos(yaw) * blocks);

        debug("In lava above the pool at y " + mc.player.getBlockY() + " (the pool's surface was y "
            + startSurfaceY + ") -- walking " + blocks + " blocks to " + toX + " " + toZ);

        walkingOutOfLava = true;

        releaseKeys();
        //cancels whatever baritone was doing first, as the old cancelBaritone() before it did
        Pathing.pathTo(new Pathing.XZ(toX, toZ));

        return true;
    }

    private void cancelBaritone(){
        Pathing.cancel();
    }

    /**
     * Whether the escape has done its job. A flight is over once it is gliding with the lake
     * behind it -- either high enough over it that a dip cannot put it back in, or past its edge
     * with nothing but air underneath, which is how a line that ran straight across the lake ends.
     * A swim is over the moment the account stands on something, which is the state the hunt's
     * stuck handling knows what to do with.
     */
    /**
     * Feet in the lava, or sinking into it. isInLava() alone misses the tick or two after a fall
     * where the player is inside the column but not yet counted as touching it; the block checks
     * alone would hold on to a glide passing a block over the surface, which is why they are only
     * asked while the elytra is folded.
     */
    private boolean inLava(){
        if(mc.player.isInLava()) return true;

        //A glide over a lake is not being in one -- but once a swim is under way it is. An elytra
        //that was open when the account went in stays open, and letting that count as being out
        //ended the escape with the account still in the lava.
        if(mc.player.isGliding() && phase != Phase.SWIM) return false;

        BlockPos pos = mc.player.getBlockPos();
        return isLava(pos) || isLava(pos.down());
    }

    private boolean isLava(BlockPos pos){
        return mc.world.getBlockState(pos).getFluidState().isIn(FluidTags.LAVA);
    }

    /**
     * The top of the lava the account is in: up from its feet for as long as there is still lava.
     * A ceiling over the lake ends it just the same -- the surface is where the lava stops either
     * way, and that is the height a block to stand on has to be at.
     */
    private int lavaSurfaceY(){
        BlockPos pos = mc.player.getBlockPos();
        int y = pos.getY();
        int top = Math.min(mc.world.getTopYInclusive(), y + 48);

        while(y < top && isLava(new BlockPos(pos.getX(), y + 1, pos.getZ()))) y++;

        return y;
    }

    //--- the flight -----------------------------------------------------------------------------

    //how long a flight that got out of the pool is kept going over lava before it is handed back anyway
    private static final int OVER_LAVA_GIVE_UP_TICKS = 20 * 45;
    //the step the columns are sampled at when a shore is looked for -- a shore is wide
    private static final int SHORE_LOOK_STEP = 4;

    /** Whether the first block under the account, down to 64 below, is lava. */
    private boolean overLava(){
        BlockPos pos = mc.player.getBlockPos();
        int bottom = Math.max(mc.world.getBottomY(), pos.getY() - 64);
        for(int y = pos.getY(); y >= bottom; y--){
            BlockPos below = new BlockPos(pos.getX(), y, pos.getZ());
            if(mc.world.getBlockState(below).isAir()) continue;
            return isLava(below);
        }
        return false;
    }

    /**
     * The nearest column within shore range whose top, at or a little above the lava, is solid
     * ground with room to stand and a clear line to it -- somewhere to fly to -- or null when none
     * is in sight.
     *
     * The line is what makes it a shore. Over a lake under a low roof the top of that roof is a
     * column top in range as well, and without the raycast it was flown at: rocket after rocket
     * head first into the rock overhead (br, 5 Dec 2026, 3751659 31 3467555).
     */
    private Vec3d findShore(){
        int radius = Math.max(AIR_SEARCH_RADIUS, SHORE_RADIUS_CHUNKS * 16);
        BlockPos at = mc.player.getBlockPos();
        Vec3d eye = mc.player.getEyePos();
        Vec3d best = null;
        double bestDistance = Double.MAX_VALUE;
        for(int ring = SHORE_LOOK_STEP; ring <= radius; ring += SHORE_LOOK_STEP){
            for(int dx = -ring; dx <= ring; dx += SHORE_LOOK_STEP){
                for(int dz = -ring; dz <= ring; dz += SHORE_LOOK_STEP){
                    if(Math.abs(dx) != ring && Math.abs(dz) != ring) continue;
                    int x = at.getX() + dx;
                    int z = at.getZ() + dz;
                    if(!mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;
                    Vec3d spot = standableTop(x, z, startSurfaceY);
                    if(spot == null) continue;
                    double distance = spot.squaredDistanceTo(mc.player.getEntityPos());
                    if(distance < bestDistance && canFlyTo(eye, spot)){
                        bestDistance = distance;
                        best = spot;
                    }
                }
            }
            if(best != null) return best;
        }
        return null;
    }

    //a point three blocks over the top solid block of a column, if that top lies between a block
    //under the lava's surface and twelve above it and has two blocks of room: null for lava, for
    //nothing there, or for no room
    private Vec3d standableTop(int x, int z, int surfaceY){
        for(int y = surfaceY + 12; y >= surfaceY - 1; y--){
            BlockPos pos = new BlockPos(x, y, z);
            if(mc.world.getBlockState(pos).isAir()) continue;
            if(isLava(pos)) return null;
            if(!mc.world.getBlockState(pos).isSolidBlock(mc.world, pos)) return null;
            if(!mc.world.getBlockState(pos.up()).isAir() || !mc.world.getBlockState(pos.up(2)).isAir()) return null;
            return new Vec3d(x + 0.5, y + 3, z + 0.5);
        }
        return null;
    }

    //the flight out, carried on over the lake: at the shore where one is in sight, straight on
    //at flying height otherwise, the ground arriving as the chunks do. A shore the line to has
    //closed on is dropped at the next look rather than flown on at.
    private void flyOnToShore(){
        if(shoreTarget == null || overLavaTicks % 20 == 1){
            Vec3d found = findShore();
            if(found != null && (shoreTarget == null || found.squaredDistanceTo(shoreTarget) > 16)){
                debug("Over the lake with nothing but lava under me -- flying on to the shore at " + format(found) + ", "
                    + Math.round(Math.hypot(found.x - mc.player.getX(), found.z - mc.player.getZ())) + " blocks off.");
            }
            shoreTarget = found;
        }
        Vec3d aim = shoreTarget;
        if(aim == null){
            double yaw = Math.toRadians(mc.player.getYaw());
            aim = new Vec3d(mc.player.getX() - Math.sin(yaw) * 32, mc.player.getY(), mc.player.getZ() + Math.cos(yaw) * 32);
            if(overLavaTicks == 1){
                debug("Over the lake with nothing but lava under me and no shore in "
                    + Math.max(AIR_SEARCH_RADIUS, SHORE_RADIUS_CHUNKS * 16) + " blocks -- flying straight on.");
            }
        }
        aimAt(aim);
        tickFly(false);
    }

    private void tickFly(boolean inLava){
        //Only while it is still in the lava: out of it and climbing away, a flight that runs out of
        //patience has nothing to swim in, and the hand-back a few ticks later ends it anyway.
        if(inLava && phaseTicks > FLY_TIMEOUT_SECONDS * 20){
            //The line to it is still clear -- it was checked a second ago -- so nothing stops the
            //next retry taking off at the same place again. Hence the wait, and hence the giving up
            //altogether after a few goes: whatever is wrong with flying out of here is not the line.
            flyCooldown = FLY_TIMEOUT_SECONDS * 20;

            if(flyAttempts >= MAX_FLY_ATTEMPTS){
                exhausted.add(Plan.LIFTOFF);
                important("Three flights and still in it -- no more flying this escape.");
            }

            startSwim("the flight got nowhere in " + FLY_TIMEOUT_SECONDS + "s");
            return;
        }

        if(inLava && !hasElytra()){
            startSwim("no elytra to fly with");
            return;
        }

        //Aim first: the glide leaves along the look direction and every rocket pushes that way.
        //Only while it is still in the lava, though. The spot is a direction to leave in, and an
        //account that has left keeps the heading instead of turning back onto a block it has
        //already passed -- which is the circling it used to do around its own escape spot.
        if(inLava) aimAt(flyTarget);

        if(!mc.player.isGliding()){
            //A held jump is what swimming up in lava is, and it is what gets the account off the
            //bottom of the lake: being on the ground is the one thing the server refuses to start
            //a flight from. Being in the lava is not -- the elytra opens in it, so there is no
            //surfacing to wait for first.
            setPressed(mc.options.jumpKey, true);

            if(!mc.player.isOnGround() && phaseTicks % 2 == 0){
                mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
            }

            return;
        }

        setPressed(mc.options.jumpKey, false);

        //the apple comes first: a rocket mid-bite swaps the hand away and the eat starts over
        if(eating()) return;

        if(rocketCooldown > 0){
            rocketCooldown--;
            return;
        }

        rocketCooldown = ROCKET_INTERVAL;
        useRocket();
    }

    /**
     * Somewhere to fly at, or null when there is nowhere. Four sources of guesses, asked in this
     * order because that is the order they are worth flying at in:
     *
     *  - The trail: where the account was standing or flying before it fell in, newest first. It was
     *    out there a moment ago, so that is air, and it is the way it came -- which is the one
     *    direction known to lead somewhere rather than into more rock.
     *  - The column over its head, from clear-height up. A fall into a lake leaves a hole over it,
     *    and straight up is the shortest flight there is.
     *  - The nodes of baritone's line, furthest first, as before: each one is somewhere it meant to
     *    walk, so the one that gets furthest from the lake for the same rockets is the one to take.
     *  - The sweep: every AIR_STEP blocks around the account, anything with air on all six sides of
     *    it, nearest first -- a near pocket is likelier to have a clear line to it and the lake is
     *    left behind either way.
     *
     * Then one raycast each, in that order, and the first that comes back clear is the answer. The
     * casts are capped: the point of the order is that the good guesses are at the front of it.
     */
    private Vec3d findFlyTarget(){
        if(!canFly()) return null;

        Vec3d eye = mc.player.getEyePos();
        List<Vec3d> candidates = new ArrayList<>();

        if(FLY_TO_AIR){
            addTrailTargets(candidates);
            addCeilingTargets(candidates);
        }

        if(FLY_TO_PATH) addPathTargets(candidates);

        Vec3d found = firstClear(eye, candidates);
        if(found != null || !FLY_TO_AIR) return found;

        //The sweep is the dear one -- thousands of block reads -- so it runs only once the cheap
        //guesses have all come back with rock in the way. Which is the usual way round: the way the
        //account came in is the way out often enough that most escapes never sweep at all.
        return firstClear(eye, sweepForAir());
    }

    private Vec3d firstClear(Vec3d eye, List<Vec3d> candidates){
        int casts = 0;

        for(Vec3d point : candidates){
            if(++casts > MAX_FLY_CASTS) return null;
            if(canFlyTo(eye, point)) return point;
        }

        return null;
    }

    /** Whether flying is on the table at all: something to fly with, and no flight just failed. */
    private boolean canFly(){
        if(!FLY_TO_AIR && !FLY_TO_PATH) return false;
        if(flyCooldown > 0 || flyAttempts >= MAX_FLY_ATTEMPTS) return false;

        return hasElytra() && InvUtils.find(Items.FIREWORK_ROCKET).found();
    }

    //Under three blocks there is nothing to take off for, and the line to it says nothing about
    //whether there is room to fly; past max-fly-distance is further than the rockets are for.
    private boolean inFlyRange(Vec3d eye, Vec3d point){
        double distance = eye.squaredDistanceTo(point);
        return distance >= 9 && distance <= (double) MAX_FLY_DISTANCE * MAX_FLY_DISTANCE;
    }

    private void addTrailTargets(List<Vec3d> candidates){
        Vec3d eye = mc.player.getEyePos();

        for(Vec3d point : trail){
            if(!inFlyRange(eye, point)) continue;
            //it was air when the account was standing in it, which is not to say it still is: a
            //position that has had the lake rise into it is no use
            if(!openAir(BlockPos.ofFloored(point))) continue;

            candidates.add(point);
        }
    }

    private void addCeilingTargets(List<Vec3d> candidates){
        Vec3d eye = mc.player.getEyePos();
        int from = startSurfaceY + CLEAR_HEIGHT;
        int to = Math.min(mc.world.getTopYInclusive(), startSurfaceY + AIR_RISE);

        for(int y = from; y <= to; y += 2){
            Vec3d point = new Vec3d(Math.floor(mc.player.getX()) + 0.5, y, Math.floor(mc.player.getZ()) + 0.5);

            if(!inFlyRange(eye, point)) continue;
            if(!openAir(BlockPos.ofFloored(point))) continue;

            candidates.add(point);
        }
    }

    private void addPathTargets(List<Vec3d> candidates){
        if(pathPoints == null || pathPoints.isEmpty()) return;

        Vec3d eye = mc.player.getEyePos();

        for(int i = pathPoints.size() - 1; i >= 0; i--){
            Vec3d point = pathPoints.get(i);
            if(inFlyRange(eye, point)) candidates.add(point);
        }
    }

    /**
     * The sweep: points with air all round them, nearest first. Every AIR_STEP blocks horizontally
     * out to air-search-radius and every three up from just over the lava, which is coarse on
     * purpose -- a pocket that a glide fits through is wider than the step, and a grid this size is
     * a block read per point before anything expensive happens to it.
     *
     * Kept as points rather than the one best of them, because which of them has a clear line to it
     * is the thing that decides, and that is not known until the raycasts in findFlyTarget() -- and
     * findTakeoffSpot() wants the whole list again for a different reason.
     */
    private List<Vec3d> sweepForAir(){
        Vec3d eye = mc.player.getEyePos();
        int radius = AIR_SEARCH_RADIUS;

        int from = Math.max(mc.world.getBottomY() + 1, startSurfaceY + 1);
        int to = Math.min(mc.world.getTopYInclusive(), startSurfaceY + AIR_RISE);

        List<Vec3d> found = new ArrayList<>();

        for(int dx = -radius; dx <= radius; dx += AIR_STEP){
            for(int dz = -radius; dz <= radius; dz += AIR_STEP){
                int x = mc.player.getBlockX() + dx;
                int z = mc.player.getBlockZ() + dz;

                //an unloaded chunk reads as air, and flying at air that isn't there is flying at rock
                if(!mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;

                for(int y = from; y <= to; y += 3){
                    BlockPos pos = new BlockPos(x, y, z);
                    Vec3d point = Vec3d.ofCenter(pos);

                    if(!inFlyRange(eye, point)) continue;
                    if(!openAir(pos)) continue;

                    found.add(point);
                }
            }
        }

        found.sort(Comparator.comparingDouble(eye::squaredDistanceTo));

        return found;
    }

    /**
     * Whether a point has air around it in every direction, out to open-air-radius. The arms of a
     * cross rather than the whole cube: a cube is (2r+1)^3 block reads and the sweep asks this of
     * thousands of points, while six arms is what tells a room from the gap between two blocks,
     * which is the only distinction that matters here.
     */
    private boolean openAir(BlockPos pos){
        if(!isAirLike(pos)) return false;

        int radius = OPEN_AIR_RADIUS;

        for(Direction direction : Direction.values()){
            for(int i = 1; i <= radius; i++){
                if(!isAirLike(pos.offset(direction, i))) return false;
            }
        }

        return true;
    }

    //where the account has been, newest first and a couple of blocks apart, for as long as nothing
    //is wrong -- see TRAIL_SAMPLE_TICKS
    private void sampleTrail(){
        if(--trailCooldown > 0) return;

        trailCooldown = TRAIL_SAMPLE_TICKS;

        Vec3d at = mc.player.getEyePos();
        Vec3d last = trail.peekFirst();

        if(last != null && last.squaredDistanceTo(at) < TRAIL_SPACING * TRAIL_SPACING) return;

        trail.addFirst(at);
        while(trail.size() > TRAIL_POINTS) trail.removeLast();
    }

    /**
     * Whether the straight line from the eyes to the point is clear of rock. FluidHandling.NONE,
     * so the lava is not in the way of it: the account carries enchanted golden apples for exactly
     * this and comes out the far side of a lake it flew through. Submerged is no objection either
     * -- the elytra opens in lava, and a rocket pushes a glide through it.
     *
     * Water is another matter. A glide ends the moment it touches any, so a line through some is
     * not one to take, and the raycast that ignores the lava ignores that too.
     */
    private boolean canFlyTo(Vec3d eye, Vec3d point){
        HitResult result = mc.world.raycast(new RaycastContext(eye, point, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));
        if(result.getType() != HitResult.Type.MISS) return false;

        return !crossesWater(eye, point);
    }

    //a block at a time along a line that has already come back clear of rock, so this runs for at
    //most one candidate a check
    private boolean crossesWater(Vec3d from, Vec3d to){
        Vec3d line = to.subtract(from);
        int steps = (int) Math.ceil(line.length());
        if(steps <= 0) return false;

        Vec3d step = line.multiply(1.0 / steps);

        for(int i = 0; i <= steps; i++){
            if(mc.world.getBlockState(BlockPos.ofFloored(from.add(step.multiply(i)))).getFluidState().isIn(FluidTags.WATER)) return true;
        }

        return false;
    }

    /**
     * Whether AutoGap has an apple halfway down. An enchanted golden apple is fire resistance, and
     * that is what turns a swim or a flight through lava into something that can be taken slowly;
     * changing the held slot or using another item cancels the bite and it starts again from
     * nothing, so everything here that touches an item asks this first.
     */
    private boolean eating(){
        AutoGap autoGap = autoGap();
        if(autoGap == null || !autoGap.isEating()) return false;

        //a bite under way keeps the hand only while it is needed soon -- see swim()
        return !fireResistanceFor(EAT_FIRST_TICKS);
    }

    //how much fire resistance has to be left for the hand to go to a block or the pickaxe first
    private static final int EAT_FIRST_TICKS = 20 * 15;

    private boolean fireResistanceFor(int ticks){
        StatusEffectInstance fire = mc.player.getStatusEffect(StatusEffects.FIRE_RESISTANCE);
        return fire != null && fire.getDuration() >= ticks;
    }

    //whether this module switched AutoGap off for the hand, so it is this module that puts it back
    private boolean heldAutoGap;

    private void holdAutoGap(boolean hold){
        AutoGap autoGap = autoGap();
        if(autoGap == null) return;

        if(hold && !heldAutoGap && autoGap.isActive()){
            heldAutoGap = true;
            autoGap.toggle();
            debug("AutoGap held off for the hand -- fire resistance has time left.");
        } else if(!hold && heldAutoGap){
            heldAutoGap = false;
            if(!autoGap.isActive()) autoGap.toggle();
        }
    }

    //Meteor's AutoGap, or null before the modules are there
    private static AutoGap autoGap(){
        return Modules.get() == null ? null : Modules.get().get(AutoGap.class);
    }

    //worn and not on its last point of durability, which is what ElytraItem.isUsable used to ask
    private boolean hasElytra(){
        ItemStack chest = mc.player.getEquippedStack(EquipmentSlot.CHEST);
        return chest.getItem() == Items.ELYTRA && !chest.willBreakNextUse();
    }

    private void useRocket(){
        FindItemResult rocket = InvUtils.findInHotbar(Items.FIREWORK_ROCKET);

        if(!rocket.found()){
            //the hunt's own rocket refill is in the half of its tick that stands aside for this,
            //so the hotbar is this one's to fill while it has the account
            FindItemResult spare = InvUtils.find(Items.FIREWORK_ROCKET);
            if(spare.found()) InvUtils.move().from(spare.slot()).toHotbar(ROCKET_HOTBAR_SLOT);

            return; //in the hotbar from the next tick on
        }

        if(rocket.isOffhand()){
            mc.interactionManager.interactItem(mc.player, Hand.OFF_HAND);
            mc.player.swingHand(Hand.OFF_HAND);
            return;
        }

        InvUtils.swap(rocket.slot(), true);
        mc.interactionManager.interactItem(mc.player, Hand.MAIN_HAND);
        mc.player.swingHand(Hand.MAIN_HAND);
        InvUtils.swapBack();
    }

    //--- the swim -------------------------------------------------------------------------------

    private void tickSwim(){
        if(--searchCooldown <= 0){
            searchCooldown = RETRY_SECONDS * 20;

            //the head comes out of the lava on the way up, and what is in sight changes with it:
            //flying is the faster way out the moment it becomes possible at all, whatever rung the
            //swim has got down to
            Vec3d target = findFlyTarget();

            if(target != null){
                startFly(target);
                return;
            }

            refreshPlan();
        }

        trackProgress();
        swim();
    }

    /**
     * Keeps the rung the swim is on supplied with somewhere to go, and drops it down a rung when it
     * cannot be. Only the cheap searches run here every retry: the ledge for building and digging is
     * twenty-odd blocks of blocks and is looked at again each time in case something nearer has come
     * into range, while the shore is up to six chunks of them and is left alone for as long as the
     * one already picked is still a shore.
     */
    private void refreshPlan(){
        if(plan == null){
            replan();
            return;
        }

        switch(plan){
            case LIFTOFF -> {
                //a spot to take off from is worth nothing without the elytra or the rockets to take
                //off with, and either can run out on the way there
                if(!canFly()){
                    giveUp("nothing left to fly with");
                    return;
                }

                //findFlyTarget() has just said there is nothing to fly at from where the account is.
                //Being at the spot and hearing that means the spot was wrong about what it could see
                //-- the raycast from a guessed eye position is not the one from a real head.
                if(takeoffTarget == null || arrived(takeoffTarget, TAKEOFF_ARRIVED)){
                    giveUp("nothing to fly at from there either");
                }
            }

            case SHORE -> {
                if(standTarget == null || !isSpot(standTarget) || !isOpen(standTarget)) replan();
            }

            case BUILD, DIG -> {
                //once a block has been placed it is the way out, and nothing nearer is worth a swap
                if(buildTarget != null) return;

                BlockPos ledge = findSpot(SEARCH_RADIUS, false);

                if(ledge == null){
                    //nowhere yet is not nowhere: the account is still rising, and a second later
                    //more of the lake's wall is in range than was last time
                    if(standTarget == null && phaseTicks % (REPORT_INTERVAL_TICKS / 2) == 0){
                        debug("No ledge within " + SEARCH_RADIUS + " blocks -- swimming on and looking again.");
                    }

                    return;
                }

                if(!ledge.equals(standTarget) && (standTarget == null || !inDigReach(standTarget))) makeFor(ledge);
            }
        }
    }

    /**
     * Picks the highest rung of the ladder with somewhere to go, and says which one it is. Rungs
     * written off earlier in the escape are skipped, so this only ever moves downwards:
     *
     *  LIFTOFF a position at the surface with a line to open air -- ends in a flight
     *  SHORE   somewhere at the surface already open -- ends in a climb, and costs nothing
     *  BUILD   a ledge and a block to place at the lava's height beside it
     *  DIG     a ledge to open a pocket in, which is where this started and where it ends up
     *
     * DIG is the floor. It is picked whether or not it has anywhere to go: with no ledge in range
     * the swim keeps its heading and rises, and the search runs again a second later with more of
     * the world in reach, which is the same thing the module has always done when it found nothing.
     */
    private void replan(){
        takeoffTarget = null;
        takeoffPocket = null;
        buildTarget = null;
        digTarget = null;
        standTarget = null;
        buildAimTicks = 0;
        placeCooldown = 0;
        placeFails = 0;
        forgetProgress();

        if(FLY_TO_AIR && SWIM_TO_TAKEOFF && !exhausted.contains(Plan.LIFTOFF) && canFly()){
            BlockPos spot = findTakeoffSpot();

            if(spot != null){
                plan = Plan.LIFTOFF;
                takeoffTarget = spot;

                debug("Nothing to fly at from here, but there is from " + spot.getX() + " " + spot.getY() + " " + spot.getZ()
                    + (takeoffPocket == null ? "" : " (air at " + format(takeoffPocket) + ")") + " -- swimming there to take off.");

                return;
            }

            exhausted.add(Plan.LIFTOFF);
        }

        if(!exhausted.contains(Plan.SHORE)){
            BlockPos shore = findSpot(SHORE_RADIUS_CHUNKS * 16, true);

            if(shore != null){
                plan = Plan.SHORE;
                standTarget = shore;

                debug("Shore at " + shore.getX() + " " + shore.getY() + " " + shore.getZ() + ", "
                    + Math.round(Math.sqrt(shore.getSquaredDistance(mc.player.getEntityPos()))) + " blocks off and open over it -- swimming at it, nothing to break.");

                return;
            }

            exhausted.add(Plan.SHORE);
            debug("No shore within " + SHORE_RADIUS_CHUNKS + " chunks -- taking the lake apart instead.");
        }

        BlockPos ledge = findSpot(SEARCH_RADIUS, false);

        if(!exhausted.contains(Plan.BUILD) && BUILD_OUT){
            if(!findBuildBlock().found()){
                exhausted.add(Plan.BUILD);
                debug("Nothing in the bag to build with.");
            } else if(ledge != null){
                plan = Plan.BUILD;
                standTarget = ledge;

                debug("Ledge at " + ledge.getX() + " " + ledge.getY() + " " + ledge.getZ()
                    + " -- swimming at it to place a block at the surface and stand on that.");

                return;
            }
        }

        plan = Plan.DIG;
        standTarget = ledge;

        if(ledge != null){
            debug("Ledge at " + ledge.getX() + " " + ledge.getY() + " " + ledge.getZ() + " -- digging into it, which is the last way out there is.");
        } else {
            debug("Nowhere in range at all -- swimming on and looking again.");
        }
    }

    /**
     * Writes off what the swim is making for, and the rung it was making for it on. A shore that
     * reads as open from here but sits behind a wall is not a way out, and nor is a ledge on the far
     * side of one; without this the escape swims at either of them until the apples run out.
     *
     * Both the target and the rung go: the target so the search does not hand back the same one a
     * second later, the rung because whatever is between the account and it is in the way of the
     * next one along as well, near enough. DIG keeps its rung -- it is the floor of the ladder and
     * there is nothing under it to fall to -- and only loses the ledge it was making for.
     */
    private void giveUp(String why){
        BlockPos target = plan == Plan.LIFTOFF ? takeoffTarget : standTarget;

        if(target != null && writtenOff.size() < WRITTEN_OFF_MAX) writtenOff.add(target);

        if(plan != null){
            debug(name(plan) + " is off: " + why + ".");
            if(plan != Plan.DIG) exhausted.add(plan);
        }

        plan = null;
        replan();
    }

    /**
     * Whether the swim is getting anywhere. Only while it is a swim: with a block being broken or
     * placed the account is meant to be standing still, and once it is within reach of what it is
     * making for there is nothing left to travel -- what happens there has its own timeouts.
     */
    private void trackProgress(){
        Vec3d at = currentTargetPoint();

        if(at == null || digTarget != null || buildTarget != null){
            noProgressTicks = 0;
            atTargetTicks = 0;
            return;
        }

        if(standTarget != null && inDigReach(standTarget)){
            noProgressTicks = 0;

            //Within reach and still in the lava: the swim has done what it can. A shore the account
            //cannot get onto in this long is not a shore -- the rung is given up and the building one
            //comes next, with a block at the surface to climb from. Building has a clock of its own.
            if(plan == Plan.SHORE && inLava() && ++atTargetTicks > NO_PROGRESS_SECONDS * 20){
                atTargetTicks = 0;
                giveUp("at the shore for " + NO_PROGRESS_SECONDS + "s and still in the lava -- too high to swim onto");
            }

            return;
        }

        atTargetTicks = 0;

        double distance = mc.player.getEntityPos().distanceTo(at);

        if(distance < bestDistance - PROGRESS_STEP){
            bestDistance = distance;
            noProgressTicks = 0;
            return;
        }

        if(++noProgressTicks > NO_PROGRESS_SECONDS * 20) giveUp("no nearer to it in " + NO_PROGRESS_SECONDS + "s");
    }

    private void forgetProgress(){
        bestDistance = Double.MAX_VALUE;
        noProgressTicks = 0;
        atTargetTicks = 0;
    }

    //ticks spent within reach of the shore and still in the lava -- see trackProgress()
    private int atTargetTicks;

    //what the swim is aiming at: a position to take off from, or the top of the block to stand on
    private Vec3d currentTargetPoint(){
        if(plan == Plan.LIFTOFF) return takeoffTarget == null ? null : Vec3d.ofCenter(takeoffTarget);

        return standTarget == null ? null : Vec3d.ofCenter(standTarget).add(0, 0.5, 0);
    }

    private void makeFor(BlockPos spot){
        standTarget = spot;
        buildTarget = null;
        buildAimTicks = 0;
        placeFails = 0;
        forgetProgress();

        debug("Making for the block at " + spot.getX() + " " + spot.getY() + " " + spot.getZ()
            + (isOpen(spot) ? ", which is in the open." : plan == Plan.BUILD ? ", building out at it." : ", digging into it."));
    }

    private boolean arrived(BlockPos pos, double distance){
        return Math.hypot(pos.getX() + 0.5 - mc.player.getX(), pos.getZ() + 0.5 - mc.player.getZ()) <= distance;
    }

    /**
     * One tick of swimming: aim at whatever is being made for (or at what is in the way of getting
     * there), hold forward for as long as there is still somewhere to swim to, and hold jump -- in
     * lava a held jump is what keeps the player at the surface and what steps it up onto the block
     * at the end.
     *
     * Breaking and placing are what the last two rungs do once the account is at the ledge, and
     * neither of them is a thing to do while swimming at one: both take the aim and the keys off
     * this for as long as they last. Which of them happens is the rung, not the situation -- a swim
     * to a shore breaks nothing whatever is in its way, because a shore that has to be dug into is
     * not a shore and the digging rung is where that belongs.
     *
     * With nowhere picked yet the account keeps the heading it has; it is still rising while it
     * does, and the search runs again a second later with more of the world in reach.
     */
    private void swim(){
        //the apple is what makes the lava something to ignore, but with fire resistance on for a
        //while yet the next one can wait: AutoGap ate one after another to keep the absorption up,
        //and the block and the pickaxe never got the hand -- ninety seconds at the ledge, then the
        //account was handed back still in the lake
        holdAutoGap((plan == Plan.BUILD || plan == Plan.DIG) && fireResistanceFor(EAT_FIRST_TICKS));

        //the pickaxe or the block below would take the hand off the apple, and the apple is what
        //makes the lava something to ignore: what is in the way keeps until the bite is over
        if(plan == Plan.DIG && DIG_THROUGH && !eating()) chooseDigTarget();
        else digTarget = null;

        if(digTarget != null){
            dig();
            return;
        }

        if(plan == Plan.BUILD && !eating() && build()) return;

        Vec3d at = currentTargetPoint();

        if(at != null) aimAt(at);
        else aimHeld = false;

        setPressed(mc.options.attackKey, false);
        breakingByHand = false;

        //Jump on the way there: it is how swimming up in lava is done, and how the account gets
        //its feet onto a block at the surface at the end of it. What it must not do is happen while
        //something is being broken -- see dig().
        //
        //Forward only while there is still somewhere to swim to. On top of the block there is
        //nothing left to swim at, and holding forward there drove the account across it and out
        //the far side, over and over, turning round every time it crossed the middle.
        //...except in the lava. The step out of a fluid onto a block at its surface is a boost the
        //game gives for pushing against the block, and with forward let go at the block's edge the
        //account floated beside it, eyes at the surface, for as long as the guard allowed. Out of
        //the lava -- on the block -- forward goes, as above.
        setPressed(mc.options.forwardKey, !aimHeld || inLava());
        setPressed(mc.options.jumpKey, true);
    }

    /**
     * Keeps the block being broken until it is broken. Picking one every tick was picking a
     * different one every tick: the block in front of the head is whatever the head is next to, so
     * a jump out of the lava or a drift over a block boundary moved the target, and the server got
     * a fresh start-breaking for a new block before the last one had come apart.
     *
     * The one being broken is given up only when it is gone, when the account has drifted out of
     * reach of it, or when it has been at it long enough that something is clearly wrong.
     */
    private void chooseDigTarget(){
        if(digTarget != null){
            if(isDiggable(digTarget) && inDigReach(digTarget) && ++digTicks < DIG_TIMEOUT_TICKS) return;

            if(digTicks >= DIG_TIMEOUT_TICKS){
                debug("Nothing doing on the block at " + digTarget.getX() + " " + digTarget.getY() + " " + digTarget.getZ() + " -- looking for another way.");
            }

            digTarget = null;
        }

        BlockPos next = obstruction();
        if(next == null) return;

        digTarget = next;
        digTicks = 0;
        aimForDig(next);
    }

    /**
     * One tick of breaking the block it is on. The aim was worked out when the block was picked and
     * is only repeated here: aiming afresh every tick is what made the account swing about, since
     * from right up against a block the direction to its middle turns right round as soon as the
     * account drifts past it, and a server watching that does not hand back a broken block.
     *
     * The attack key is what actually breaks it, and sending the breaking packets by hand is what
     * did not. MinecraftClient.tick calls handleBlockBreaking(attackKey.isPressed() && ...) every
     * tick, and with the key up that is handleBlockBreaking(false), which aborts the break and
     * throws away whatever progress had been made -- so a block broken by packets alone was
     * unbroken again a tick later, every tick, while a hand on the mouse finished it in seconds.
     *
     * Held, vanilla breaks whatever the account is looking at. The aim above is set in
     * TickEvent.Pre, and tick() works the crosshair out (updateCrosshairTarget) before it reads
     * the key (handleInputEvents), so the crosshair is already on the right block in this same
     * tick -- with no window drawn as much as with one, since both run whether or not a frame does.
     */
    private void dig(){
        mc.player.setYaw(digYaw);
        mc.player.setPitch(digPitch);

        holdPickaxe();

        //What the crosshair finds is the block being made for, or something between the account and
        //it -- which is in the way just as much, so breaking that is no loss. Anything else, a mob
        //wandering into the line included, leaves the key alone rather than swinging at it.
        boolean worthBreaking = mc.crosshairTarget instanceof BlockHitResult hit
            && hit.getType() == HitResult.Type.BLOCK
            && (hit.getBlockPos().equals(digTarget) || isDiggable(hit.getBlockPos()));

        setPressed(mc.options.attackKey, worthBreaking);
        breakingByHand = worthBreaking;

        //Still, while it breaks. Forward holds the account against the face it is breaking, which
        //is where it has to be to break it; over its head there is no face to lean on, and forward
        //would only carry it out from under the block.
        //
        //Jump only to keep its head above the lava. Held here it lifts the account out mid-swing,
        //which puts its head in another block -- and the block in front of a head that has moved is
        //a different block, which is how a hole at a ledge never got finished.
        boolean upwards = digTarget.getY() > mc.player.getBlockY();

        setPressed(mc.options.forwardKey, !upwards);
        setPressed(mc.options.jumpKey, submerged());
    }

    /**
     * The aim for a block, worked out once and then held. Straight up or straight down there is no
     * direction to speak of -- the horizontal distance is nearly nothing and the yaw it works out
     * to is noise -- so the yaw is left where it is and only the pitch is set.
     */
    private void aimForDig(BlockPos pos){
        Vec3d at = Vec3d.ofCenter(pos);

        double dx = at.x - mc.player.getX();
        double dz = at.z - mc.player.getZ();

        digYaw = Math.hypot(dx, dz) < AIM_HOLD_DISTANCE ? mc.player.getYaw() : (float) Rotations.getYaw(at);
        digPitch = (float) Rotations.getPitch(at);
    }

    //the head is under the lava, which is the only time swimming up is what is wanted
    private boolean submerged(){
        return isLava(BlockPos.ofFloored(mc.player.getX(), mc.player.getEyeY(), mc.player.getZ()));
    }

    /**
     * What is in the way, or null when nothing is: the block in front of the player's head, then
     * the one over it. Never the block it is standing on or the one it is making for, and never
     * one with lava over it -- breaking that only lets the rest of the lake in, which is the same
     * rule baritone follows and the reason it will not dig out from under a lake at all.
     */
    private BlockPos obstruction(){
        BlockPos head = BlockPos.ofFloored(mc.player.getX(), mc.player.getEyeY(), mc.player.getZ());

        //The standing space first, once the block is near enough to break into: both blocks over it,
        //because one of them is a ledge with rock at head height -- somewhere to bob at the edge of
        //rather than to stand, which is where an escape that had got all the way there kept stopping.
        //Two is also as far as this ever digs upwards: standing is all it has to leave behind.
        if(standTarget != null && inDigReach(standTarget)){
            if(isDiggable(standTarget.up())) return standTarget.up();
            if(isDiggable(standTarget.up(2))) return standTarget.up(2);
        }

        Vec3d towards = standTarget != null
            ? Vec3d.ofCenter(standTarget)
            : mc.player.getEntityPos().add(Vec3d.fromPolar(0, mc.player.getYaw()));

        double dx = towards.x - mc.player.getX();
        double dz = towards.z - mc.player.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);

        if(length > 1e-4){
            double x = mc.player.getX() + dx / length;
            double z = mc.player.getZ() + dz / length;

            //Head height first. A hole at head height is one the account can swim into, where one
            //opened at its feet first would leave it in a slot with the rock still in its face.
            BlockPos ahead = BlockPos.ofFloored(x, mc.player.getEyeY(), z);
            if(!ahead.equals(head) && isDiggable(ahead)) return ahead;

            //Then what the feet have to pass through to follow. Not the block underneath the
            //account -- isDiggable leaves that alone -- and not the one it is making for either,
            //which is the floor of the pocket and the only reason any of this is being dug.
            BlockPos aheadFeet = BlockPos.ofFloored(x, mc.player.getY(), z);
            if(!aheadFeet.equals(mc.player.getBlockPos()) && isDiggable(aheadFeet)) return aheadFeet;
        }

        //Nothing in the way of going forwards. What is over the head only counts when the way out
        //is upwards -- with nowhere picked yet it always is, since rising is what brings the rest
        //of the world into sight; a spot at this height or lower is swum at, and digging a ceiling
        //away for it would only cost time.
        boolean upwards = standTarget == null || standTarget.getY() + 1 > mc.player.getY();
        BlockPos above = head.up();

        if(upwards && isDiggable(above)) return above;

        return null;
    }

    //near enough to break: the block's middle, from the eyes, inside the reach the server allows
    private boolean inDigReach(BlockPos pos){
        return mc.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos)) <= DIG_REACH * DIG_REACH;
    }

    private boolean isDiggable(BlockPos pos){
        if(standTarget != null && pos.equals(standTarget)) return false;
        if(pos.equals(mc.player.getBlockPos().down())) return false;

        BlockState state = mc.world.getBlockState(pos);
        if(state.isAir() || !state.getFluidState().isEmpty()) return false;
        if(state.getCollisionShape(mc.world, pos).isEmpty()) return false;
        if(isLava(pos.up())) return false;

        return BlockUtils.canBreak(pos, state);
    }

    //a pickaxe in hand is the difference between seconds and half a minute on the block in the way
    private void holdPickaxe(){
        FindItemResult pickaxe = InvUtils.findInHotbar(Items.NETHERITE_PICKAXE, Items.DIAMOND_PICKAXE, Items.IRON_PICKAXE);
        if(!pickaxe.found() || pickaxe.isOffhand()) return;
        if(pickaxe.slot() == mc.player.getInventory().getSelectedSlot()) return;

        InvUtils.swap(pickaxe.slot(), false);
    }

    //--- building out ---------------------------------------------------------------------------

    /**
     * One tick of building out of the lake, and whether it has taken the account for this tick.
     *
     * A block at the height of the lava's top, placed against the face of the ledge, is somewhere to
     * stand level with the surface instead of under it -- the whole escape, out of the bag, in one
     * click. It beats digging on every count: one block instead of two, a second instead of half a
     * minute, and nothing opened that the lake can run into.
     *
     * The click goes out a tick after the aim is set, because the look that goes with it leaves in
     * the tick after the one it is set in -- a click sent in the same tick as the aim is a click at
     * wherever the account was looking before. Then the block is waited for rather than assumed:
     * placed is what the world says, not what was clicked at.
     */
    private boolean build(){
        if(placeCooldown > 0) placeCooldown--;

        if(buildTarget != null){
            //there it is: from here on it is a block to stand on like any other, and the swim below
            //steps up onto it
            if(!mc.world.getBlockState(buildTarget).isReplaceable()){
                BlockPos placed = buildTarget;

                buildTarget = null;
                buildAimTicks = 0;
                makeFor(placed);

                return false;
            }

            //still nothing there: hold still while the server catches up, then try again
            if(placeCooldown > 0){
                holdForPlacing();
                return true;
            }

            //the click went out and no block came back, which is the server refusing it
            buildTarget = null;
            placeFails++;
        }

        //Refused often enough to stop asking. Something about the face, the reach or the server is
        //not going to change by clicking at it again, and the pickaxe is still an answer.
        if(placeFails > MAX_PLACE_FAILS){
            giveUp("the block will not go down after " + placeFails + " goes");
            return false;
        }

        //Only at the ledge. The face to click at is the ledge itself: out in the lake every
        //neighbour of every position is lava, and nothing can be placed against lava.
        if(standTarget == null || !inDigReach(standTarget)) return false;

        //Somewhere to stand already -- the block just placed, or a ledge that wanted nothing doing
        //to it. Putting a second one down beside it is not a way out, it is a way of standing in
        //lava holding a block: what is left to do is climb onto the one that is there.
        if(isOpen(standTarget)) return false;

        BlockPos spot = buildSpot();

        if(spot == null){
            giveUp("nothing placeable beside the ledge");
            return false;
        }

        FindItemResult block = findBuildBlock();

        if(!block.found()){
            giveUp("nothing left in the bag to build with");
            return false;
        }

        if(!block.isHotbar() && !block.isOffhand()){
            InvUtils.move().from(block.slot()).toHotbar(BUILD_HOTBAR_SLOT);
            return true; //in the hotbar from the next tick on
        }

        Vec3d hit = Vec3d.ofCenter(spot);

        mc.player.setYaw((float) Rotations.getYaw(hit));
        mc.player.setPitch((float) Rotations.getPitch(hit));

        holdForPlacing();

        if(++buildAimTicks < PLACE_AIM_TICKS) return true;

        buildAimTicks = 0;

        //rotate off: the aim above is this module's, set every tick it matters, and Meteor's rotation
        //manager turning the account somewhere else on top of that is the spin that breaks both
        if(BlockUtils.place(spot, block, false, 0, true, true)){
            buildTarget = spot;
            placeCooldown = PLACE_COOLDOWN_TICKS;

            debug("Placing a block at " + spot.getX() + " " + spot.getY() + " " + spot.getZ() + " to stand on.");
        } else {
            placeFails++;
        }

        return true;
    }

    //Still, while it places. Drifting is what moves the spot out from under the click, and a held
    //jump lifts the account over the block it is trying to put down -- so jump only while the head
    //is actually under the lava.
    private void holdForPlacing(){
        breakingByHand = false;

        setPressed(mc.options.attackKey, false);
        setPressed(mc.options.forwardKey, false);
        setPressed(mc.options.jumpKey, submerged());
    }

    /**
     * Where the block goes: a position at the height of the lava's top, next to the account, with a
     * solid face to click at, two blocks of air over it to stand in, and no lava around that space.
     * Nearest to the ledge first, so the block goes down on the side the account is leaving by and
     * the step after it is onto rock.
     *
     * Its own column is not a candidate: a block cannot be placed inside the player standing in it,
     * which is what canPlace() would say about it anyway.
     */
    private BlockPos buildSpot(){
        BlockPos from = new BlockPos(mc.player.getBlockX(), lavaSurfaceY(), mc.player.getBlockZ());

        List<BlockPos> candidates = new ArrayList<>();

        for(int dx = -1; dx <= 1; dx++){
            for(int dz = -1; dz <= 1; dz++){
                if(dx == 0 && dz == 0) continue;

                candidates.add(from.add(dx, 0, dz));
            }
        }

        BlockPos ledge = standTarget;
        candidates.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(ledge)));

        for(BlockPos pos : candidates){
            if(!inDigReach(pos)) continue;
            //room to stand on it, and no lava that would run into that room -- the same objection
            //that rules out digging a pocket beside a lavafall
            if(!isAirLike(pos.up()) || !isAirLike(pos.up(2))) continue;
            if(lavaAroundStandingSpace(pos)) continue;
            //replaceable, nothing standing in it, and something solid next to it to click at
            if(!BlockUtils.canPlace(pos)) continue;
            if(BlockUtils.getPlaceSide(pos) == null) continue;

            return pos;
        }

        return null;
    }

    //the hotbar first, so the usual case costs no inventory move at all
    private FindItemResult findBuildBlock(){
        FindItemResult hotbar = InvUtils.findInHotbar(this::isBuildingBlock);

        return hotbar.found() ? hotbar : InvUtils.find(this::isBuildingBlock);
    }

    /**
     * Whether a stack is something to stand on at the surface of a lake. A full block, because half
     * of one there is a step down into the lava, and none of the ones that do not stay where they
     * are put: sand and gravel fall into the lake and take the way out with them, ice melts beside
     * lava, anything burnable catches from it, TNT goes off, and standing on magma is standing on
     * something that burns the account anyway.
     */
    private boolean isBuildingBlock(ItemStack stack){
        if(stack.isEmpty() || !(stack.getItem() instanceof BlockItem item)) return false;

        Block block = item.getBlock();

        if(block instanceof FallingBlock) return false;
        if(block == Blocks.TNT || block == Blocks.MAGMA_BLOCK || block == Blocks.SOUL_SAND) return false;
        if(block == Blocks.ICE || block == Blocks.PACKED_ICE || block == Blocks.BLUE_ICE || block == Blocks.FROSTED_ICE) return false;

        BlockState state = block.getDefaultState();
        if(state.isBurnable()) return false;

        return Block.isShapeFullCube(state.getCollisionShape(mc.world, mc.player.getBlockPos()));
    }

    /**
     * The nearest block at the height of the lava's surface that has no lava around it: the shore
     * of the lake, an island in it, the lip of the hole the account fell down, or -- most often --
     * a block of the wall two deep, which is a pocket once the two over it are dug out. Straight
     * out of the world's blocks; nothing here asks baritone, which is the whole point of the
     * module.
     *
     * openOnly asks for the two blocks over it to be open as well, which is the whole difference
     * between a shore and a ledge: somewhere to climb out at, against somewhere to make a standing
     * space at. It is what the shore rung looks for and the only reason that rung can afford to
     * reach six chunks -- as the first question asked of each block it throws out all but a handful
     * of them for two reads apiece.
     *
     * Ring by ring outwards, stopping at the first ring with anything in it, so a shore ten blocks
     * off costs ten rings rather than the whole radius -- and MAX_SPOT_COLUMNS caps what one search
     * may read however far the radius is set.
     *
     * Nothing under the lake can come back from this however close it is: the lake is over it, and
     * that is the first thing each candidate is asked.
     */
    private BlockPos findSpot(int radius, boolean openOnly){
        int surfaceY = lavaSurfaceY();
        int band = SURFACE_BAND;

        int bottom = Math.max(mc.world.getBottomY(), surfaceY - band);
        //One block over the surface is as far up as the account can climb out of lava, so a ledge
        //any higher than that is not somewhere it could get to by swimming at it.
        //A shore is a block the account can swim onto: its top face at the lava's surface, where the
        //held jump bobs the feet up onto it. One higher is a ledge: the swim brought the account to
        //the foot of one and held it there, jumping at it, for as long as the guard allowed -- in
        //lava a jump lifts nothing. Ledges are for the building rung, which puts a block at the
        //surface beside them first and climbs from that.
        int top = Math.min(mc.world.getTopYInclusive() - 2, openOnly ? surfaceY : surfaceY + 1);

        BlockPos playerPos = mc.player.getBlockPos();
        int columns = 0;

        for(int ring = 0; ring <= radius; ring++){
            BlockPos best = null;
            double bestSpotDistance = Double.MAX_VALUE;

            for(int dx = -ring; dx <= ring; dx++){
                for(int dz = -ring; dz <= ring; dz++){
                    //the perimeter only: everything inside it was read by an earlier ring
                    if(ring > 0 && Math.abs(dx) != ring && Math.abs(dz) != ring) continue;

                    //Out of budget. Whatever this ring has found is better than carrying on: the
                    //escape is spending ticks it does not have, and the search runs again in a second
                    //from wherever the account has drifted to by then.
                    if(++columns > MAX_SPOT_COLUMNS) return best;

                    int x = playerPos.getX() + dx;
                    int z = playerPos.getZ() + dz;

                    //an unloaded chunk reads as air, and a block that isn't there is no way out
                    if(!mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;

                    for(int y = bottom; y <= top; y++){
                        BlockPos candidate = new BlockPos(x, y, z);

                        //first, when it is asked for at all: two reads, and it throws out all but a
                        //handful of the hundred and fifty thousand blocks a six-chunk sweep reads
                        if(openOnly && !isOpen(candidate)) continue;
                        if(!isSpot(candidate)) continue;
                        if(writtenOff.contains(candidate)) continue;

                        double distance = candidate.getSquaredDistance(mc.player.getEntityPos());

                        if(distance < bestSpotDistance){
                            bestSpotDistance = distance;
                            best = candidate;
                        }
                    }
                }
            }

            if(best != null) return best;
        }

        return null;
    }

    /**
     * A position at the surface with a line to open air, or null when there is none: somewhere to
     * swim to and take off from, for a lake with a roof over the part of it the account is in and
     * open sky over the rest.
     *
     * The pockets the sweep found are asked from a grid of positions along the surface, nearest
     * first, and the first position with a line to any of them is the answer. Two things are asked
     * of each: that the line from here to it is clear of rock, since a spot on the far side of the
     * lake's wall is not somewhere it can swim to, and that the line from there to a pocket is --
     * from the eyes of a player floating there, which is a guess at where its head will be and the
     * reason arriving and finding nothing to fly at is a thing that happens at all.
     */
    private BlockPos findTakeoffSpot(){
        List<Vec3d> pockets = sweepForAir();
        if(pockets.isEmpty()) return null;

        if(pockets.size() > TAKEOFF_POCKETS) pockets = pockets.subList(0, TAKEOFF_POCKETS);

        int surfaceY = lavaSurfaceY();
        int radius = AIR_SEARCH_RADIUS;
        double maxSquared = (double) MAX_FLY_DISTANCE * MAX_FLY_DISTANCE;

        List<BlockPos> positions = new ArrayList<>();

        for(int dx = -radius; dx <= radius; dx += TAKEOFF_STEP){
            for(int dz = -radius; dz <= radius; dz += TAKEOFF_STEP){
                int x = mc.player.getBlockX() + dx;
                int z = mc.player.getBlockZ() + dz;

                if(!mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;

                BlockPos pos = new BlockPos(x, surfaceY, z);

                //nothing to swim to right where the account already is: findFlyTarget() has just
                //said there is nothing to fly at from here
                if(arrived(pos, TAKEOFF_ARRIVED)) continue;
                if(!swimmable(pos)) continue;
                if(writtenOff.contains(pos)) continue;

                positions.add(pos);
            }
        }

        positions.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(mc.player.getEntityPos())));

        int casts = 0;

        for(BlockPos pos : positions){
            if(++casts > MAX_TAKEOFF_CASTS) return null;

            //the eyes of a player floating at the surface there
            Vec3d eye = new Vec3d(pos.getX() + 0.5, pos.getY() + 1.62, pos.getZ() + 0.5);

            if(!canSwimTo(eye)) continue;

            for(Vec3d pocket : pockets){
                if(eye.squaredDistanceTo(pocket) > maxSquared) continue;
                if(++casts > MAX_TAKEOFF_CASTS) return null;
                if(!canFlyTo(eye, pocket)) continue;

                takeoffPocket = pocket;

                return pos;
            }
        }

        return null;
    }

    /**
     * Somewhere the account could float at the surface: lava or air at the top of the lake with air
     * over it. Rock is not somewhere to swim to, and neither is a pocket of lava with a ceiling on
     * it -- there is no surfacing inside one, and no opening an elytra either.
     */
    private boolean swimmable(BlockPos pos){
        return (isLava(pos) || isAirLike(pos)) && isAirLike(pos.up());
    }

    //Whether the way there is clear of rock. The lava is not in the way of a swim any more than it
    //is of a flight -- the apple is what makes that true of both -- so the same fluid handling.
    private boolean canSwimTo(Vec3d point){
        HitResult result = mc.world.raycast(new RaycastContext(mc.player.getEyePos(), point, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));

        return result.getType() == HitResult.Type.MISS;
    }

    /**
     * Whether a block is worth making for: something solid with no lava anywhere around it or the
     * space over it. Room to stand is not asked for -- rock over it is two blocks of digging, and
     * the wall of the lake is where most of these are. Lava around it is the thing that cannot be
     * dug away: open a pocket beside a lavafall and it fills in as fast as the pickaxe empties it.
     */
    private boolean isSpot(BlockPos pos){
        BlockState state = mc.world.getBlockState(pos);
        if(state.isAir() || !state.getFluidState().isEmpty()) return false;
        if(state.getCollisionShape(mc.world, pos).isEmpty()) return false;

        //cheap, and it throws out nearly everything the search walks past: under a lake every
        //block has the lake over it, and standing there would be standing in it
        if(isLava(pos.up()) || isLava(pos.up(2))) return false;

        return !lavaAroundStandingSpace(pos);
    }

    /**
     * Whether there is lava around the space over the block: the two it would be standing in, plus
     * lava-free-radius around them. Deliberately not around the block itself -- lava beside the
     * floor is the lake it just climbed out of, sitting at its own level and going nowhere, while
     * lava beside the space above runs into it as fast as a pickaxe can empty it. That is also
     * what tells the shore of a lake (lava below, air beside) from a lavafall coming down past its
     * edge (lava beside, at head height), which is the one this has to refuse.
     */
    private boolean lavaAroundStandingSpace(BlockPos pos){
        int radius = LAVA_FREE_RADIUS;

        for(int dx = -radius; dx <= radius; dx++){
            for(int dz = -radius; dz <= radius; dz++){
                for(int dy = 1; dy <= 2 + radius; dy++){
                    if(isLava(pos.add(dx, dy, dz))) return true;
                }
            }
        }

        return false;
    }

    //whether a spot is one to walk onto or one to dig into -- for the log line, nothing else
    private boolean isOpen(BlockPos pos){
        return isAirLike(pos.up()) && isAirLike(pos.up(2));
    }

    private boolean isAirLike(BlockPos pos){
        Block block = mc.world.getBlockState(pos).getBlock();
        return block == Blocks.AIR || block == Blocks.CAVE_AIR;
    }

    //--- baritone, keys, aim --------------------------------------------------------------------

    /**
     * Copies the path baritone is walking, from the node it is on. The copy is what the line check
     * is made against for the rest of the escape: baritone is cancelled the whole way out, so by
     * the time the account surfaces there is no live path left to look at. A flight has no path and
     * leaves the last copy alone, which is the right answer -- where it was flying is still where
     * the way out runs.
     */
    private void snapshotPath(){
        //from the node baritone is on, at most path-look-ahead of them; empty with no path
        List<BlockPos> positions = Pathing.pathAhead(PATH_LOOK_AHEAD);

        List<Vec3d> points = new ArrayList<>(positions.size());

        for(BlockPos node : positions){
            //a node is somewhere to stand: aim at the head of a player standing there
            points.add(new Vec3d(node.getX() + 0.5, node.getY() + 1.0, node.getZ() + 0.5));
        }

        if(!points.isEmpty()) pathPoints = points;
    }

    /**
     * Aims at a point, and stops aiming once there is nothing left to aim at: over the point itself
     * the way to it is whichever way the account last drifted and turns right round as it crosses
     * it, so inside AIM_HOLD_DISTANCE the yaw is left exactly where it is until the account has
     * drifted back out past AIM_RESUME_DISTANCE. The pitch is set either way -- straight down at
     * its own feet is a perfectly good pitch and does not flap.
     */
    private void aimAt(Vec3d point){
        if(point == null) return;

        double horizontal = Math.hypot(point.x - mc.player.getX(), point.z - mc.player.getZ());
        aimHeld = aimHeld ? horizontal <= AIM_RESUME_DISTANCE : horizontal < AIM_HOLD_DISTANCE;

        if(!aimHeld) mc.player.setYaw((float) Rotations.getYaw(point));
        mc.player.setPitch((float) Rotations.getPitch(point));
    }

    private void releaseKeys(){
        breakingByHand = false;

        setPressed(mc.options.forwardKey, false);
        setPressed(mc.options.backKey, false);
        setPressed(mc.options.leftKey, false);
        setPressed(mc.options.rightKey, false);
        setPressed(mc.options.jumpKey, false);
        setPressed(mc.options.sneakKey, false);
        setPressed(mc.options.attackKey, false);
    }

    //both halves: the binding for the client's own movement code, the input state for everything
    //that reads the key rather than the binding
    private void setPressed(KeyBinding key, boolean pressed){
        key.setPressed(pressed);
        Input.setKeyState(key, pressed);
    }

    private String format(Vec3d point){
        return Math.round(point.x) + " " + Math.round(point.y) + " " + Math.round(point.z);
    }

    //the rungs as they read in a line of log: the enum's own names say nothing to anyone reading it
    private String name(Plan of){
        return switch(of){
            case LIFTOFF -> "Swimming to a take-off spot";
            case SHORE -> "Swimming to the shore";
            case BUILD -> "Building out";
            case DIG -> "That ledge";
        };
    }

    //The log file is where this is read with no window, so everything worth saying goes there --
    //and to chat through chatSource's ChatLog when one is set: findings and hand-backs as
    //important, the routine steps as debug.
    private static ChatLog chat(){
        Supplier<ChatLog> source = chatSource;
        return source == null ? null : source.get();
    }

    private void important(String message){
        HighwayScanAddon.LOG.info("LavaEscape: {}", message);
        ChatLog chat = chat();
        if(chat != null) chat.important("[LavaEscape] " + message);
    }

    private void debug(String message){
        HighwayScanAddon.LOG.info("LavaEscape: {}", message);
        ChatLog chat = chat();
        if(chat != null) chat.debug("[LavaEscape] " + message);
    }
}
