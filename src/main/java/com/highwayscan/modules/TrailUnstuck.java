package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.utils.ChatLog;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * The trail follower's stuck handling: the old stash hunt's, ported whole. TrailFollower drives it
 * from its tick and its takeoff; everything it keeps between ticks is here.
 *
 * The pieces, in the order the follower's tick meets them:
 *  - the wall turn: a glide that has hit a wall (the damage taken) glides on at the furthest pocket of
 *    open air it has a clear line to; the sixth hit in ten seconds in the nether lands it instead, and once it is
 *    on the ground (and out of any lava) it walks wall-walk-distance towards the goal;
 *  - the hardstuck logoff: too little ground covered in a five or ten minute window logs off;
 *  - the gap crawl: an account lying in a crack too low to stand up in crawls towards the most room;
 *  - the segment-failure watch: Baritone failing to plan the flight for long enough walks the account
 *    towards the goal to ask again from somewhere else;
 *  - the walk's own bookkeeping, and the three digs, which own the account while they last;
 *  - the stuck check itself, once every stuck-interval ticks: a soft stuck, then a hard stuck that
 *    sends the account somewhere else in the air, digs down, digs onto Baritone's line or walks to a
 *    spot with room to take off from;
 *  - the takeoff's refusals: no room overhead, inside an enclosure, Baritone's line out of sight, or
 *    walled in all round -- each answered by the thing that might make the takeoff possible.
 */
final class TrailUnstuck {
    private final TrailFollower f;
    private final ChatLog chat;

    TrailUnstuck(TrailFollower follower, ChatLog chat) {
        this.f = follower;
        this.chat = chat;
    }

    private static boolean inNether() {
        return PlayerUtils.getDimension() == Dimension.Nether;
    }

    private int tick() {
        return f.tickCounter;
    }

    /** Back to the start: run on activation, deactivation and a world change. */
    void reset() {
        lastMidairStuckAt = null;
        lastMidairStuckTick = Integer.MIN_VALUE / 2;
        walkOnceLanded = false;
        stuckTimer = 0;
        stuckStack = 1;
        prevPos = null;
        longStuckCounter = 0;
        longStuckLastPos = null;

        walking = false;
        startWalkingNextTick = false;
        walkTowardsOwnGoal = false;
        unstuckTakeoffSpot = null;
        ceilingWalkExtensions = 0;
        walkStartedAt = null;
        walkStartedTick = -1000;
        failedWalkSpots.clear();
        statusBeforeStuckWalk = null;

        lineSightTick = -1;
        digToPathFrom = null;
        takeoffLineAttempts = 0;
        roomWalkAskedAt = -1000;
        standstillCancelledAt = -1000;

        ledgeStepTicks = 0;
        ledgeSide = null;
        ledgeAskedAt = -1000;

        digToPathTicks = 0;
        digDownTicks = 0;
        digDownTargetY = Integer.MIN_VALUE;
        digDownFromY = Integer.MIN_VALUE;
        escapeDigTicks = 0;
        digTarget = null;
        digRoundStart = null;
        fruitlessDigRounds = 0;
        fruitlessDigAt = null;
        digRoundTicksUsed = 0;

        takeoffJumpTick = -1;
        takeoffJumpPos = null;
        flyingTicksSinceJump = 0;
        failedTakeoffs = 0;
        lastFailedTakeoffAt = null;
        failedTakeoffSpots.clear();
        leaveEnclosure();
        lastEnclosureAt = null;
        lastEnclosureTick = -100000;
        lastEscapeStepTick = -1000;

        forgetSegmentFailures();
        segmentFailLastTick = -1000;

        gapStuckTicks = 0;
        gapEscapeTicks = 0;

        pendingHurtType = null;
        wallTurnTicksLeft = 0;
        wingsShutTicksLeft = 0;
        reequipElytraInTicks = -1;
        lastWallHitTick = -1000;
        wallHits.clear();
        wallWalkPending = false;
        wallWalkTarget = null;

        refusedReason = null;
        refusedFrom = null;

        samples.clear();
        guardTicks = 0;
    }

    /** The module going off: keys up, the dig's tool and a parked elytra put back, then the start. */
    void deactivate() {
        if (mc.player != null) {
            TrailFollower.setPressed(mc.options.forwardKey, false);
            TrailFollower.setPressed(mc.options.jumpKey, false);
            digToolBack();
            putElytraBack();
        }
        reset();
    }

    /**
     * Whatever the stuck handling was doing is called off -- a regear has had the account, or the
     * world has changed under it -- and the stuck measures start again from here.
     */
    void abort() {
        if (walking) Pathing.cancel();
        walking = false;
        wallWalkTarget = null;
        startWalkingNextTick = false;
        unstuckTakeoffSpot = null;
        ceilingWalkExtensions = 0;
        digToPathTicks = 0;
        digDownTicks = 0;
        escapeDigTicks = 0;
        gapEscapeTicks = 0;
        endLedgeStep();
        if (mc.player != null) {
            TrailFollower.setPressed(mc.options.forwardKey, false);
            digToolBack();
        }
        restartStuckMeasures();
    }

    /**
     * The lava escape has the account: whatever the stuck handling had going is dropped, but neither
     * Baritone nor the keys nor the hotbar are touched -- they are the escape's now, and it may have
     * set them on this very tick.
     */
    void standAside() {
        //a wall walk the account fell into lava on is walked again once the escape is over
        if (walking && wallWalkTarget != null) wallWalkPending = true;
        wallWalkTarget = null;
        walking = false;
        startWalkingNextTick = false;
        unstuckTakeoffSpot = null;
        ceilingWalkExtensions = 0;
        digToPathTicks = 0;
        digDownTicks = 0;
        escapeDigTicks = 0;
        gapEscapeTicks = 0;
        ledgeStepTicks = 0;
        ledgeSide = null;
        restartStuckMeasures();
    }

    /** Whether the stuck handling has the account: a walk, a dig, a crawl or a step off a ledge. */
    boolean working() {
        return walking || startWalkingNextTick || anyDigRunning() || gapEscapeTicks > 0 || ledgeStepTicks > 0;
    }

    boolean walking() {
        return walking;
    }

    //--- the stuck check ------------------------------------------------------------------------------

    //a soft stuck is this many checks in a row without stuck-distance covered, a hard stuck this many
    private static final int SOFTSTUCK_THRESH = 2;
    private static final int HARDSTUCK_THRESH = 8;

    //ticks since the last check; checks in a row with less than stuck-distance covered since prevPos;
    //and the long check's count of checks and where it last measured from
    private int stuckTimer = 0;
    private int stuckStack = 1;
    private Vec3d prevPos = null;
    private int longStuckCounter = 0;
    private BlockPos longStuckLastPos = null;

    /** The stuck measures start again from where the account is. */
    void restartStuckMeasures() {
        stuckStack = 1;
        longStuckCounter = 0;
        if (mc.player != null) {
            prevPos = mc.player.getEntityPos();
            longStuckLastPos = mc.player.getBlockPos();
        }
    }

    /** The follower has given the checkout spot up: no walk towards it, and the measures start again. */
    void checkoutGivenUp() {
        startWalkingNextTick = false;
        restartStuckMeasures();
    }

    /**
     * Every tick past the digs: the check once every stuck-interval ticks, while the account should be
     * getting somewhere -- flying at a goal, or on a walk. Otherwise the measures are held at here.
     */
    void tickStuckWatch(boolean shouldMove) {
        if (!shouldMove && !walking) {
            stuckTimer = 0;
            stuckStack = 0;
            prevPos = mc.player.getEntityPos();
            return;
        }

        if (++stuckTimer > f.stuckInterval.get()) {
            stuckTimer = 0;
            checkStuck();
        }
    }

    private void checkStuck() {
        boolean longStuck = false;

        if (longStuckLastPos == null) longStuckLastPos = mc.player.getBlockPos();
        if (prevPos == null) prevPos = mc.player.getEntityPos();

        if (++longStuckCounter > f.longStuckInterval.get()) {
            longStuckCounter = 0;
            double covered = Math.hypot(longStuckLastPos.getX() - mc.player.getBlockX(), longStuckLastPos.getZ() - mc.player.getBlockZ());
            if (covered < f.longStuckDist.get()) {
                longStuck = true;
                chat.debug("[TrailFollower] long stuck: " + Math.round(covered) + " blocks in " + f.longStuckInterval.get() + " checks");
            }
            longStuckLastPos = mc.player.getBlockPos();
        }

        Vec3d here = mc.player.getEntityPos();
        double distance = Math.hypot(prevPos.x - here.x, prevPos.z - here.z);

        //a walk covers little ground and is the answer to being stuck, not more of it
        if (!walking && distance < f.stuckDist.get()) {
            stuckStack++;
        } else {
            prevPos = here;
            stuckStack = 0;
        }

        //Soft stuck: whatever the follower was doing is put down, and the next decision follows
        //afresh. Not over an area's checkout spots: a spot the account cannot get to is given up on
        //at the hard stuck below, which needs the status to still say so.
        if (stuckStack > SOFTSTUCK_THRESH && f.status != TrailFollower.Status.ExploreArea
            && TrailFollower.followsTrail(f.currentMode())) {
            f.status = TrailFollower.Status.Stuck;
        }

        if (!longStuck && stuckStack <= HARDSTUCK_THRESH) return;

        //stuck on the way to a spot worth checking out is an answer about the spot
        if (f.giveUpCheckoutSpot("stuck on the way")) return;

        //a walk under way is the answer to this, not a reason to start another
        if (walking) return;

        //in the air, where none of the ground measures means anything
        if (!mc.player.isOnGround() && midairStuckGoal()) return;

        //high up in the nether, where the way out is through the floor
        if (digDownToAirBelow()) return;

        //Baritone's own line, where there is one within reach: it knows the way out of here, and
        //what is wrong is that the account is not on it
        if (f.digToPathSeconds.get() > 0 && digToPathTicks <= 0 && digWorthTrying() && pathNodeToDigAt() != null) {
            startDigToPath();
            chat.important("[TrailFollower] stuck with Baritone's path in reach -- digging onto it");
            return;
        }

        chat.debug("[TrailFollower] hard stuck (" + (longStuck ? "long stuck" : stuckStack + " checks") + ") -- a stuck walk");
        startWalkingNextTick = true;
        rememberStatusBeforeStuckWalk();
        if (TrailFollower.followsTrail(f.currentMode())) f.status = TrailFollower.Status.Backtracking;
    }

    //where and when the last stuck-in-the-air goal was handed out, and how near and how soon another
    //one counts as the same spot again
    private BlockPos lastMidairStuckAt = null;
    private int lastMidairStuckTick = Integer.MIN_VALUE / 2;
    private static final double MIDAIR_REPEAT_BLOCKS = 96;
    private static final int MIDAIR_REPEAT_TICKS = 20 * 180;
    //landing for it: on the ground, the walk towards the goal is taken first, not the same takeoff
    private boolean walkOnceLanded = false;

    /**
     * Stuck in the air: somewhere else to be. Everything else is about ground, and an account
     * hovering, circling or caught under a ceiling has nothing under it to dig and nowhere to walk. So
     * midair-stuck-blocks along the travel direction, flown to as a backtrack.
     *
     * Not twice from the same spot in the nether. The goal along the travel direction from where the
     * account still is is the same goal again, and a flight Baritone could not plan there the first
     * time ("Failed to compute next segment", circling the end of what it did plan) it cannot plan the
     * second time either. The landing after a streak of those (checkSegmentFailures) never came: every
     * goal handed out here asks for the flight afresh, which quiets Baritone for longer than a streak
     * survives. So the second time the flight is called off and held off till the account has landed,
     * and the ground's stuck handling -- a walk to somewhere to take off from -- gets its turn.
     */
    private boolean midairStuckGoal() {
        BlockPos here = mc.player.getBlockPos();
        boolean again = lastMidairStuckAt != null && tick() - lastMidairStuckTick < MIDAIR_REPEAT_TICKS
            && Math.hypot(here.getX() - lastMidairStuckAt.getX(), here.getZ() - lastMidairStuckAt.getZ()) < MIDAIR_REPEAT_BLOCKS;

        if (again && inNether() && mc.player.isGliding()) {
            chat.important("[TrailFollower] stuck in the air at the same spot again -- landing to take off from the ground");
            Pathing.cancel();
            f.elytraHeldTillLanded = true;
            walkOnceLanded = true;
            lastMidairStuckAt = null;
            restartStuckMeasures();
            return true;
        }

        lastMidairStuckAt = here;
        lastMidairStuckTick = tick();

        ChunkPos away = alongTravelDir();

        chat.important("[TrailFollower] stuck in the air -- backtracking to " + away + ", "
            + f.midairStuckBlocks.get() + " blocks along the travel direction");

        f.sendToStuckGoal(away);
        Pathing.cancel();

        //the next check measures the flight, not the standstill before it
        restartStuckMeasures();
        return true;
    }

    private ChunkPos alongTravelDir() {
        int blocks = f.midairStuckBlocks.get();
        double x = mc.player.getX() + f.travelDirX() * blocks;
        double z = mc.player.getZ() + f.travelDirZ() * blocks;
        return new ChunkPos((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
    }

    //--- the stuck walk -----------------------------------------------------------------------------

    //a walk under way; one asked for, started on the follower's next tick past its decision; whether
    //that one is towards the flight's own goal rather than the closest trail goal; where it is heading
    //to take off from (null when it walks at the goal itself); and how often it has been given its
    //time again for want of sky
    private boolean walking = false;
    boolean startWalkingNextTick = false;
    private boolean walkTowardsOwnGoal = false;
    private BlockPos unstuckTakeoffSpot = null;
    private int ceilingWalkExtensions = 0;
    private static final int MAX_CEILING_WALK_EXTENSIONS = 5;

    //where and when the walk set off, how long and how far before "somewhere to take off from here"
    //is believed, and how long without that progress before it is given up as going nowhere
    private Vec3d walkStartedAt = null;
    private int walkStartedTick = -1000;
    private static final int WALK_MIN_TICKS = 40;
    private static final double WALK_MIN_PROGRESS = 4;
    private static final int WALK_STALL_TICKS = 40 * 20;
    private static final int WALK_SETTLE_TICKS = 20;
    private static final double AT_SPOT_DISTANCE = 1.5;

    //spots walks set off for and got nowhere towards; forgotten on the next flight
    private final List<BlockPos> failedWalkSpots = new ArrayList<>();
    private static final int MAX_FAILED_WALK_SPOTS = 16;
    private static final int WALKS_NOWHERE_UNDER_CEILING = 2;

    //the status a stuck walk interrupts, put back when it finds nothing to walk towards
    private TrailFollower.Status statusBeforeStuckWalk = null;

    private void rememberStatusBeforeStuckWalk() {
        if (f.status == TrailFollower.Status.Backtracking) return;
        statusBeforeStuckWalk = f.status == TrailFollower.Status.Stuck ? TrailFollower.Status.Following : f.status;
    }

    /** Off the ground, the flight off and the keys up: a walk, a dig or a crawl is about to have the account. */
    private void groundTheFlight() {
        f.stopFlying();
        TrailFollower.setPressed(mc.options.jumpKey, false);
    }

    /**
     * The walk the stuck check or a refused takeoff asked for. Towards the flight's own goal when the
     * request said so, which is left as it is; otherwise towards the closest trail goal, which becomes
     * the goal -- or the flight's goal where there is none. To a spot with room to fly from on the way
     * where there is one (walkToTakeoffSpot).
     */
    void startRequestedWalk() {
        rememberStatusBeforeStuckWalk();
        if (TrailFollower.followsTrail(f.currentMode())) f.status = TrailFollower.Status.Backtracking;

        startWalkingNextTick = false;
        walking = true;

        boolean ownGoal = walkTowardsOwnGoal;
        walkTowardsOwnGoal = false;

        ChunkPos towards = ownGoal ? f.goal : f.closeTrailGoal();

        if (!ownGoal && towards == null && f.goal != null) {
            towards = f.goal;
            ownGoal = true;
            chat.debug("[TrailFollower] no trail goal in close range -- walking towards the flight's goal " + f.goal);
        }

        if (!ownGoal && towards == null) {
            //nothing real to walk towards: stay put, and decide again as before
            walking = false;
            f.status = statusBeforeStuckWalk != null ? statusBeforeStuckWalk : TrailFollower.Status.Following;
            statusBeforeStuckWalk = null;
            f.intervalCounter = f.scanInterval.get();
            chat.debug("[TrailFollower] no trail goal to walk towards -- staying put, deciding as " + f.status);
            return;
        }

        if (!ownGoal) f.goal = towards;

        //the decisions are held off for the walk's length -- see the follower's scan gate
        f.intervalCounter = -f.unstuckWalkDuration.get();

        groundTheFlight();
        Pathing.cancel();

        walkToTakeoffSpot(towards, towards == null ? null : new Pathing.XZ(towards.getCenterX(), towards.getCenterZ()));
    }

    /** A stuck walk towards escapeTowards(): used by the enclosure escape and the segment-failure walk. */
    private void startWalkTowardsGoal() {
        ChunkPos towards = escapeTowards();

        walking = true;
        startWalkingNextTick = false;
        ceilingWalkExtensions = 0;
        f.intervalCounter = -f.unstuckWalkDuration.get();
        escapeWalkFrom = mc.player.getEntityPos();

        groundTheFlight();
        Pathing.cancel();

        walkToTakeoffSpot(towards, new Pathing.XZ(towards.getCenterX(), towards.getCenterZ()));
    }

    /**
     * Where a stuck walk goes: a block to stand on with room to fly from, the way the goal lies; with
     * none in reach the goal itself, which at least covers ground in the right direction.
     */
    private void walkToTakeoffSpot(ChunkPos towards, Pathing.Target fallback) {
        walkStartedAt = mc.player.getEntityPos();
        walkStartedTick = tick();

        unstuckTakeoffSpot = takeoffSpotTowards(towards);

        if (unstuckTakeoffSpot != null) {
            chat.important("[TrailFollower] stuck -- walking to " + unstuckTakeoffSpot.toShortString() + " to take off from");
            Pathing.pathTo(new Pathing.Block(unstuckTakeoffSpot));
            return;
        }

        if (fallback == null) {
            chat.important("[TrailFollower] stuck, with nothing to fly from within " + f.unstuckSpotChunks.get()
                + " chunks and nowhere to walk at -- staying put");
            walking = false;
            //the walk is over before it began: nothing to hold the decisions off for
            f.intervalCounter = f.scanInterval.get();
            return;
        }

        chat.important("[TrailFollower] stuck, with nothing to fly from within " + f.unstuckSpotChunks.get()
            + " chunks -- walking at " + (towards == null ? "the goal" : towards.toString()));
        Pathing.pathTo(fallback);
    }

    //how far apart the columns sampled in a chunk are, and the heights in a column; and what a block
    //of height costs a walk, in blocks of flat ground
    private static final int SPOT_COLUMN_STEP = 4;
    private static final int SPOT_HEIGHT_STEP = 2;
    private static final double VERTICAL_WALK_COST = 4;

    /**
     * A block to stand on with room over it, within unstuck-spot-chunks (Manhattan, loaded chunks
     * only) and inside unstuck-spot-cone round the goal's direction. The nearest by the walk it takes
     * that has open ground round it (openAround), a ceiling high enough to glide under (roomForGlide),
     * and is not near a takeoff or a walk that has failed already.
     */
    private BlockPos takeoffSpotTowards(ChunkPos towards) {
        int chunks = f.unstuckSpotChunks.get();
        int headroom = f.unstuckHeadroom.get();
        ChunkPos here = mc.player.getChunkPos();

        double cone = f.unstuckSpotCone.get() / 2.0;
        double towardsYaw = towards == null ? Double.NaN
            : -Math.toDegrees(Math.atan2(towards.getCenterX() - mc.player.getX(), towards.getCenterZ() - mc.player.getZ()));

        List<BlockPos> candidates = new ArrayList<>();

        for (int cx = -chunks; cx <= chunks; cx++) {
            for (int cz = -chunks; cz <= chunks; cz++) {
                if (Math.abs(cx) + Math.abs(cz) > chunks) continue;
                if (!mc.world.getChunkManager().isChunkLoaded(here.x + cx, here.z + cz)) continue;

                //the chunk underfoot is not off to one side of anything
                if (!Double.isNaN(towardsYaw) && (cx != 0 || cz != 0)) {
                    double chunkYaw = -Math.toDegrees(Math.atan2(cx * 16.0, cz * 16.0));
                    if (Math.abs(MathHelper.wrapDegrees(chunkYaw - towardsYaw)) > cone) continue;
                }

                BlockPos spot = takeoffSpotInChunk(new ChunkPos(here.x + cx, here.z + cz), headroom);
                if (spot != null) candidates.add(spot);
            }
        }

        candidates.sort(Comparator.comparingDouble(spot ->
            Math.hypot(spot.getX() + 0.5 - mc.player.getX(), spot.getZ() + 0.5 - mc.player.getZ())
                + VERTICAL_WALK_COST * Math.abs(spot.getY() + 0.5 - mc.player.getY())));

        for (BlockPos spot : candidates) {
            if (nearFailedTakeoff(spot)) continue;
            if (nearFailedWalk(spot)) continue;
            if (!openAround(new Vec3d(spot.getX() + 0.5, spot.getY() + EYE_HEIGHT, spot.getZ() + 0.5))) continue;
            if (!roomForGlide(spot)) continue;
            return spot;
        }

        return null;
    }

    /** The block in a chunk nearest the account's own height that can be stood on with room above, on a sampled grid. */
    private BlockPos takeoffSpotInChunk(ChunkPos chunk, int headroom) {
        int reference = mc.player.getBlockY();

        BlockPos best = null;
        int bestHeight = Integer.MAX_VALUE;

        for (int x = chunk.getStartX(); x <= chunk.getEndX(); x += SPOT_COLUMN_STEP) {
            for (int z = chunk.getStartZ(); z <= chunk.getEndZ(); z += SPOT_COLUMN_STEP) {
                for (int y = mc.world.getBottomY() + 1; y < mc.world.getTopYInclusive() + 1 - headroom; y += SPOT_HEIGHT_STEP) {
                    int fromReference = Math.abs(y - reference);
                    if (fromReference >= bestHeight) continue;

                    BlockPos pos = new BlockPos(x, y, z);
                    if (!standableWithRoom(pos, headroom)) continue;

                    bestHeight = fromReference;
                    best = pos;
                }
            }
        }

        return best;
    }

    /** Something solid underfoot, and headroom blocks of air -- not fluid -- over the 3x3 of columns the takeoff asks about. */
    private boolean standableWithRoom(BlockPos pos, int headroom) {
        if (!mc.world.getBlockState(pos.down()).isSolidBlock(mc.world, pos.down())) return false;

        for (int i = 0; i < headroom; i++) {
            for (int x = -TAKEOFF_WIDTH; x <= TAKEOFF_WIDTH; x++) {
                for (int z = -TAKEOFF_WIDTH; z <= TAKEOFF_WIDTH; z++) {
                    BlockPos p = pos.up(i).add(x, 0, z);
                    if (inTheWayOfFlying(p)) return false;
                    if (!mc.world.getFluidState(p).isEmpty()) return false;
                }
            }
        }

        return true;
    }

    private boolean nearFailedWalk(BlockPos spot) {
        for (BlockPos failed : failedWalkSpots) {
            if (Math.hypot(spot.getX() - failed.getX(), spot.getZ() - failed.getZ()) < TAKEOFF_FAIL_RADIUS
                && Math.abs(spot.getY() - failed.getY()) < TAKEOFF_FAIL_RADIUS) return true;
        }
        return false;
    }

    /**
     * Wherever a stuck walk ends other than by arriving: a walk that got nowhere has its spot
     * remembered, so the same spot is not walked at again. Walks that get nowhere from under a
     * ceiling in the nether declare the account enclosed, the walks counted as stalled already so
     * the next escape step is the dig.
     */
    private void noteWalkEnded(String why) {
        if (unstuckTakeoffSpot == null || walkStartedAt == null) return;

        double moved = mc.player.getEntityPos().distanceTo(walkStartedAt);
        double toSpot = Math.hypot(unstuckTakeoffSpot.getX() + 0.5 - mc.player.getX(), unstuckTakeoffSpot.getZ() + 0.5 - mc.player.getZ());
        boolean atHeight = Math.abs(unstuckTakeoffSpot.getY() - mc.player.getY()) < 2;
        if ((toSpot < AT_SPOT_DISTANCE * 2 && atHeight) || moved >= WALK_MIN_PROGRESS) return;

        if (failedWalkSpots.size() >= MAX_FAILED_WALK_SPOTS) failedWalkSpots.remove(0);
        failedWalkSpots.add(unstuckTakeoffSpot);

        chat.debug("[TrailFollower] the walk to " + unstuckTakeoffSpot.toShortString() + " got " + (int) moved
            + " blocks (" + why + ") -- not walking at that spot again");

        if (trappedAt == null && failedWalkSpots.size() >= WALKS_NOWHERE_UNDER_CEILING && inNether() && noRoomAbove()) {
            trappedAt = mc.player.getBlockPos();
            failedTakeoffs = 0;
            stalledEscapeWalks = STALLED_WALKS_BEFORE_DIGGING;
            escapeWalkFrom = null;
            lastEscapeStepTick = -1000;

            chat.important("[TrailFollower] " + failedWalkSpots.size() + " walks got nowhere under a ceiling at "
                + trappedAt.toShortString() + " -- enclosed, digging out");
            noteEnclosureDeclared(trappedAt);
        }

        unstuckTakeoffSpot = null;
    }

    /**
     * Every tick: ends the walk where the account can fly, so the takeoff happens there rather than
     * wherever the walk's clock ran out -- at the spot it was set at, or anywhere flyable once it has
     * walked a couple of seconds and a few blocks away from where takeoffs failed.
     */
    private void continueUnstuckWalk() {
        if (!walking) {
            wallWalkTarget = null;
            return;
        }
        if (!mc.player.isOnGround()) return;

        //the wall walk takes off only where it was sent, not at the first place it could
        if (wallWalkTarget != null) {
            if (Math.hypot(wallWalkTarget.x - mc.player.getX(), wallWalkTarget.z - mc.player.getZ()) >= WALL_WALK_ARRIVED) return;
            chat.debug("[TrailFollower] walked the " + Math.round(mc.player.getEntityPos().distanceTo(walkStartedAt)) + " blocks away from the walls -- taking off");
            Pathing.cancel();
            walking = false;
            wallWalkTarget = null;
            ceilingWalkExtensions = 0;
            f.intervalCounter = f.scanInterval.get();
            return;
        }

        boolean atSpot = unstuckTakeoffSpot != null
            && Math.hypot(unstuckTakeoffSpot.getX() + 0.5 - mc.player.getX(), unstuckTakeoffSpot.getZ() + 0.5 - mc.player.getZ()) < AT_SPOT_DISTANCE
            && Math.abs(unstuckTakeoffSpot.getY() - mc.player.getY()) < 2;

        if (!atSpot && cannotTakeOff()) return;

        if (!atSpot) {
            if (tick() - walkStartedTick < WALK_MIN_TICKS) return;
            if (walkStartedAt != null && mc.player.getEntityPos().distanceTo(walkStartedAt) < WALK_MIN_PROGRESS) return;
            if (nearFailedTakeoff(mc.player.getBlockPos())) return;
        }

        if (atSpot && trappedAt != null) {
            chat.debug("[TrailFollower] at a spot with room to fly -- the enclosure is behind me");
            leaveEnclosure();
        }

        chat.debug("[TrailFollower] " + (atSpot ? "at the spot" : "somewhere to take off from here") + " -- taking off");

        Pathing.cancel();
        unstuckTakeoffSpot = null;
        walking = false;
        ceilingWalkExtensions = 0;
        f.intervalCounter = f.scanInterval.get();
    }

    /**
     * A walk that has stopped walking does not hold the decisions off for the rest of its time: the
     * hold is dropped once Baritone has nowhere left to go, or once the walk has got nowhere in
     * WALK_STALL_TICKS.
     */
    private void releaseWalkHold() {
        if (!walking) return;
        if (f.intervalCounter >= 0) return;
        if (f.intervalCounter < -f.unstuckWalkDuration.get() + WALK_SETTLE_TICKS) return;

        if (walkStartedAt != null && tick() - walkStartedTick >= WALK_STALL_TICKS
            && mc.player.getEntityPos().distanceTo(walkStartedAt) < WALK_MIN_PROGRESS) {
            noteWalkEnded("no progress in " + (WALK_STALL_TICKS / 20) + " s");
            Pathing.cancel();
            f.intervalCounter = f.scanInterval.get();
            return;
        }

        if (Pathing.busy()) return;

        boolean droppedAtOnce = walkStartedAt != null && tick() - walkStartedTick <= WALK_SETTLE_TICKS + 5
            && mc.player.getEntityPos().distanceTo(walkStartedAt) < 1;
        noteWalkEnded("baritone stopped");
        if (droppedAtOnce) noteWalkDroppedAtOnce();

        chat.debug("[TrailFollower] the walk has stopped walking -- deciding now rather than in " + (-f.intervalCounter / 20) + "s");
        f.intervalCounter = f.scanInterval.get();
    }

    /**
     * At the follower's scan, which is where a walk's time runs out. A walk still walking under a
     * ceiling is given its time again, up to MAX_CEILING_WALK_EXTENSIONS times (true: the tick is
     * over); otherwise the walk ends here, its spot noted if it got nowhere.
     */
    boolean scanGateHoldsWalk() {
        //the wall walk walks its distance: its time runs out only once Baritone has stopped walking
        if (walking && wallWalkTarget != null && Pathing.busy()) {
            f.intervalCounter = -f.unstuckWalkDuration.get();
            return true;
        }

        if (walking && Pathing.busy() && cannotTakeOff() && ++ceilingWalkExtensions <= MAX_CEILING_WALK_EXTENSIONS) {
            chat.debug("[TrailFollower] still under a ceiling -- walking on");
            f.intervalCounter = -f.unstuckWalkDuration.get();
            return true;
        }

        if (walking) {
            noteWalkEnded("the walk's time ran out");
            Pathing.cancel();
        }

        ceilingWalkExtensions = 0;
        walking = false;
        wallWalkTarget = null;
        return false;
    }

    //--- the tick's stuck business ahead of the decisions -------------------------------------------

    /**
     * After the supplies, ahead of the decisions: the walk ended where the account can fly or where
     * it has stopped walking, the takeoff kept out of a walk, and the three digs -- each of which owns
     * the account while it lasts (true: the tick is over).
     */
    boolean tickBeforeDecisions() {
        continueUnstuckWalk();
        releaseWalkHold();

        if (walking) cancelTakeoff();

        if (continueDigDown()) return true;
        if (continueDigToPath()) return true;
        return continueEscapeDig();
    }

    /** dig-soul-sand-while-walking: the soul sand the account stands in mined during a stuck walk. */
    void digSoulSandWhileWalking() {
        if (!f.digSoulSandWhileWalking.get() || f.fighting || !walking) return;
        BlockPos feet = mc.player.getBlockPos();
        if (mc.world.getBlockState(feet).isOf(Blocks.SOUL_SAND)) BlockUtils.breakBlock(feet, true);
    }

    //--- the takeoff ----------------------------------------------------------------------------------

    //how much room a takeoff needs over the head, how wide it is measured (a block either side), and
    //how many of the eight columns round the account may be blocked before it counts as boxed in
    private static final int TAKEOFF_HEADROOM = 3;
    private static final int TAKEOFF_WIDTH = 1;
    private static final int MAX_BLOCKED_NEIGHBOUR_COLUMNS = 3;

    //the tick and place of the last jump and the ticks of flight it has had since (-1: no jump waiting
    //to be judged); takeoffs failed within TAKEOFF_FAIL_RADIUS of the last one and where that was;
    //where the account gave up on taking off (null: not enclosed); every place a takeoff failed from
    private int takeoffJumpTick = -1;
    private Vec3d takeoffJumpPos = null;
    private int flyingTicksSinceJump = 0;
    private int failedTakeoffs = 0;
    private BlockPos lastFailedTakeoffAt = null;
    private BlockPos trappedAt = null;
    private final List<BlockPos> failedTakeoffSpots = new ArrayList<>();
    private static final int MAX_FAILED_TAKEOFF_SPOTS = 16;

    private static final double TAKEOFF_FAIL_RADIUS = 6;
    private static final double TAKEOFF_SUCCESS_DISTANCE = 8;
    private static final int TAKEOFF_SUCCESS_TICKS = 20;
    private static final int ESCAPE_HEIGHT = 8;
    private static final double EYE_HEIGHT = 1.62;

    //room over the head for a glide to get going: an enclosure is left on open ground only with this
    //much, and the stuck walk is only sent to spots that have it
    private static final int GLIDE_HEADROOM = 10;

    //an enclosure declared again this near the last one, this soon, is the same cave: dig first
    private static final double ENCLOSURE_RECUR_BLOCKS = 24;
    private static final int ENCLOSURE_RECUR_TICKS = 20 * 300;
    private BlockPos lastEnclosureAt = null;
    private int lastEnclosureTick = -100000;

    /** Whether something is overhead or in front there is no flying out from under: anything with a collision shape. */
    private boolean inTheWayOfFlying(BlockPos pos) {
        return !mc.world.getBlockState(pos).getCollisionShape(mc.world, pos).isEmpty();
    }

    /**
     * Whether this is somewhere there is no taking off from: no room overhead; inside an enclosure
     * takeoffs failed from; or, in the nether with takeoff-needs-line, Baritone's line out of sight
     * (given in on after takeoff-line-tries goes at it).
     */
    boolean cannotTakeOff() {
        if (noRoomAbove()) return true;
        if (trapped()) return true;
        if (!f.takeoffNeedsLine.get()) return false;
        if (!inNether()) return false;
        if (givenInOnTheLine()) return false;
        return !lineInSight();
    }

    /**
     * TAKEOFF_HEADROOM blocks of air over the account's own column, and over most of the eight round
     * it -- or one side with its three columns clear, which the jump turns to face. A portal's own
     * column is all the room it has, and all it needs.
     */
    private boolean noRoomAbove() {
        BlockPos head = mc.player.getBlockPos().up();

        for (int i = 0; i < TAKEOFF_HEADROOM; i++) {
            if (inTheWayOfFlying(head.up(i))) return true;
        }

        if (mc.world.getBlockState(mc.player.getBlockPos()).isOf(Blocks.NETHER_PORTAL)) return false;
        if (openSideForTakeoff(head)) return false;

        int blockedColumns = 0;
        for (int x = -TAKEOFF_WIDTH; x <= TAKEOFF_WIDTH; x++) {
            for (int z = -TAKEOFF_WIDTH; z <= TAKEOFF_WIDTH; z++) {
                if (x == 0 && z == 0) continue;
                for (int i = 0; i < TAKEOFF_HEADROOM; i++) {
                    if (inTheWayOfFlying(head.up(i).add(x, 0, z))) {
                        blockedColumns++;
                        break;
                    }
                }
            }
        }

        return blockedColumns > MAX_BLOCKED_NEIGHBOUR_COLUMNS;
    }

    private boolean openSideForTakeoff(BlockPos head) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            boolean clear = true;

            for (int along = -TAKEOFF_WIDTH; along <= TAKEOFF_WIDTH && clear; along++) {
                int x = side.getOffsetX() != 0 ? side.getOffsetX() : along;
                int z = side.getOffsetZ() != 0 ? side.getOffsetZ() : along;

                for (int i = 0; i < TAKEOFF_HEADROOM; i++) {
                    if (inTheWayOfFlying(head.up(i).add(x, 0, z))) {
                        clear = false;
                        break;
                    }
                }
            }

            if (clear) return true;
        }

        return false;
    }

    /** Whether GLIDE_HEADROOM blocks over the head of somebody standing at feet are free to fly through. */
    private boolean roomForGlide(BlockPos feet) {
        for (int i = 2; i <= GLIDE_HEADROOM + 1; i++) {
            if (inTheWayOfFlying(feet.up(i))) return false;
        }
        return true;
    }

    /**
     * The ground half of the nether takeoff, asked by the follower before each jump: a step off a
     * ledge under way, the last jump judged, the takeoff refused and worked around, and the account
     * turned to face open ground. True when the jump may be made.
     */
    boolean mayJump() {
        if (ledgeStepTicks > 0) {
            continueLedgeStep();
            return false;
        }

        judgeLastJump();

        if (cannotTakeOff()) {
            takeoffRefused(whyCannotTakeOff());
            workAroundRefusal();
            return false;
        }

        if (inNether() && !faceOpenGround()) {
            takeoffRefused("walled in on every side within " + (int) TAKEOFF_MIN_CLEAR + " blocks");
            workAroundRefusal();
            return false;
        }

        refusedReason = null;
        return true;
    }

    /**
     * The ground half of the overworld's takeoff, which Pitch40 makes itself: a ledge step under way,
     * and the refusal for want of room overhead -- the only one there, the rest being about the
     * nether's line and caves. False holds the flight off.
     */
    boolean mayTakeOffOverworld() {
        if (ledgeStepTicks > 0) {
            continueLedgeStep();
            return false;
        }

        judgeLastJump();

        if (cannotTakeOff()) {
            takeoffRefused(whyCannotTakeOff());
            workAroundRefusal();
            return false;
        }

        refusedReason = null;
        return true;
    }

    private void workAroundRefusal() {
        if (trappedAt != null) escapeEnclosure();
        else makeTakeoffPossible();
    }

    /** The jump the follower just made, remembered so that coming back down here can be told from flying off. */
    void jumped() {
        takeoffJumpTick = tick();
        takeoffJumpPos = mc.player.getEntityPos();
        flyingTicksSinceJump = 0;
    }

    /**
     * In the air, not gliding yet: off a ledge, the fall is the jump from here on, judged and unfolded
     * like one. True when the follower is to count it as its jump.
     */
    boolean steppedOffLedge() {
        if (ledgeStepTicks <= 0) return false;
        endLedgeStep();
        jumped();
        return true;
    }

    /** Gliding: the refusals forgotten and the jump judged by how far this gets -- see noteFlying(). */
    void flying() {
        takeoffLineAttempts = 0;
        refusedReason = null;
        endLedgeStep();
        noteFlying();
    }

    /** The takeoff put down: the jump key let go of, and the open window back to the start. */
    void cancelTakeoff() {
        f.lastJumpAt = Integer.MIN_VALUE / 2;
        TrailFollower.setPressed(mc.options.jumpKey, false);
    }

    /**
     * The jump that got the account flying is judged a success once it has flown for a second or been
     * carried well clear of where it jumped from, and a flight forgets everything held against the
     * ground.
     */
    private void noteFlying() {
        if (takeoffJumpTick < 0) return;

        flyingTicksSinceJump++;
        double carried = takeoffJumpPos == null ? 0
            : Math.hypot(mc.player.getX() - takeoffJumpPos.x, mc.player.getZ() - takeoffJumpPos.z);
        if (flyingTicksSinceJump < TAKEOFF_SUCCESS_TICKS && carried < TAKEOFF_SUCCESS_DISTANCE) return;

        takeoffJumpTick = -1;
        failedTakeoffs = 0;
        lastFailedTakeoffAt = null;
        failedTakeoffSpots.clear();
        failedWalkSpots.clear();
        forgetSegmentFailures();

        if (trappedAt != null) chat.important("[TrailFollower] flying -- out of the enclosure");
        leaveEnclosure();
    }

    /**
     * Back on the ground after a jump that did not turn into a flight: a failed takeoff. Enough from
     * one place (takeoff-fail-limit) make it an enclosure. The overworld's takeoff is Pitch40's and
     * its ceilings are trees: none of this is for it.
     */
    private void judgeLastJump() {
        if (takeoffJumpTick < 0) return;
        if (tick() - takeoffJumpTick < 3) return;

        takeoffJumpTick = -1;
        if (!inNether()) return;

        BlockPos here = mc.player.getBlockPos();
        failedTakeoffs = samePlaceAsLastFailure(here) ? failedTakeoffs + 1 : 1;
        lastFailedTakeoffAt = here;

        if (failedTakeoffSpots.size() >= MAX_FAILED_TAKEOFF_SPOTS) failedTakeoffSpots.remove(0);
        failedTakeoffSpots.add(here);

        if (failedTakeoffs < f.takeoffFailLimit.get()) {
            chat.debug("[TrailFollower] takeoff failed (" + failedTakeoffs + " of " + f.takeoffFailLimit.get() + ") at " + here.toShortString());
            return;
        }

        declareEnclosure(here, 0);
        chat.important("[TrailFollower] " + f.takeoffFailLimit.get() + " takeoffs failed at " + here.toShortString()
            + " -- enclosed, walking and digging out instead of jumping");
        noteEnclosureDeclared(here);
    }

    private boolean samePlaceAsLastFailure(BlockPos here) {
        return lastFailedTakeoffAt != null
            && Math.hypot(here.getX() - lastFailedTakeoffAt.getX(), here.getZ() - lastFailedTakeoffAt.getZ()) < TAKEOFF_FAIL_RADIUS
            && Math.abs(here.getY() - lastFailedTakeoffAt.getY()) < TAKEOFF_FAIL_RADIUS;
    }

    private void declareEnclosure(BlockPos here, int stalledWalks) {
        trappedAt = here;
        failedTakeoffs = 0;
        stalledEscapeWalks = stalledWalks;
        escapeWalkFrom = null;
        lastEscapeStepTick = -1000;   //the first step out is taken now rather than after the gap
    }

    /**
     * A walk Baritone dropped the tick it began -- what pathing from inside the block the feet are in
     * looks like, in soul sand say. Counted like a failed takeoff at the same spot.
     */
    private void noteWalkDroppedAtOnce() {
        if (!inNether() || trappedAt != null) return;

        BlockPos here = mc.player.getBlockPos();
        failedTakeoffs = samePlaceAsLastFailure(here) ? failedTakeoffs + 1 : 1;
        lastFailedTakeoffAt = here;

        if (failedTakeoffs < f.takeoffFailLimit.get()) {
            chat.debug("[TrailFollower] baritone dropped the walk the tick it began (" + failedTakeoffs + " of "
                + f.takeoffFailLimit.get() + ") at " + here.toShortString());
            return;
        }

        declareEnclosure(here, 0);
        chat.important("[TrailFollower] " + f.takeoffFailLimit.get() + " walks dropped at once at " + here.toShortString()
            + " -- enclosed, walking and digging out instead");
        noteEnclosureDeclared(here);
    }

    /** Every declaration comes through here: a second one near the last within a few minutes goes straight to the dig. */
    private void noteEnclosureDeclared(BlockPos here) {
        boolean again = lastEnclosureAt != null && tick() - lastEnclosureTick < ENCLOSURE_RECUR_TICKS
            && Math.hypot(here.getX() - lastEnclosureAt.getX(), here.getZ() - lastEnclosureAt.getZ()) < ENCLOSURE_RECUR_BLOCKS;

        BlockPos previous = lastEnclosureAt;
        lastEnclosureAt = here;
        lastEnclosureTick = tick();

        if (again && stalledEscapeWalks < STALLED_WALKS_BEFORE_DIGGING) {
            stalledEscapeWalks = STALLED_WALKS_BEFORE_DIGGING;
            chat.important("[TrailFollower] enclosed again within " + (int) ENCLOSURE_RECUR_BLOCKS
                + " blocks of the last time -- the same cave: digging out rather than walking about in it");
            HighwayScanAddon.LOG.info("TrailFollower: enclosure declared again at {} near {} -- digging first", here.toShortString(), previous.toShortString());
        }
    }

    private void leaveEnclosure() {
        trappedAt = null;
        stalledEscapeWalks = 0;
        escapeWalkFrom = null;
    }

    /**
     * Whether the account is still inside the place it gave up on taking off from: out once it stands
     * somewhere open with room to glide (elsewhere than where it gave up), or escape-distance away, or
     * ESCAPE_HEIGHT up or down.
     */
    private boolean trapped() {
        if (trappedAt == null) return false;

        if (!inNether()) {
            leaveEnclosure();
            return false;
        }

        double away = Math.hypot(mc.player.getX() - (trappedAt.getX() + 0.5), mc.player.getZ() - (trappedAt.getZ() + 0.5));
        double up = Math.abs(mc.player.getY() - trappedAt.getY());
        boolean farEnough = away >= f.escapeDistance.get() || up >= ESCAPE_HEIGHT;
        boolean elsewhere = away >= TAKEOFF_FAIL_RADIUS || up >= TAKEOFF_FAIL_RADIUS;

        if (!farEnough && !(elsewhere && openAround(mc.player.getEyePos()) && roomForGlide(mc.player.getBlockPos()))) return true;

        chat.debug("[TrailFollower] out of the enclosure, " + (farEnough ? (int) away + " blocks from where I gave up" : "somewhere open")
            + " -- takeoffs allowed again");
        leaveEnclosure();
        return false;
    }

    //the eight compass points the open-ground question is asked along; the sixteen headings a jump
    //may turn to, and the least clear ground in front of it for a jump to be worth making
    private static final int OPEN_DIRECTIONS = 8;
    private static final int FACE_DIRECTIONS = 16;
    private static final double TAKEOFF_MIN_CLEAR = 4;

    /** How far the sight along a heading reaches before something is in the way, at eye height and two blocks up, the lesser. */
    private double clearAlong(Vec3d eye, double yawDegrees, double range) {
        double rad = Math.toRadians(yawDegrees);
        Vec3d far = eye.add(-Math.sin(rad) * range, 0, Math.cos(rad) * range);

        double clear = range;

        BlockPos hit = firstBlockBetween(eye, far);
        if (hit != null) clear = Math.min(clear, eye.distanceTo(Vec3d.ofCenter(hit)));

        hit = firstBlockBetween(eye.add(0, 2, 0), far.add(0, 2, 0));
        if (hit != null) clear = Math.min(clear, eye.add(0, 2, 0).distanceTo(Vec3d.ofCenter(hit)));

        return clear;
    }

    /**
     * Turns the account to face the clearest ground round it before a jump: the way it faces is kept
     * when clear for takeoff-open-range, else the clearest of sixteen headings, the nearest the old
     * one among equals. Nothing clear for TAKEOFF_MIN_CLEAR anywhere: no jump.
     */
    private boolean faceOpenGround() {
        Vec3d eye = mc.player.getEyePos();
        double range = f.takeoffOpenRange.get();
        float yaw = MathHelper.wrapDegrees(mc.player.getYaw());

        if (clearAlong(eye, yaw, range) >= range) return true;

        double bestClear = -1;
        float bestYaw = yaw;

        for (int i = 0; i < FACE_DIRECTIONS; i++) {
            float candidate = MathHelper.wrapDegrees(i * (360f / FACE_DIRECTIONS));
            double clear = clearAlong(eye, candidate, range);

            boolean better = clear > bestClear + 0.5
                || (Math.abs(clear - bestClear) <= 0.5
                    && Math.abs(MathHelper.wrapDegrees(candidate - yaw)) < Math.abs(MathHelper.wrapDegrees(bestYaw - yaw)));

            if (better) {
                bestClear = clear;
                bestYaw = candidate;
            }
        }

        if (bestClear < TAKEOFF_MIN_CLEAR) {
            chat.debug("[TrailFollower] walled in on every side within " + (int) TAKEOFF_MIN_CLEAR + " blocks -- not jumping");
            return false;
        }

        chat.debug("[TrailFollower] turning from " + (int) yaw + " to " + (int) bestYaw + " to take off, " + (int) bestClear + " blocks clear that way");
        mc.player.setYaw(bestYaw);
        mc.player.setPitch(0);
        return true;
    }

    /** Clear sight for takeoff-open-range along at least takeoff-open-directions of the eight compass points, at eye height and two blocks above. */
    private boolean openAround(Vec3d eye) {
        int clear = 0;
        double range = f.takeoffOpenRange.get();

        for (int i = 0; i < OPEN_DIRECTIONS; i++) {
            double angle = i * (2 * Math.PI / OPEN_DIRECTIONS);
            Vec3d far = eye.add(Math.cos(angle) * range, 0, Math.sin(angle) * range);

            if (firstBlockBetween(eye, far) != null) continue;
            if (firstBlockBetween(eye.add(0, 2, 0), far.add(0, 2, 0)) != null) continue;

            if (++clear >= f.takeoffOpenDirections.get()) return true;
        }

        return false;
    }

    private boolean nearFailedTakeoff(BlockPos spot) {
        for (BlockPos failed : failedTakeoffSpots) {
            if (Math.hypot(spot.getX() - failed.getX(), spot.getZ() - failed.getZ()) < TAKEOFF_FAIL_RADIUS
                && Math.abs(spot.getY() - failed.getY()) < TAKEOFF_FAIL_RADIUS) return true;
        }
        return false;
    }

    //--- refusals -------------------------------------------------------------------------------------

    //what the takeoff is refused for, since when, from where, and when that was last said; a minute of
    //no room at the same spot in the nether is an enclosure
    private String refusedReason = null;
    private int refusedSince = 0;
    private Vec3d refusedFrom = null;
    private int refusedSaidAt = 0;
    private static final int ENCLOSED_AFTER_REFUSED_TICKS = 20 * 60;
    private static final double REFUSED_STILL_THERE_BLOCKS = 10;
    private static final int REFUSED_REPORT_TICKS = 30 * 20;

    private String whyCannotTakeOff() {
        if (noRoomAbove()) return "no room overhead, or walls round the account";
        if (trappedAt != null) return "inside an enclosure at " + trappedAt.toShortString();
        return "baritone's line is out of sight";
    }

    /**
     * The refusals are silent -- asked twenty times a second -- until the same one has gone on for a
     * while; then what it is for and what is being done about it is said, every half minute.
     */
    private void takeoffRefused(String reason) {
        if (!reason.equals(refusedReason)) {
            refusedReason = reason;
            refusedSince = tick();
            refusedSaidAt = tick();
            refusedFrom = mc.player.getEntityPos();
            return;
        }

        if (trappedAt == null && inNether() && tick() - refusedSince > ENCLOSED_AFTER_REFUSED_TICKS
            && refusedFrom != null && mc.player.getEntityPos().distanceTo(refusedFrom) < REFUSED_STILL_THERE_BLOCKS
            && noRoomAbove()) {
            declareEnclosure(mc.player.getBlockPos(), STALLED_WALKS_BEFORE_DIGGING);
            chat.important("[TrailFollower] " + ((tick() - refusedSince) / 20) + "s under a ceiling at "
                + trappedAt.toShortString() + " with no way up -- enclosed, digging out");
            HighwayScanAddon.LOG.info("TrailFollower: enclosure declared after a {}s no-room refusal at {}", (tick() - refusedSince) / 20, trappedAt.toShortString());
            noteEnclosureDeclared(trappedAt);
        }

        if (tick() - refusedSaidAt < REFUSED_REPORT_TICKS) return;
        refusedSaidAt = tick();

        String doing = walking || startWalkingNextTick ? "walking"
            : anyDigRunning() ? "digging"
            : Pathing.busy() ? "baritone is pathing"
            : "nothing is being done about it";

        String line = "not taking off for " + ((tick() - refusedSince) / 20) + "s: " + reason + " -- " + doing;
        chat.important("[TrailFollower] " + line);
        HighwayScanAddon.LOG.info("TrailFollower: {}", line);
    }

    //the tick a no-room walk was last asked for and the gap before another; how long Baritone may
    //stand still on a walk of its own at a refused spot before it is cancelled
    private int roomWalkAskedAt = -1000;
    private static final int ROOM_WALK_GAP_TICKS = 100;
    private static final int BARITONE_STANDSTILL_TICKS = 30 * 20;
    private int standstillCancelledAt = -1000;

    //where the last dig onto a line started from, and the goes at the line since the last takeoff
    private BlockPos digToPathFrom = null;
    private int takeoffLineAttempts = 0;

    /**
     * A takeoff refused: the one thing that might make it possible. No room overhead: a step off a
     * ledge, or a walk to somewhere there is room. In the nether with the line out of sight: Baritone
     * sent to the goal so it draws one, a dig onto it, or a walk towards the goal to ask again from
     * there -- takeoff-line-tries of those before the jump goes without.
     */
    private void makeTakeoffPossible() {
        if (walking || startWalkingNextTick || digToPathTicks > 0 || digDownTicks > 0) return;

        if (noRoomAbove()) {
            if (startLedgeStep()) return;

            if (Pathing.busy()) {
                if (refusedFrom != null && mc.player.getEntityPos().distanceTo(refusedFrom) < 2
                    && tick() - Math.max(refusedSince, standstillCancelledAt) > BARITONE_STANDSTILL_TICKS) {
                    standstillCancelledAt = tick();
                    chat.important("[TrailFollower] baritone has been pathing for " + ((tick() - refusedSince) / 20)
                        + "s without moving -- cancelled, looking for another way");
                    HighwayScanAddon.LOG.info("TrailFollower: baritone cancelled after a {}s standstill at {}", (tick() - refusedSince) / 20, mc.player.getBlockPos().toShortString());
                    Pathing.cancel();
                }
                return;
            }

            if (tick() - roomWalkAskedAt < ROOM_WALK_GAP_TICKS) return;
            roomWalkAskedAt = tick();

            chat.debug("[TrailFollower] no room overhead to take off from here -- walking to somewhere there is");
            walkTowardsOwnGoal = true;
            startWalkingNextTick = true;
            return;
        }

        if (!inNether()) return;
        if (!f.takeoffNeedsLine.get()) return;
        if (!Pathing.flightPathReadable()) return;
        if (givenInOnTheLine()) return;
        if (f.goal == null) return;

        if (!Pathing.elytraHasDestination()) {
            f.requestElytraFlight(f.goal);
            tried("sending baritone to " + f.goal + " for one");
            return;
        }

        BlockPos here = mc.player.getBlockPos();
        if (f.digToPathSeconds.get() > 0 && !here.equals(digToPathFrom) && digWorthTrying() && pathNodeToDigAt() != null) {
            digToPathFrom = here;
            startDigToPath();
            tried("digging onto it");
            return;
        }

        if (Pathing.busy()) return;

        walkTowardsOwnGoal = true;
        startWalkingNextTick = true;
        tried("walking towards the goal and asking again from there");
    }

    private void tried(String what) {
        takeoffLineAttempts++;
        chat.debug("[TrailFollower] no line to take off by (" + takeoffLineAttempts
            + (f.takeoffLineTries.get() > 0 ? " of " + f.takeoffLineTries.get() : "") + ") -- " + what);
        if (givenInOnTheLine()) chat.debug("[TrailFollower] out of tries at the line -- the next takeoff goes without one");
    }

    private boolean givenInOnTheLine() {
        return f.takeoffLineTries.get() > 0 && takeoffLineAttempts >= f.takeoffLineTries.get();
    }

    //--- Baritone's lines -----------------------------------------------------------------------------

    //how many nodes of a line one question is worth, how many raycasts, and how near the node has to
    //be horizontally for "under the account" to mean straight down
    private static final int MAX_LINE_NODES = 512;
    private static final int MAX_LINE_SIGHT_TESTS = 16;
    private static final double STRAIGHT_DOWN_SPREAD = 1.5;

    private int lineSightTick = -1;
    private boolean lineSightValue = false;

    /**
     * Whether a piece of Baritone's line -- the flight's, or the walk's -- is in sight from where the
     * account stands. No line at all is a no; a line that cannot be read at all claims nothing.
     */
    private boolean lineInSight() {
        if (lineSightTick == tick()) return lineSightValue;
        lineSightTick = tick();

        List<BlockPos> flight = Pathing.flightPath(MAX_LINE_NODES);

        if (!Pathing.flightPathReadable()) {
            lineSightValue = true;
            return true;
        }

        lineSightValue = inSight(flight) || inSight(Pathing.walkingPath(MAX_LINE_NODES));
        return lineSightValue;
    }

    private boolean inSight(List<BlockPos> line) {
        if (line == null) return false;

        double range = f.takeoffLineRange.get();
        Vec3d eye = mc.player.getEyePos();
        int tests = 0;

        for (BlockPos node : line) {
            Vec3d point = new Vec3d(node.getX() + 0.5, node.getY() + 1.0, node.getZ() + 0.5);
            if (point.distanceTo(eye) > range) continue;
            if (firstBlockBetween(eye, point) == null) return true;
            if (++tests >= MAX_LINE_SIGHT_TESTS) return false;
        }

        return false;
    }

    /**
     * The nearest node of either line within dig-to-path-range of the eyes worth digging at -- one
     * under the floor, or one with a block between it and the eyes -- as a point to aim at.
     */
    private Vec3d pathNodeToDigAt() {
        double range = f.digToPathRange.get();
        Vec3d eye = mc.player.getEyePos();

        Vec3d nearest = null;
        double bestDistance = Double.MAX_VALUE;
        int sightTests = 0;

        List<List<BlockPos>> lines = new ArrayList<>(2);
        lines.add(Pathing.walkingPath(MAX_LINE_NODES));
        lines.add(Pathing.flightPath(MAX_LINE_NODES));

        for (List<BlockPos> line : lines) {
            if (line == null) continue;

            for (BlockPos node : line) {
                Vec3d point = new Vec3d(node.getX() + 0.5, node.getY() + 1.0, node.getZ() + 0.5);
                double distance = point.distanceTo(eye);
                if (distance > range || distance >= bestDistance) continue;

                if (!under(point)) {
                    if (sightTests >= MAX_LINE_SIGHT_TESTS) break;
                    sightTests++;
                    if (firstBlockBetween(eye, point) == null) continue;
                }

                bestDistance = distance;
                nearest = point;
            }
        }

        return nearest;
    }

    private boolean under(Vec3d point) {
        return point.y < mc.player.getY() - 1
            && Math.hypot(point.x - mc.player.getX(), point.z - mc.player.getZ()) < STRAIGHT_DOWN_SPREAD;
    }

    private BlockPos firstBlockBetween(Vec3d from, Vec3d to) {
        HitResult result = mc.world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));
        if (result instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) return hit.getBlockPos();
        return null;
    }

    private boolean lavaUnder(BlockPos from, int depth) {
        for (int i = 1; i <= depth; i++) {
            if (mc.world.getBlockState(from.down(i)).getFluidState().isIn(FluidTags.LAVA)) return true;
        }
        return false;
    }

    private void aimAtPoint(Vec3d point) {
        Vec3d eye = mc.player.getEyePos();
        double dx = point.x - eye.x;
        double dy = point.y - eye.y;
        double dz = point.z - eye.z;
        mc.player.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
        mc.player.setPitch((float) -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz))));
    }

    //--- the dig onto Baritone's path -----------------------------------------------------------------

    private int digToPathTicks = 0;

    private void startDigToPath() {
        digToPathTicks = f.digToPathSeconds.get() * 20;
        digRoundStart = mc.player.getEntityPos();
        groundTheFlight();
    }

    /**
     * Digs and walks the account onto Baritone's path; Baritone is left alone, so once the account is
     * on the line it carries on along it. A node under the feet is dug straight down to by hand --
     * unless there is lava on the way.
     */
    private boolean digTowardsPath() {
        Vec3d node = pathNodeToDigAt();
        if (node == null) return false;

        if (under(node)) {
            if (lavaUnder(mc.player.getBlockPos(), (int) Math.ceil(mc.player.getY() - node.y) + 1)) {
                chat.debug("[TrailFollower] the path runs under me but so does lava -- walking instead");
                return false;
            }

            TrailFollower.setPressed(mc.options.forwardKey, false);
            mc.player.setPitch(90);
            BlockPos underfoot = mc.player.getBlockPos().down();
            digToPathTicks = roundFor(digToPathTicks, underfoot);
            BlockUtils.breakBlock(underfoot, true);
            return true;
        }

        aimAtPoint(node);
        TrailFollower.setPressed(mc.options.forwardKey, true);

        BlockPos inTheWay = firstBlockBetween(mc.player.getEyePos(), node);
        if (inTheWay != null) {
            digToPathTicks = roundFor(digToPathTicks, inTheWay);
            BlockUtils.breakBlock(inTheWay, true);
        }

        return true;
    }

    private boolean continueDigToPath() {
        if (digToPathTicks <= 0) {
            if (!anyDigRunning()) digToolBack();
            return false;
        }

        digToPathTicks--;
        cancelTakeoff();

        if (digTowardsPath() && digToPathTicks > 0) return true;

        digToPathTicks = 0;
        TrailFollower.setPressed(mc.options.forwardKey, false);
        digRoundOver();
        return false;
    }

    //--- the dig down ---------------------------------------------------------------------------------

    private int digDownTicks = 0;
    private int digDownTargetY = Integer.MIN_VALUE;
    private int digDownFromY = Integer.MIN_VALUE;

    /**
     * The open space straight down the account's column, as the y it comes to rest at, or MIN_VALUE.
     * A fluid ends the search (unless enclosed, when the lake is the opening), and so does anything
     * that cannot be broken, the roof's bedrock above all.
     */
    private int airBelowToDigTo() {
        BlockPos feet = mc.player.getBlockPos();
        int lowest = Math.max(mc.world.getBottomY(), feet.getY() - f.digDownSearch.get());
        int run = 0;

        for (int y = feet.getY() - 1; y >= lowest; y--) {
            BlockPos at = new BlockPos(feet.getX(), y, feet.getZ());
            BlockState state = mc.world.getBlockState(at);

            if (!state.getFluidState().isEmpty()) return trappedAt != null ? y + 1 : Integer.MIN_VALUE;

            if (state.getCollisionShape(mc.world, at).isEmpty()) {
                run++;
                if (run >= f.digDownAir.get()) return y + run - 1;
                continue;
            }

            if (!BlockUtils.canBreak(at)) return Integer.MIN_VALUE;
            run = 0;
        }

        return Integer.MIN_VALUE;
    }

    /**
     * Stuck high up in the nether (above dig-down-above-y) with open space below, or enclosed at any
     * height: the floor is dug through and the fall taken -- the elytra opens in it. Started once from
     * a given height.
     */
    private boolean digDownToAirBelow() {
        boolean enclosed = trappedAt != null;

        if (!f.digDownWhenStuck.get() && !enclosed) return false;
        if (digDownTicks > 0) return false;
        if (!inNether()) return false;
        if (!enclosed && mc.player.getBlockY() < f.digDownAboveY.get()) return false;
        if (mc.player.getBlockY() == digDownFromY) return false;

        int to = airBelowToDigTo();
        if (to == Integer.MIN_VALUE) return false;

        digDownTicks = f.digDownSeconds.get() * 20;
        digDownTargetY = to;
        digDownFromY = mc.player.getBlockY();

        chat.important("[TrailFollower] stuck at y " + mc.player.getBlockY() + " with air at y " + to + " -- digging down to it");

        groundTheFlight();
        Pathing.cancel();
        return true;
    }

    private boolean continueDigDown() {
        if (digDownTicks <= 0) {
            if (!anyDigRunning()) digToolBack();
            return false;
        }

        digDownTicks--;
        cancelTakeoff();

        //through: the drop has started, and the elytra is the rest of the tick's business
        if (mc.player.getBlockY() <= digDownTargetY) {
            chat.debug("[TrailFollower] the shaft is through -- dropping in");
            digDownTicks = 0;
            digDownFromY = Integer.MIN_VALUE;
            TrailFollower.setPressed(mc.options.forwardKey, false);

            //a drop covers no ground, so the stuck measures start again from here
            restartStuckMeasures();
            return false;
        }

        if (digDownTicks <= 0) {
            chat.debug("[TrailFollower] the dig down is out of time at y " + mc.player.getBlockY());
            TrailFollower.setPressed(mc.options.forwardKey, false);
            return false;
        }

        BlockPos below = mc.player.getBlockPos().down();

        //lava asked again on the way down: a lake beside the shaft flows in once a wall of it is open
        if (trappedAt == null && (!mc.world.getBlockState(below).getFluidState().isEmpty() || lavaUnder(below, 1))) {
            chat.debug("[TrailFollower] lava under the shaft -- leaving the floor where it is");
            digDownTicks = 0;
            TrailFollower.setPressed(mc.options.forwardKey, false);
            return false;
        }

        if (!BlockUtils.canBreak(below)) {
            chat.debug("[TrailFollower] " + mc.world.getBlockState(below).getBlock().getName().getString() + " under the shaft -- nothing to dig");
            digDownTicks = 0;
            TrailFollower.setPressed(mc.options.forwardKey, false);
            return false;
        }

        TrailFollower.setPressed(mc.options.forwardKey, false);
        mc.player.setPitch(90);
        digDownTicks = roundFor(digDownTicks, below);
        BlockUtils.breakBlock(below, true);
        return true;
    }

    //--- the tool in hand while digging ---------------------------------------------------------------

    //a round is never stretched past this; rounds without ground gained at one spot before the dig
    //onto the line is left alone there
    private static final int DIG_ROUND_MAX_TICKS = 20 * 20;
    private static final int MAX_FRUITLESS_DIG_ROUNDS = 2;
    private boolean digToolHeld = false;
    private BlockPos digTarget = null;
    private Vec3d digRoundStart = null;
    private int fruitlessDigRounds = 0;
    private Vec3d fruitlessDigAt = null;
    private int digRoundTicksUsed = 0;

    /** The fastest hotbar tool for the block in hand, and the ticks the block takes with it -- MAX_VALUE for one that will not break. */
    private int holdToolFor(BlockPos pos) {
        BlockState state = mc.world.getBlockState(pos);
        FindItemResult tool = InvUtils.findFastestTool(state);
        if (tool.found() && tool.slot() != mc.player.getInventory().getSelectedSlot()) {
            InvUtils.swap(tool.slot(), true);
            digToolHeld = true;
        }
        double delta = BlockUtils.getBreakDelta(mc.player.getInventory().getSelectedSlot(), state);
        if (delta <= 0) return Integer.MAX_VALUE;
        return (int) Math.ceil(1 / delta);
    }

    /** The dig's round, stretched to cover a block the first time it is the target, never past DIG_ROUND_MAX_TICKS in all. */
    private int roundFor(int round, BlockPos pos) {
        int needed = holdToolFor(pos);
        digRoundTicksUsed++;
        if (pos.equals(digTarget)) return round;
        digTarget = pos;
        if (needed == Integer.MAX_VALUE) return round;
        return Math.max(round, Math.min(needed + 20, DIG_ROUND_MAX_TICKS - digRoundTicksUsed));
    }

    private boolean anyDigRunning() {
        return digToPathTicks > 0 || digDownTicks > 0 || escapeDigTicks > 0;
    }

    private void digToolBack() {
        digTarget = null;
        digRoundTicksUsed = 0;
        if (!digToolHeld) return;
        digToolHeld = false;
        InvUtils.swapBack();
    }

    private void digRoundOver() {
        digToolBack();
        if (digRoundStart == null) return;

        boolean moved = mc.player.getEntityPos().squaredDistanceTo(digRoundStart) > 1.0;
        digRoundStart = null;

        if (moved) {
            fruitlessDigRounds = 0;
            fruitlessDigAt = null;
            return;
        }

        fruitlessDigRounds++;
        if (fruitlessDigAt == null) fruitlessDigAt = mc.player.getEntityPos();
        if (fruitlessDigRounds >= MAX_FRUITLESS_DIG_ROUNDS) {
            chat.debug("[TrailFollower] digging onto the line got nowhere " + fruitlessDigRounds + " rounds running -- leaving it to the walk");
        }
    }

    private boolean digWorthTrying() {
        if (fruitlessDigAt != null && mc.player.getEntityPos().squaredDistanceTo(fruitlessDigAt) > 16) {
            fruitlessDigRounds = 0;
            fruitlessDigAt = null;
        }
        return fruitlessDigRounds < MAX_FRUITLESS_DIG_ROUNDS;
    }

    //--- the ledge step -------------------------------------------------------------------------------

    //no room overhead, but open air beside the account and a long drop under it: walk off the edge
    //and open the elytra in the fall
    private static final int LEDGE_DROP = 8;
    private static final int LEDGE_STEP_MAX_TICKS = 30;
    private static final int LEDGE_RETRY_GAP_TICKS = 20 * 10;
    private int ledgeStepTicks = 0;
    private Direction ledgeSide = null;
    private int ledgeAskedAt = -1000;

    private static float yawOf(Direction side) {
        return (float) Math.toDegrees(Math.atan2(-side.getOffsetX(), side.getOffsetZ()));
    }

    /** The open side with LEDGE_DROP blocks of air under it nearest the way out, or null. */
    private Direction ledgeSideHere() {
        BlockPos feet = mc.player.getBlockPos();
        ChunkPos towards = escapeTowards();
        double towardsYaw = -Math.toDegrees(Math.atan2(towards.getCenterX() - mc.player.getX(), towards.getCenterZ() - mc.player.getZ()));

        Direction best = null;
        double bestOff = Double.MAX_VALUE;

        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos out = feet.offset(side);
            if (inTheWayOfFlying(out) || inTheWayOfFlying(out.up())) continue;

            boolean drop = true;
            for (int i = 1; i <= LEDGE_DROP && drop; i++) {
                BlockPos below = out.down(i);
                if (inTheWayOfFlying(below) || !mc.world.getBlockState(below).getFluidState().isEmpty()) drop = false;
            }
            if (!drop) continue;

            double off = Math.abs(MathHelper.wrapDegrees(yawOf(side) - towardsYaw));
            if (off < bestOff) {
                bestOff = off;
                best = side;
            }
        }

        return best;
    }

    private boolean startLedgeStep() {
        if (ledgeStepTicks > 0) return true;
        if (tick() - ledgeAskedAt < LEDGE_RETRY_GAP_TICKS) return false;

        Direction side = ledgeSideHere();
        if (side == null) return false;

        ledgeAskedAt = tick();
        ledgeSide = side;
        ledgeStepTicks = LEDGE_STEP_MAX_TICKS;

        Pathing.cancel();
        refusedReason = null;

        chat.important("[TrailFollower] no room overhead, but open air " + side.asString() + " with a drop under it -- stepping off the ledge to fly from the fall");
        HighwayScanAddon.LOG.info("TrailFollower: ledge takeoff {} from {}", side.asString(), mc.player.getBlockPos().toShortString());
        return true;
    }

    private void continueLedgeStep() {
        if (ledgeStepTicks <= 0) return;

        ledgeStepTicks--;
        mc.player.setYaw(yawOf(ledgeSide));
        mc.player.setPitch(0);
        TrailFollower.setPressed(mc.options.forwardKey, true);

        if (ledgeStepTicks == 0) {
            endLedgeStep();
            chat.debug("[TrailFollower] the step off the ledge got nowhere in " + (LEDGE_STEP_MAX_TICKS / 20.0) + " s");
        }
    }

    private void endLedgeStep() {
        if ((ledgeStepTicks > 0 || ledgeSide != null) && mc.player != null) TrailFollower.setPressed(mc.options.forwardKey, false);
        ledgeStepTicks = 0;
        ledgeSide = null;
    }

    //--- the enclosure escape -------------------------------------------------------------------------

    private int lastEscapeStepTick = -1000;
    private Vec3d escapeWalkFrom = null;
    private int stalledEscapeWalks = 0;
    private static final int ESCAPE_STEP_GAP_TICKS = 40;
    private static final double ESCAPE_WALK_PROGRESS = 6;
    private static final int STALLED_WALKS_BEFORE_DIGGING = 2;

    private int escapeDigTicks = 0;
    private static final double ESCAPE_DIG_REACH = 3;
    private static final double ESCAPE_DIG_FOOT_REACH = 2;

    /** The way out: the goal where there is one, otherwise midair-stuck-blocks along the travel direction. */
    private ChunkPos escapeTowards() {
        if (f.goal != null) return f.goal;
        return alongTravelDir();
    }

    /**
     * One step out of an enclosure at a time, while nothing else works on it: a walk to open ground or
     * towards the goal; after two walks that got nowhere, a dig down into whatever is under the
     * account; with nothing there, a dig towards the goal. Each judged by the distance it covered.
     */
    private void escapeEnclosure() {
        if (walking || startWalkingNextTick || anyDigRunning()) return;
        if (Pathing.busy()) return;
        if (startLedgeStep()) return;
        if (tick() - lastEscapeStepTick < ESCAPE_STEP_GAP_TICKS) return;

        lastEscapeStepTick = tick();

        if (escapeWalkFrom != null) {
            double got = Math.hypot(mc.player.getX() - escapeWalkFrom.x, mc.player.getZ() - escapeWalkFrom.z)
                + Math.abs(mc.player.getY() - escapeWalkFrom.y);
            stalledEscapeWalks = got < ESCAPE_WALK_PROGRESS ? stalledEscapeWalks + 1 : 0;
            escapeWalkFrom = null;
        }

        if (stalledEscapeWalks >= STALLED_WALKS_BEFORE_DIGGING) {
            stalledEscapeWalks = 0;
            escapeWalkFrom = mc.player.getEntityPos();

            if (digDownToAirBelow()) return;
            if (startEscapeDig()) return;

            escapeWalkFrom = null;
        }

        chat.debug("[TrailFollower] walking out of the enclosure towards " + escapeTowards());
        startWalkTowardsGoal();
    }

    private boolean startEscapeDig() {
        if (f.escapeDigSeconds.get() <= 0) return false;

        escapeDigTicks = f.escapeDigSeconds.get() * 20;
        groundTheFlight();
        Pathing.cancel();

        chat.important("[TrailFollower] nothing to dig down into -- digging towards " + escapeTowards());
        return true;
    }

    /** Faces the way out and mines what is in front -- at eye height, else at the feet -- the forward key held, until out or out of time. */
    private boolean continueEscapeDig() {
        if (escapeDigTicks <= 0) {
            if (!anyDigRunning()) digToolBack();
            return false;
        }

        escapeDigTicks--;
        cancelTakeoff();

        if (escapeDigTicks <= 0 || !trapped()) {
            if (escapeDigTicks <= 0) chat.debug("[TrailFollower] the dig towards the goal is out of time at " + mc.player.getBlockPos().toShortString());
            escapeDigTicks = 0;
            TrailFollower.setPressed(mc.options.forwardKey, false);
            return false;
        }

        ChunkPos towards = escapeTowards();
        double dx = towards.getCenterX() - mc.player.getX();
        double dz = towards.getCenterZ() - mc.player.getZ();
        double length = Math.hypot(dx, dz);
        if (length < 1e-6) {
            dx = 1;
            dz = 0;
            length = 1;
        }
        dx /= length;
        dz /= length;

        Vec3d eye = mc.player.getEyePos();
        Vec3d aheadOfEyes = eye.add(dx * ESCAPE_DIG_REACH, 0, dz * ESCAPE_DIG_REACH);

        aimAtPoint(aheadOfEyes);
        TrailFollower.setPressed(mc.options.forwardKey, true);

        BlockPos inTheWay = firstBlockBetween(eye, aheadOfEyes);
        if (inTheWay == null) {
            Vec3d feet = new Vec3d(mc.player.getX(), mc.player.getY() + 0.5, mc.player.getZ());
            inTheWay = firstBlockBetween(feet, feet.add(dx * ESCAPE_DIG_FOOT_REACH, 0, dz * ESCAPE_DIG_FOOT_REACH));
        }

        if (inTheWay != null && BlockUtils.canBreak(inTheWay)) {
            escapeDigTicks = roundFor(escapeDigTicks, inTheWay);
            BlockUtils.breakBlock(inTheWay, true);
        }

        return true;
    }

    //--- Baritone failing to plan the flight ----------------------------------------------------------

    //the tick the current streak of "Failed to compute ..." started on, the last one, and how many;
    //a gap this long ends a streak
    private int segmentFailFirstTick = -1;
    private int segmentFailLastTick = -1000;
    private int segmentFails = 0;
    private static final int SEGMENT_FAIL_GAP_TICKS = 100;

    /** A chat line, as the follower reads them: Baritone's "Failed to compute next segment" / "...path to destination". */
    void onChatMessage(String text) {
        if (!text.contains("Failed to compute next segment") && !text.contains("Failed to compute path to destination")) return;

        if (tick() - segmentFailLastTick > SEGMENT_FAIL_GAP_TICKS) {
            segmentFailFirstTick = tick();
            segmentFails = 0;
        }

        segmentFailLastTick = tick();
        segmentFails++;
    }

    private void forgetSegmentFailures() {
        segmentFailFirstTick = -1;
        segmentFails = 0;
    }

    /**
     * Every tick: a streak lasting segment-fail-walk-seconds walks the account towards the goal, once
     * it is on the ground with nothing else working on it. In the air the flight is called off and
     * held off till it lands, so the walk gets its turn from the ground.
     */
    void checkSegmentFailures() {
        //landed after being stuck in the air at the same spot twice: from the ground, somewhere else
        if (walkOnceLanded && mc.player.isOnGround()) {
            if (walking || startWalkingNextTick || anyDigRunning() || gapEscapeTicks > 0) return;
            walkOnceLanded = false;
            forgetSegmentFailures();
            chat.important("[TrailFollower] landed -- walking towards " + escapeTowards() + " to take off from somewhere else");
            startWalkTowardsGoal();
            return;
        }

        int seconds = f.segmentFailWalkSeconds.get();
        if (seconds <= 0 || segmentFailFirstTick < 0) return;

        if (tick() - segmentFailLastTick > SEGMENT_FAIL_GAP_TICKS) {
            forgetSegmentFailures();
            return;
        }

        if (tick() - segmentFailFirstTick < seconds * 20) return;
        if (!inNether()) return;
        if (walking || startWalkingNextTick || anyDigRunning() || gapEscapeTicks > 0) return;

        if (!mc.player.isOnGround()) {
            if (mc.player.isGliding()) {
                chat.important("[TrailFollower] baritone has failed to plan the flight for " + ((tick() - segmentFailFirstTick) / 20)
                    + "s (" + segmentFails + " times) in the air -- landing to ask again from the ground");
                Pathing.cancel();
                f.elytraHeldTillLanded = true;
                forgetSegmentFailures();
            }
            return;
        }

        chat.important("[TrailFollower] baritone has failed to plan the flight for " + ((tick() - segmentFailFirstTick) / 20)
            + "s (" + segmentFails + " times) -- walking towards " + escapeTowards() + " to ask again from somewhere else");

        forgetSegmentFailures();
        startWalkTowardsGoal();
    }

    //--- wedged in a one-block gap --------------------------------------------------------------------

    private int gapStuckTicks = 0;
    private static final int GAP_STUCK_TICKS = 20;
    private int gapEscapeTicks = 0;
    private static final int GAP_ESCAPE_TICKS = 20 * 15;
    private static final int GAP_RETHINK_TICKS = 20;
    private float gapEscapeYaw = 0;
    private static final int GAP_SEARCH_RANGE = 12;
    private static final int GAP_SEARCH_DIRECTIONS = 16;
    private static final int GAP_MAX_HEIGHT = 16;

    private boolean inLowGap() {
        BlockPos feet = mc.player.getBlockPos();
        return inTheWayOfFlying(feet.up()) && !inTheWayOfFlying(feet);
    }

    private int airAbove(BlockPos pos) {
        int air = 0;
        while (air < GAP_MAX_HEIGHT && !inTheWayOfFlying(pos.up(air))) air++;
        return air;
    }

    /** The yaw towards the tallest column of air within GAP_SEARCH_RANGE, the nearer among equals; NaN when nowhere has more room than here. */
    private float yawTowardsAir() {
        BlockPos feet = mc.player.getBlockPos();
        int here = airAbove(feet);

        float bestYaw = Float.NaN;
        int bestHeight = here;
        int bestDistance = Integer.MAX_VALUE;

        for (int i = 0; i < GAP_SEARCH_DIRECTIONS; i++) {
            float yaw = i * (360f / GAP_SEARCH_DIRECTIONS);
            double rad = Math.toRadians(yaw);
            double dx = -Math.sin(rad);
            double dz = Math.cos(rad);

            for (int d = 1; d <= GAP_SEARCH_RANGE; d++) {
                BlockPos column = feet.add((int) Math.round(dx * d), 0, (int) Math.round(dz * d));

                if (inTheWayOfFlying(column)) {
                    //a floor rising one block a crawl can still get onto
                    if (inTheWayOfFlying(column.up())) break;
                    column = column.up();
                }

                int height = airAbove(column);
                if (height > bestHeight || (height == bestHeight && d < bestDistance && !Float.isNaN(bestYaw))) {
                    bestHeight = height;
                    bestDistance = d;
                    bestYaw = yaw;
                }
            }
        }

        return bestYaw;
    }

    /**
     * Every tick ahead of the rest: an account that has sat still a second with no room to stand
     * crawls towards the most room, and is handed back once it can stand. True while it crawls.
     */
    boolean continueGapEscape() {
        if (gapEscapeTicks <= 0) {
            if (!inLowGap()) {
                gapStuckTicks = 0;
                return false;
            }

            Vec3d velocity = mc.player.getVelocity();
            boolean still = Math.hypot(velocity.x, velocity.z) < 0.05;
            gapStuckTicks = still ? gapStuckTicks + 1 : 0;
            if (gapStuckTicks < GAP_STUCK_TICKS) return false;

            float yaw = yawTowardsAir();
            if (Float.isNaN(yaw)) {
                gapStuckTicks = 0;
                return false;
            }

            gapEscapeTicks = GAP_ESCAPE_TICKS;
            gapEscapeYaw = yaw;
            gapStuckTicks = 0;

            groundTheFlight();
            Pathing.cancel();
            cancelTakeoff();

            chat.important("[TrailFollower] wedged in a gap at " + mc.player.getBlockPos().toShortString() + " -- crawling towards the most room, yaw " + (int) yaw);
        }

        gapEscapeTicks--;

        if (!inLowGap()) {
            chat.debug("[TrailFollower] out of the gap at " + mc.player.getBlockPos().toShortString());
            gapEscapeTicks = 0;
            TrailFollower.setPressed(mc.options.forwardKey, false);
            restartStuckMeasures();
            return false;
        }

        if (gapEscapeTicks <= 0) {
            chat.debug("[TrailFollower] the crawl out of the gap is out of time at " + mc.player.getBlockPos().toShortString());
            TrailFollower.setPressed(mc.options.forwardKey, false);
            return false;
        }

        if (gapEscapeTicks % GAP_RETHINK_TICKS == 0) {
            float yaw = yawTowardsAir();
            if (!Float.isNaN(yaw)) gapEscapeYaw = yaw;
        }

        cancelTakeoff();
        mc.player.setYaw(gapEscapeYaw);
        mc.player.setPitch(0);
        TrailFollower.setPressed(mc.options.forwardKey, true);
        return true;
    }

    //--- a wall hit in the air ------------------------------------------------------------------------

    //the damage type of the last hit, noted on the network thread and acted on in the tick; the turn's
    //ticks to go and heading; and the wings-shut phase that kills the boost when there is nowhere to glide
    private volatile String pendingHurtType = null;
    private int wallTurnTicksLeft = 0;
    private float wallTurnYaw = 0;
    //the open air the turn glides at; null when there was none and it turns back the way it came
    private Vec3d wallTurnTarget = null;
    private int lastWallHitTick = -1000;

    //The way out, found as the lava escape finds one: a sweep of points every WALL_ESCAPE_STEP blocks
    //round the account, out to WALL_ESCAPE_RANGE and from WALL_ESCAPE_BELOW under the eyes to
    //WALL_ESCAPE_ABOVE over them, kept where there is air on all six sides out to
    //WALL_ESCAPE_OPEN_RADIUS -- a room, not the gap between two blocks -- and at least
    //WALL_ESCAPE_MIN_CLEAR away. The furthest of them first, a steep line counting as shorter (a glide
    //climbs badly and dives into the floor), and the first with a clear line from the eyes is the one.
    //The casts are capped.
    private static final int WALL_ESCAPE_RANGE = 24;
    private static final int WALL_ESCAPE_STEP = 3;
    private static final int WALL_ESCAPE_BELOW = 9;
    private static final int WALL_ESCAPE_ABOVE = 15;
    private static final int WALL_ESCAPE_OPEN_RADIUS = 2;
    private static final double WALL_ESCAPE_MIN_CLEAR = 8;
    private static final int WALL_ESCAPE_MAX_CASTS = 64;
    //the steepest the turn aims, up or down, and the score a degree of it costs in blocks
    private static final float WALL_ESCAPE_MAX_PITCH = 30;
    private static final double WALL_ESCAPE_PITCH_COST = 0.15;
    //that near the pocket the turn is over: it has got there
    private static final double WALL_ESCAPE_ARRIVED = 3;
    private static final int WINGS_SHUT_TICKS = 40;
    private static final int REEQUIP_AFTER_TICKS = 2;
    private int wingsShutTicksLeft = 0;
    private int reequipElytraInTicks = -1;
    private int elytraParkedSlot = -1;

    /** The server's damage packet for the account: its damage type, for the tick. */
    void noteHurt(String type) {
        pendingHurtType = type;
    }

    private boolean wallTurnRunning() {
        return wallTurnTicksLeft > 0 || wingsShutTicksLeft > 0;
    }

    private record EscapePoint(Vec3d point, double score) {
    }

    /** The furthest pocket of open air with a clear line to it from the eyes; null when there is none. */
    private Vec3d pickWallEscapePoint() {
        Vec3d eye = mc.player.getEyePos();
        BlockPos at = BlockPos.ofFloored(eye);
        List<EscapePoint> found = new ArrayList<>();

        for (int dx = -WALL_ESCAPE_RANGE; dx <= WALL_ESCAPE_RANGE; dx += WALL_ESCAPE_STEP) {
            for (int dz = -WALL_ESCAPE_RANGE; dz <= WALL_ESCAPE_RANGE; dz += WALL_ESCAPE_STEP) {
                int x = at.getX() + dx;
                int z = at.getZ() + dz;
                //an unloaded chunk reads as air, and air that isn't there is rock
                if (!mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;

                for (int dy = -WALL_ESCAPE_BELOW; dy <= WALL_ESCAPE_ABOVE; dy += WALL_ESCAPE_STEP) {
                    BlockPos pos = new BlockPos(x, at.getY() + dy, z);
                    Vec3d point = Vec3d.ofCenter(pos);
                    double distance = eye.distanceTo(point);
                    if (distance < WALL_ESCAPE_MIN_CLEAR || distance > WALL_ESCAPE_RANGE) continue;
                    if (!openAir(pos)) continue;

                    double pitch = Math.abs(Math.toDegrees(Math.atan2(point.y - eye.y, Math.hypot(point.x - eye.x, point.z - eye.z))));
                    found.add(new EscapePoint(point, distance - pitch * WALL_ESCAPE_PITCH_COST));
                }
            }
        }

        found.sort(Comparator.comparingDouble(EscapePoint::score).reversed());

        int casts = 0;
        for (EscapePoint candidate : found) {
            if (++casts > WALL_ESCAPE_MAX_CASTS) return null;
            if (clearLine(eye, candidate.point())) return candidate.point();
        }
        return null;
    }

    //air on all six sides out to WALL_ESCAPE_OPEN_RADIUS: the arms of a cross, as the lava escape asks it
    private boolean openAir(BlockPos pos) {
        if (!passable(pos)) return false;
        for (Direction direction : Direction.values()) {
            for (int i = 1; i <= WALL_ESCAPE_OPEN_RADIUS; i++) {
                if (!passable(pos.offset(direction, i))) return false;
            }
        }
        return true;
    }

    private boolean passable(BlockPos pos) {
        BlockState state = mc.world.getBlockState(pos);
        return state.getCollisionShape(mc.world, pos).isEmpty() && state.getFluidState().isEmpty();
    }

    //nothing solid and no fluid on the line: a glide ends in water and burns in lava
    private boolean clearLine(Vec3d from, Vec3d to) {
        return mc.world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.ANY, mc.player))
            .getType() == HitResult.Type.MISS;
    }

    //the yaw and pitch the turn holds: at the pocket, the pitch kept within WALL_ESCAPE_MAX_PITCH; back
    //the way it came, level
    private void aimWallTurn() {
        if (wallTurnTarget == null) {
            mc.player.setYaw(wallTurnYaw);
            if (mc.player.getPitch() > -5) mc.player.setPitch(-5);
            return;
        }

        Vec3d to = wallTurnTarget.subtract(mc.player.getEyePos());
        wallTurnYaw = (float) MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(to.z, to.x)) - 90);
        float pitch = (float) -Math.toDegrees(Math.atan2(to.y, Math.hypot(to.x, to.z)));
        mc.player.setYaw(wallTurnYaw);
        mc.player.setPitch(MathHelper.clamp(pitch, -WALL_ESCAPE_MAX_PITCH, WALL_ESCAPE_MAX_PITCH));
    }

    /**
     * Every tick, ahead of everything: a wall hit while gliding -- the damage taken, not the wall seen
     * coming, which auto-timer only slows down for -- glides the account at the furthest pocket of open
     * air it has a clear line to, for wall-turn-seconds or until it gets there; with none, the elytra
     * comes off for a moment to kill the boost. True while the turn has the account.
     */
    boolean tickWallTurn() {
        String type = pendingHurtType;
        pendingHurtType = null;

        //landing for the wall walk: no more turns, which would ask for the flight again
        if (type != null && !wallWalkPending && mc.player.isGliding()
            && (type.equals("flyIntoWall") || (mc.player.horizontalCollision && !type.equals("lava") && !type.equals("inFire")))) {
            startWallTurn(type);
        }

        if (!wallTurnRunning()) return false;

        if (wingsShutTicksLeft > 0) {
            wingsShutTicksLeft--;
            if (reequipElytraInTicks > 0) reequipElytraInTicks--;
            if (reequipElytraInTicks == 0) {
                reequipElytraInTicks = -1;
                putElytraBack();
            }
            if (mc.player.isOnGround() || wingsShutTicksLeft == 0) {
                putElytraBack();
                wingsShutTicksLeft = 0;
                endWallTurn(mc.player.isOnGround() ? "landed with the wings shut" : "boost burnt out");
                return false;
            }
            return true;
        }

        if (!mc.player.isGliding()) {
            endWallTurn("landed");
            return false;
        }

        wallTurnTicksLeft--;
        aimWallTurn();

        if (wallTurnTarget != null && mc.player.getEyePos().distanceTo(wallTurnTarget) < WALL_ESCAPE_ARRIVED) {
            endWallTurn("reached the open air");
            return false;
        }
        if (wallTurnTicksLeft == 0) {
            endWallTurn("turned away");
            return false;
        }
        return true;
    }

    private void putElytraBack() {
        if (elytraParkedSlot < 0) return;
        InvUtils.move().from(elytraParkedSlot).toArmor(2);
        elytraParkedSlot = -1;
    }

    /** The turn is over: the flight asked for again from here, facing away from the wall. */
    private void endWallTurn(String why) {
        wallTurnTicksLeft = 0;
        wingsShutTicksLeft = 0;
        reequipElytraInTicks = -1;
        wallTurnTarget = null;
        f.elytraGoal = null;
        f.intervalCounter = f.scanInterval.get();
        f.lastJumpAt = Integer.MIN_VALUE / 2;
        takeoffJumpTick = -1;

        if (f.goal != null && inNether() && mc.player.isGliding()) f.requestElytraFlight(f.goal);

        chat.debug("[TrailFollower] wall turn over (" + why + ") -- flying on" + (f.goal != null ? " to " + f.goal : ""));
    }

    private void startWallTurn(String type) {
        if (tooManyWallHits(type)) return;

        Vec3d v = mc.player.getVelocity();
        float backYaw = MathHelper.wrapDegrees(Math.hypot(v.x, v.z) > 0.05
            ? (float) -Math.toDegrees(Math.atan2(-v.x, -v.z))
            : mc.player.getYaw() + 180f);

        boolean again = tick() - lastWallHitTick < 20 * 10;
        lastWallHitTick = tick();

        Pathing.cancel();
        TrailFollower.setPressed(mc.options.jumpKey, false);

        Vec3d escape = pickWallEscapePoint();
        if (escape == null) {
            int slot = freeMainSlot();
            if (slot >= 0 && mc.player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
                InvUtils.move().fromArmor(2).to(slot);
                elytraParkedSlot = slot;
                reequipElytraInTicks = REEQUIP_AFTER_TICKS;
                wingsShutTicksLeft = WINGS_SHUT_TICKS;
                chat.important("[TrailFollower] hit a wall in the air (" + type + ") at " + mc.player.getBlockPos().toShortString()
                    + " with no clear way out -- wings off for " + (WINGS_SHUT_TICKS / 20.0) + " s to kill the boost");
                HighwayScanAddon.LOG.info("TrailFollower: wall hit ({}) at {}, walled in: elytra parked in slot {} to cancel the boost", type, mc.player.getBlockPos().toShortString(), slot);
                return;
            }
        }

        //at the pocket; with none and nowhere to park the elytra, back the way it came, the one way known to be air
        wallTurnTarget = escape;
        wallTurnYaw = backYaw;
        wallTurnTicksLeft = Math.max(1, (int) Math.round(f.wallTurnSeconds.get() * 20));
        aimWallTurn();

        String where = escape == null
            ? "no open air in reach -- gliding back the way it came on yaw " + Math.round(wallTurnYaw)
            : "gliding at open air " + BlockPos.ofFloored(escape).toShortString() + " (" + Math.round(mc.player.getEyePos().distanceTo(escape))
                + " blocks, yaw " + Math.round(wallTurnYaw) + ", pitch " + Math.round(mc.player.getPitch()) + ")";
        chat.important("[TrailFollower] hit a wall in the air (" + type + ") at " + mc.player.getBlockPos().toShortString()
            + " -- " + where + (again ? ", the second wall within 10 s" : ""));
        HighwayScanAddon.LOG.info("TrailFollower: wall hit ({}) at {}, {}{}", type, mc.player.getBlockPos().toShortString(), where, again ? ", second within 10 s" : "");
    }

    //--- the wall walk ---------------------------------------------------------------------------------

    //the ticks of the wall hits in the last WALL_HITS_WINDOW_TICKS; this many of them land the account
    private final ArrayDeque<Integer> wallHits = new ArrayDeque<>();
    private static final int WALL_HITS_FOR_WALK = 6;
    private static final int WALL_HITS_WINDOW_TICKS = 20 * 10;
    //a walk asked for, waiting for the ground; the point the walk under way is sent to
    private boolean wallWalkPending = false;
    private Vec3d wallWalkTarget = null;
    private static final double WALL_WALK_ARRIVED = 3;

    /**
     * The hit counted; true when it is one too many and the account lands for the wall walk instead of
     * turning. Nether only: Baritone's flight is the one held off till landing, not the overworld's Pitch40.
     */
    private boolean tooManyWallHits(String type) {
        if (!inNether()) return false;
        wallHits.addLast(tick());
        while (!wallHits.isEmpty() && tick() - wallHits.peekFirst() > WALL_HITS_WINDOW_TICKS) wallHits.pollFirst();
        if (wallHits.size() < WALL_HITS_FOR_WALK) return false;

        int hits = wallHits.size();
        wallHits.clear();
        wallWalkPending = true;
        lastWallHitTick = tick();

        Pathing.cancel();
        TrailFollower.setPressed(mc.options.jumpKey, false);
        f.elytraGoal = null;
        f.elytraHeldTillLanded = true;

        chat.important("[TrailFollower] hit a wall in the air (" + type + ") at " + mc.player.getBlockPos().toShortString() + ", "
            + hits + " walls within " + (WALL_HITS_WINDOW_TICKS / 20) + " s -- no more flying for now: landing to walk "
            + f.wallWalkDistance.get() + " blocks towards " + escapeTowards());
        HighwayScanAddon.LOG.info("TrailFollower: {} wall hits within {} s at {} -- landing for the wall walk", hits, WALL_HITS_WINDOW_TICKS / 20, mc.player.getBlockPos().toShortString());
        return true;
    }

    /**
     * Every tick: a wall walk asked for starts once the account is on the ground with nothing else
     * working on it; till then the flight stays held off, a glide left to come down. The lava escape
     * has the account before this is reached, so a fall into lava is escaped first.
     */
    void checkWallWalk() {
        if (!wallWalkPending) return;

        if (!mc.player.isOnGround()) {
            if (mc.player.isGliding() && !f.elytraHeldTillLanded) {
                Pathing.cancel();
                f.elytraGoal = null;
                f.elytraHeldTillLanded = true;
                chat.debug("[TrailFollower] the wall walk is still to come -- landing for it");
            }
            return;
        }
        if (walking || startWalkingNextTick || anyDigRunning() || gapEscapeTicks > 0) return;

        wallWalkPending = false;
        startWallWalk();
    }

    /** wall-walk-distance towards the goal, no further than the goal itself; it takes off where it ends. */
    private void startWallWalk() {
        ChunkPos towards = escapeTowards();
        double dx = towards.getCenterX() + 0.5 - mc.player.getX();
        double dz = towards.getCenterZ() + 0.5 - mc.player.getZ();
        double length = Math.hypot(dx, dz);
        double distance = Math.min(f.wallWalkDistance.get(), length);
        double x = length < 1 ? mc.player.getX() : mc.player.getX() + dx / length * distance;
        double z = length < 1 ? mc.player.getZ() : mc.player.getZ() + dz / length * distance;

        wallWalkTarget = new Vec3d(x, mc.player.getY(), z);
        walking = true;
        startWalkingNextTick = false;
        unstuckTakeoffSpot = null;
        ceilingWalkExtensions = 0;
        walkStartedAt = mc.player.getEntityPos();
        walkStartedTick = tick();
        f.intervalCounter = -f.unstuckWalkDuration.get();

        groundTheFlight();
        Pathing.cancel();

        chat.important("[TrailFollower] walking " + Math.round(distance) + " blocks towards " + towards + " (to "
            + (int) Math.floor(x) + ", " + (int) Math.floor(z) + ") before flying again");
        Pathing.pathTo(new Pathing.XZ((int) Math.floor(x), (int) Math.floor(z)));
    }

    private int freeMainSlot() {
        for (int i = 9; i < 36; i++) {
            if (mc.player.getInventory().getStack(i).isEmpty()) return i;
        }
        return -1;
    }

    //--- the hardstuck logoff -------------------------------------------------------------------------

    //one sample a second: where the account was (overworld scale) and whether the follower was
    //driving it then
    private record Sample(long time, double x, double z, boolean armed) {
    }

    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private int guardTicks = 0;

    /**
     * Every tick: once a second the position is sampled, and less ground covered than
     * short-window-distance in short-window-minutes, or long-window-distance in long-window-minutes,
     * while the follower was driving the account logs it off. True when it did.
     */
    boolean tickHardstuckGuard(boolean armed) {
        if (++guardTicks % 20 != 0) return false;

        if (!f.hardstuckGuard.get()) {
            samples.clear();
            return false;
        }

        long now = System.currentTimeMillis();
        double scale = inNether() ? 8 : 1;
        samples.addLast(new Sample(now, mc.player.getX() * scale, mc.player.getZ() * scale, armed));

        long longest = Math.max(f.shortWindowMinutes.get(), f.longWindowMinutes.get()) * 60_000L;
        while (!samples.isEmpty() && now - samples.peekFirst().time() > longest + 2000) samples.pollFirst();

        if (!armed) return false;

        String why = windowStuck(now, f.shortWindowMinutes.get() * 60_000L, f.shortDistance.get());
        if (why == null) why = windowStuck(now, f.longWindowMinutes.get() * 60_000L, f.longDistance.get());
        if (why == null) return false;

        samples.clear();
        f.disconnect("hardstuck: " + why);
        return true;
    }

    /**
     * Why the window counts as stuck, or null: the diagonal of the box its samples fit in under the
     * distance, the window fully covered, and the follower driving for at least nine tenths of it.
     */
    private String windowStuck(long now, long windowMs, int distance) {
        Sample first = null;
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        int total = 0;
        int unarmed = 0;

        for (Sample s : samples) {
            if (now - s.time() > windowMs) continue;
            if (first == null) first = s;

            total++;
            if (!s.armed()) unarmed++;

            minX = Math.min(minX, s.x());
            maxX = Math.max(maxX, s.x());
            minZ = Math.min(minZ, s.z());
            maxZ = Math.max(maxZ, s.z());
        }

        if (first == null || now - first.time() < windowMs - 1500) return null;
        if (unarmed * 10 > total) return null;

        double extent = Math.hypot(maxX - minX, maxZ - minZ);
        if (extent >= distance) return null;

        return String.format("covered only %.0f blocks (overworld scale) in the last %d min, under the %d-block limit", extent, windowMs / 60_000, distance);
    }
}
