package com.highwayscan.modules;

import com.google.gson.JsonObject;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.TrailGoals;
import com.highwayscan.data.TravelRoute;
import com.highwayscan.modules.elytrafly.AddonElytraFly;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.Heading;
import com.highwayscan.utils.PersistentState;
import com.highwayscan.utils.StateJson;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;

import java.util.List;

/**
 * Gets the account from where it is to goal-x / goal-z in goal-dimension by the cheapest way there
 * is, and switches itself off on arrival. The old addon's Travel.
 *
 * The route is {@link TravelRoute}'s: every way of covering ground priced per overworld block -- a
 * nether highway, the open nether, the overworld -- and a flat price per portal, so a short errand
 * does not go through the nether for the sake of it. It comes out as legs, each handed to what
 * already knows how to do it:
 *
 *  - PORTAL: auto-portal builds one where the account stands and walks in. A portal comes out eight
 *    times nearer to or further from the origin, which is what the route is planned around.
 *  - OPEN in the nether: trail-follower flies to the leg's end, which it takes as its goal over its
 *    mode the way it takes the website's goal (see {@link #flightGoal}). A flight that gets no nearer
 *    for 30 s is walked instead (Baritone).
 *  - OPEN in the overworld: Baritone walks it. A portal can come out underground, and the walk climbs
 *    out where trail-follower's takeoff would only look for headroom.
 *  - HIGHWAY: onto the road at its standing height (addon-elytra-fly's y-level + 1), walked there
 *    from off it, then addon-elytra-fly rides it in Bounce along the leg. Its own stuck detector puts
 *    the account back on the road when the ride stalls.
 *
 * Started by switching it on, or by a website goal with Travel here, which fills the goal settings.
 * The modules it drives are switched off when a leg does not need them, and what it switched on is
 * switched off again when it ends; nothing is put back the way it was before.
 */
public class Travel extends Module {
    public enum GoalDimension { Overworld, Nether }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgCosts = settings.createGroup("Costs");

    public final Setting<Integer> goalX = sgGeneral.add(new IntSetting.Builder()
        .name("goal-x")
        .description("Where to travel to: x in the blocks of goal-dimension.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<Integer> goalZ = sgGeneral.add(new IntSetting.Builder()
        .name("goal-z")
        .description("Where to travel to: z in the blocks of goal-dimension.")
        .defaultValue(0)
        .sliderRange(-30_000_000, 30_000_000)
        .build()
    );

    public final Setting<GoalDimension> goalDimension = sgGeneral.add(new EnumSetting.Builder<GoalDimension>()
        .name("goal-dimension")
        .description("The dimension the goal is in.")
        .defaultValue(GoalDimension.Overworld)
        .build()
    );

    private final Setting<Double> highwayCost = sgCosts.add(new DoubleSetting.Builder()
        .name("highway-cost")
        .description("What a nether highway costs per overworld block of ground covered.")
        .defaultValue(1)
        .min(0.01)
        .sliderRange(0.1, 20)
        .build()
    );

    private final Setting<Double> netherCost = sgCosts.add(new DoubleSetting.Builder()
        .name("nether-cost")
        .description("What the open nether costs per overworld block of ground covered.")
        .defaultValue(3)
        .min(0.01)
        .sliderRange(0.1, 20)
        .build()
    );

    private final Setting<Double> overworldCost = sgCosts.add(new DoubleSetting.Builder()
        .name("overworld-cost")
        .description("What the overworld costs per block covered.")
        .defaultValue(12)
        .min(0.01)
        .sliderRange(0.1, 50)
        .build()
    );

    private final Setting<Double> portalCost = sgCosts.add(new DoubleSetting.Builder()
        .name("portal-cost")
        .description("What one change of dimension costs, in the same units: building the portal, lighting it and going through. This keeps short trips out of the nether -- at the default costs the line sits around three hundred blocks.")
        .defaultValue(1500)
        .min(0)
        .sliderRange(0, 20000)
        .build()
    );

    private final Setting<Boolean> useHighways = sgCosts.add(new BoolSetting.Builder()
        .name("use-highways")
        .description("Ride the nether highways where they are worth riding. Off: every nether leg crosses open ground.")
        .defaultValue(true)
        .build()
    );

    private final ChatLog chat = ChatLog.both(this);

    //how near the end of a leg, and the goal itself, counts as there (blocks, in the leg's dimension)
    private static final int LEG_TOLERANCE = 64;
    private static final int GOAL_TOLERANCE = 24;
    //how long auto-portal gets before it is started again, the dimension unchanged and it off
    private static final int PORTAL_RETRY_TICKS = 20 * 30;
    //how far sideways from a road's centre line still counts as at the road: no flight over to it is
    //planned from there, a flight over to it ends there, and the walk onto it aims at its nearest point
    private static final int NEAR_HIGHWAY = 96;
    //at about the road's standing height: this far under it, this far over it and this far beside its
    //centre line still count as on the road
    private static final int ON_ROAD_BELOW = 2;
    private static final int ON_ROAD_ABOVE = 24;
    private static final double ROAD_LATERAL = 3.0;
    //a walk that stopped short is asked for again after this long; this many walks onto a road that end
    //off it have the leg flown in the open instead
    private static final int WALK_RETRY_TICKS = 100;
    private static final int MAX_WALK_UP_FAILURES = 2;
    //an open flight that gets this much no nearer in this long is walked instead
    private static final int OPEN_STALL_TICKS = 20 * 30;
    private static final double OPEN_PROGRESS_BLOCKS = 16;
    //the last leg: within this many times the goal tolerance and no nearer for this long is arrived --
    //the flight circles a goal rather than stopping on it
    private static final int NEAR_GOAL_FACTOR = 3;
    private static final double NEAR_GOAL_PROGRESS = 4;
    private static final int NEAR_GOAL_SETTLE_TICKS = 20 * 30;

    public Travel() {
        super(HighwayScanAddon.CATEGORY, "travel", "Gets the account to goal-x / goal-z the cheapest way: portals, the nether highways and the open nether, priced against each other and then covered leg by leg.");
    }

    public static Travel get() {
        return Modules.get().get(Travel.class);
    }

    //--- what is being travelled -------------------------------------------------------------------

    private List<TravelRoute.Leg> legs = null;
    private int legIndex = 0;
    private boolean finalLegAdded = false;
    private boolean closeEnough = false;

    //what this module switched on, to be switched off again when it is done with it
    private boolean followerSwitchedOn = false;
    private boolean eflySwitchedOn = false;

    //the leg end trail-follower is flying to, or null
    private ChunkPos flying = null;

    //a Baritone walk under way for this leg, and how long one that ended short has been waited on
    private boolean walking = false;
    private int walkRetryTicks = 0;
    private int walkUpFailures = 0;
    private int roadlessLegIndex = -1;

    private int portalWaitTicks = 0;
    private int portalTries = 0;

    private int ridingLegIndex = -1;
    private Heading rideHeading = null;

    private int openLegIndex = -1;
    private double openBestDistance = Double.MAX_VALUE;
    private int openBestTick = 0;
    private int openStalls = 0;

    private int nearLegIndex = -1;
    private double bestGoalDistance = Double.MAX_VALUE;
    private int bestGoalTick = 0;

    //better-auto-log's coord-log armed for a website goal with logOffInput, once in the goal's dimension
    private boolean logOffArmed = false;

    private int ticks = 0;
    private boolean leavingWorld = false;
    //the world left with the module on: the next onActivate is Meteor's at the join, and what this
    //module had switched on is still its to switch off
    private boolean rejoining = false;

    /**
     * A website goal with Travel here: the goal settings set, and the travel started afresh from here.
     * The end is not travelled to -- it is said so and nothing starts.
     */
    public String startTravel(int x, int z, Dimension dimension) {
        if (dimension != Dimension.Overworld && dimension != Dimension.Nether) return "travel does not go to the " + dimension;

        goalX.set(x);
        goalZ.set(z);
        goalDimension.set(dimension == Dimension.Nether ? GoalDimension.Nether : GoalDimension.Overworld);

        if (isActive()) toggle();
        toggle();
        return "travelling to " + x + " " + z + " in the " + dimension;
    }

    /**
     * Switched on by hand, by a website goal, and by Meteor again on every world join while on: the
     * route is planned afresh from wherever the account is, once the world has come in.
     */
    @Override
    public void onActivate() {
        boolean rejoin = rejoining;
        rejoining = false;
        if (!rejoin) {
            followerSwitchedOn = false;
            eflySwitchedOn = false;
        }

        legs = null;
        legIndex = 0;
        finalLegAdded = false;
        closeEnough = false;
        flying = null;
        walking = false;
        walkRetryTicks = 0;
        walkUpFailures = 0;
        roadlessLegIndex = -1;
        portalWaitTicks = 0;
        portalTries = 0;
        ridingLegIndex = -1;
        rideHeading = null;
        openLegIndex = -1;
        nearLegIndex = -1;
        logOffArmed = false;
        leavingWorld = false;
    }

    //Meteor calls onDeactivate as a world is left too, ahead of switching the module back on in the next:
    //that is no reason to switch the other modules off, which Meteor deals with itself
    @EventHandler(priority = EventPriority.HIGHEST)
    private void onGameLeft(GameLeftEvent event) {
        leavingWorld = true;
    }

    @Override
    public void onDeactivate() {
        if (leavingWorld) {
            leavingWorld = false;
            rejoining = true;
            return;
        }
        release();
        legs = null;
    }

    /** What this module switched on goes off again, and a walk it asked for is called off. */
    private void release() {
        AddonElytraFly efly = AddonElytraFly.get();
        if (eflySwitchedOn && efly != null && efly.isActive()) efly.toggle();
        eflySwitchedOn = false;

        TrailFollower follower = TrailFollower.get();
        if (followerSwitchedOn && follower != null && follower.isActive()) follower.toggle();
        followerSwitchedOn = false;

        if (walking && mc.player != null) Pathing.cancel();
        walking = false;
        flying = null;
    }

    /** trail-follower: the end of the leg it is to fly to, over its mode and the website's goal, or null. */
    public ChunkPos flightGoal() {
        return isActive() ? flying : null;
    }

    /** clear-state: the travel ended. Says so, or null with none under way. */
    public String clearTravel() {
        if (!isActive()) return null;
        String was = "travel to " + goalX.get() + " " + goalZ.get() + " ended";
        toggle();
        return was;
    }

    //--- across a crash -----------------------------------------------------------------------------------

    /** What {@link PersistentState} keeps: the goal, for a restart that lost the settings. Null when off. */
    public JsonObject saveState() {
        if (!isActive()) return null;

        JsonObject o = new JsonObject();
        o.addProperty("x", goalX.get());
        o.addProperty("z", goalZ.get());
        o.addProperty("dimension", goalDimension.get().name());
        return o;
    }

    /** The goal back, when the settings lost it; the route is planned afresh either way. Says what was picked up, or null. */
    public String resumeState(JsonObject o) {
        if (!isActive()) return null;

        int x = StateJson.integer(o, "x", goalX.get());
        int z = StateJson.integer(o, "z", goalZ.get());
        GoalDimension dimension = StateJson.constant(o, "dimension", GoalDimension.class, goalDimension.get());
        if (x == goalX.get() && z == goalZ.get() && dimension == goalDimension.get()) return null;

        goalX.set(x);
        goalZ.set(z);
        goalDimension.set(dimension);
        legs = null;
        return "the travel to " + x + " " + z + " in the " + dimension;
    }

    //--- the route ----------------------------------------------------------------------------------------

    private void plan() {
        TravelRoute.Dim here = dimOf(PlayerUtils.getDimension());
        if (here == null) {
            chat.important("[Travel] nothing to route from the end -- travel does not go through it");
            toggle();
            return;
        }

        TravelRoute.Dim there = goalDimension.get() == GoalDimension.Nether ? TravelRoute.Dim.NETHER : TravelRoute.Dim.OVERWORLD;
        TravelRoute.Costs costs = new TravelRoute.Costs(highwayCost.get(), netherCost.get(), overworldCost.get(), portalCost.get());
        TravelRoute.Plan plan = TravelRoute.plan(mc.player.getX(), mc.player.getZ(), here, goalX.get(), goalZ.get(), there, costs, useHighways.get(), NEAR_HIGHWAY);

        legs = plan.legs;
        legIndex = 0;

        say("off to " + goalX.get() + " " + goalZ.get() + " in the " + goalDimension.get() + " the " + plan.what + " way, " + legs.size() + " legs, cost " + Math.round(plan.cost));
        if (plan.note != null) say("  " + plan.note);
        for (TravelRoute.Leg leg : legs) say("  " + leg.what + " -> " + Math.round(leg.x) + " " + Math.round(leg.z) + " (" + leg.dim + ")");
    }

    //--- leg by leg -----------------------------------------------------------------------------------------

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null) return;
        ticks++;

        //the login limbo, and the moment after a join before the modules have their state back
        if (PersistentState.holding()) return;

        if (legs == null) {
            plan();
            return;
        }

        if (legIndex >= legs.size()) {
            arrive();
            return;
        }

        armLogOffInGoalDimension();

        TravelRoute.Leg leg = legs.get(legIndex);

        if (legReached(leg)) {
            endLeg(leg);
            legIndex++;
            if (legIndex < legs.size()) say("leg done, next: " + legs.get(legIndex).what);
            return;
        }

        switch (leg.kind) {
            case PORTAL -> drivePortal(leg);
            case HIGHWAY -> driveHighway(leg);
            case OPEN -> driveOpen(leg);
        }
    }

    private void endLeg(TravelRoute.Leg leg) {
        if (walking) Pathing.cancel();
        walking = false;
        walkRetryTicks = 0;
        walkUpFailures = 0;
        portalWaitTicks = 0;
        portalTries = 0;
        flying = null;

        if (leg.kind == TravelRoute.LegKind.HIGHWAY) stopRide();
    }

    /**
     * Whether the leg is behind the account. A portal leg is over when the dimension has changed; the
     * rest within LEG_TOLERANCE of their end (GOAL_TOLERANCE for the last). A flight over to a road ends
     * at the road, where the walk onto it takes over; a ride ends past its end as well, which an account
     * a little off the centre line can fly by.
     */
    private boolean legReached(TravelRoute.Leg leg) {
        TravelRoute.Dim here = dimOf(PlayerUtils.getDimension());
        if (here == null) return false;

        if (leg.kind == TravelRoute.LegKind.PORTAL) return here == leg.dim;
        if (here != leg.dim) return false;

        boolean last = legIndex == legs.size() - 1;
        boolean toRoad = leg.kind == TravelRoute.LegKind.OPEN && !last && legs.get(legIndex + 1).kind == TravelRoute.LegKind.HIGHWAY;
        int tolerance = last ? GOAL_TOLERANCE : toRoad ? NEAR_HIGHWAY : LEG_TOLERANCE;

        double dx = leg.x - mc.player.getX();
        double dz = leg.z - mc.player.getZ();
        if (Math.hypot(dx, dz) <= tolerance) return true;

        if (leg.kind == TravelRoute.LegKind.HIGHWAY && ridingLegIndex == legIndex && rideHeading != null) {
            return dx * rideHeading.dx() + dz * rideHeading.dz() <= 0;
        }
        return false;
    }

    private void drivePortal(TravelRoute.Leg leg) {
        AutoPortal autoPortal = Modules.get().get(AutoPortal.class);

        //nothing flies off while the portal is built
        stopHunts();
        stopRide();
        if (walking) {
            Pathing.cancel();
            walking = false;
        }

        if (autoPortal.isActive()) {
            portalWaitTicks = 0;
            return;
        }

        //it switches itself off when it is done as well as when it gives up, and only the dimension
        //says which -- so one that did not take is started again after a wait
        if (portalTries > 0 && portalWaitTicks++ < PORTAL_RETRY_TICKS) return;

        portalWaitTicks = 0;
        portalTries++;
        say("building a portal " + (leg.dim == TravelRoute.Dim.NETHER ? "down" : "up") + (portalTries > 1 ? " (try " + portalTries + ")" : ""));
        autoPortal.toggle();
    }

    private void driveOpen(TravelRoute.Leg leg) {
        if (leg.dim == TravelRoute.Dim.OVERWORLD) {
            walkTo(new Pathing.XZ((int) Math.round(leg.x), (int) Math.round(leg.z)));
            return;
        }

        //a walk this leg fell back on owns it until it ends; then the flight gets another go
        if (walking) {
            if (Pathing.busy()) return;
            walking = false;
            openBestDistance = Double.MAX_VALUE;
        }

        double distance = Math.hypot(mc.player.getX() - leg.x, mc.player.getZ() - leg.z);
        if (openLegIndex != legIndex) {
            openLegIndex = legIndex;
            openBestDistance = Double.MAX_VALUE;
            openStalls = 0;
        }
        if (openBestDistance == Double.MAX_VALUE || distance < openBestDistance - OPEN_PROGRESS_BLOCKS) {
            openBestDistance = distance;
            openBestTick = ticks;
        } else if (ticks - openBestTick > OPEN_STALL_TICKS) {
            openStalls++;
            openBestDistance = distance;
            openBestTick = ticks;
            say("the flight got no nearer to " + Math.round(leg.x) + " " + Math.round(leg.z) + " in " + OPEN_STALL_TICKS / 20 + " s, "
                + Math.round(distance) + " blocks off (stall " + openStalls + " on this leg) -- walking instead");
            walkTo(new Pathing.XZ((int) Math.round(leg.x), (int) Math.round(leg.z)));
            return;
        }

        if (legIndex == legs.size() - 1 && settledNearGoal()) {
            say("within " + Math.round(bestGoalDistance) + " blocks of the goal and no nearer for " + NEAR_GOAL_SETTLE_TICKS / 20 + " s -- counting that as arrived");
            closeEnough = true;
            endLeg(leg);
            legIndex = legs.size();
            return;
        }

        flyTo(leg);
    }

    private boolean settledNearGoal() {
        if (nearLegIndex != legIndex) {
            nearLegIndex = legIndex;
            bestGoalDistance = Double.MAX_VALUE;
            bestGoalTick = ticks;
        }

        double distance = goalDistance();
        if (bestGoalDistance == Double.MAX_VALUE || distance < bestGoalDistance - NEAR_GOAL_PROGRESS) {
            bestGoalDistance = distance;
            bestGoalTick = ticks;
        }

        return bestGoalDistance <= GOAL_TOLERANCE * NEAR_GOAL_FACTOR && ticks - bestGoalTick > NEAR_GOAL_SETTLE_TICKS;
    }

    /**
     * A highway leg: onto the road first, walked there, if the account is off it; then ridden. A road
     * that could not be got onto in MAX_WALK_UP_FAILURES walks has the leg flown in the open instead.
     */
    private void driveHighway(TravelRoute.Leg leg) {
        //a walk under way owns the leg, the walk onto the road above all
        if (walking && Pathing.busy()) {
            walkRetryTicks = 0;
            return;
        }

        if (roadlessLegIndex == legIndex) {
            flyTo(leg);
            return;
        }

        if (offTheRoad()) {
            stopRide();

            //a walk that ended short is asked for again, not every tick
            if (walking && walkRetryTicks++ < WALK_RETRY_TICKS) return;
            walkRetryTicks = 0;

            if (walking && ++walkUpFailures >= MAX_WALK_UP_FAILURES) {
                walking = false;
                roadlessLegIndex = legIndex;
                say("could not get onto the road here in " + walkUpFailures + " walks -- flying this leg in the open instead");
                flyTo(leg);
                return;
            }
            walking = false;

            NetherHighways.Nearest nearest = NetherHighways.nearest(mc.player.getX(), mc.player.getZ());
            if (nearest != null && nearest.distance <= NEAR_HIGHWAY) {
                walkTo(new Pathing.Block(BlockPos.ofFloored(nearest.x, roadY(), nearest.z)));
            } else {
                walkTo(new Pathing.XZ((int) Math.round(leg.x), (int) Math.round(leg.z)));
            }
            return;
        }

        rideHighway(leg);
    }

    /** The height the account stands at on a road: addon-elytra-fly's y-level + 1, as highway-scan has it. */
    private int roadY() {
        AddonElytraFly efly = AddonElytraFly.get();
        return (efly == null ? 119 : efly.yLevel.get()) + 1;
    }

    /** Under the road's standing height, high above it, or at that height beside the road's centre line. */
    private boolean offTheRoad() {
        double y = mc.player.getY();
        int road = roadY();

        if (road - y > ON_ROAD_BELOW) return true;
        if (y - road > ON_ROAD_ABOVE) return true;

        //judged only near the ground: a ride over the road drifts about the tunnel
        if (y < road + ON_ROAD_BELOW) {
            NetherHighways.Nearest nearest = NetherHighways.nearest(mc.player.getX(), mc.player.getZ());
            return nearest != null && nearest.distance > ROAD_LATERAL;
        }
        return false;
    }

    /**
     * The ride: addon-elytra-fly in Bounce, heading along the leg. Baritone's elytra cannot fly a
     * highway tunnel, so trail-follower is off for it. The elytra wears on the ride with nobody else to
     * swap it: a worn one is swapped here for a fresh one from the inventory, and with none the account
     * logs off on the road.
     */
    private void rideHighway(TravelRoute.Leg leg) {
        if (walking) Pathing.cancel();
        walking = false;
        flying = null;
        stopHunts();

        if (!freshElytraOn()) {
            say("the elytra is spent and there is no fresh one -- logging off on the road at " + mc.player.getBlockPos().toShortString());
            RemoteFoundation.get().logOff("Travel", "elytra spent on the highway, no spare");
            toggle();
            return;
        }

        Heading heading = Heading.nearest(TrailGoals.yawTowards(leg.x - mc.player.getX(), leg.z - mc.player.getZ()));

        AddonElytraFly efly = AddonElytraFly.get();
        if (!efly.isActive()) {
            efly.flyAlong(heading);
            eflySwitchedOn = true;
        } else if (efly.travelDir.get() != heading) {
            efly.flyAlong(heading);
        }

        if (ridingLegIndex != legIndex) {
            ridingLegIndex = legIndex;
            rideHeading = heading;
            say("riding the highway " + heading + " towards " + Math.round(leg.x) + " " + Math.round(leg.z));
        }
    }

    private boolean freshElytraOn() {
        AutoRegear regear = Modules.get().get(AutoRegear.class);
        ItemStack worn = mc.player.getEquippedStack(EquipmentSlot.CHEST);
        boolean spent = worn.getItem() != Items.ELYTRA || regear != null && regear.wornOut(worn);
        return !spent || regear != null && regear.swapInFreshElytra();
    }

    private void stopRide() {
        AddonElytraFly efly = AddonElytraFly.get();
        if (eflySwitchedOn && efly != null && efly.isActive()) efly.toggle();
        eflySwitchedOn = false;
        ridingLegIndex = -1;
        rideHeading = null;
    }

    /**
     * An open nether leg: trail-follower on, flying to the leg's end as its goal. A change of goal is
     * decided on with its next tick rather than an interval later.
     */
    private void flyTo(TravelRoute.Leg leg) {
        if (walking) Pathing.cancel();
        walking = false;
        stopRide();

        HighwayScan hunt = Modules.get().get(HighwayScan.class);
        if (hunt.isActive()) hunt.toggle();

        TrailFollower follower = TrailFollower.get();
        ChunkPos target = new ChunkPos(BlockPos.ofFloored(leg.x, 0, leg.z));
        boolean changed = !target.equals(flying);
        flying = target;

        if (!follower.isActive()) {
            follower.toggle();
            followerSwitchedOn = true;
        } else if (changed && follower.intervalCounter >= 0) {
            follower.intervalCounter = follower.scanInterval.get();
        }
    }

    /** A Baritone walk, asked for once and left to run; the hunts and the ride stay out of its way. */
    private void walkTo(Pathing.Target target) {
        flying = null;
        stopHunts();
        stopRide();

        if (walking && Pathing.busy()) return;
        if (walking && walkRetryTicks++ < WALK_RETRY_TICKS) return;

        walking = true;
        walkRetryTicks = 0;
        chat.debug("[Travel] walking to " + target);
        Pathing.pathTo(target);
    }

    private void stopHunts() {
        HighwayScan hunt = Modules.get().get(HighwayScan.class);
        if (hunt.isActive()) hunt.toggle();

        TrailFollower follower = TrailFollower.get();
        if (follower.isActive()) follower.toggle();
        followerSwitchedOn = false;
    }

    /**
     * better-auto-log's coord-log for a website goal with logOffInput, armed once the account is in the
     * goal's dimension with no portal left to take: armed earlier, a coordinate of the goal crossed in
     * the other dimension would log it off on the way.
     */
    private void armLogOffInGoalDimension() {
        if (logOffArmed || PlayerUtils.getDimension() != dimension()) return;
        for (int i = legIndex; i < legs.size(); i++) if (legs.get(i).kind == TravelRoute.LegKind.PORTAL) return;

        logOffArmed = true;
        RemoteFoundation remote = RemoteFoundation.get();
        if (!remote.travelLogOff(goalX.get(), goalZ.get(), dimension())) return;

        String armed = BetterAutoLog.get().armForGoal(goalX.get(), goalZ.get(), true);
        if (armed != null) say(armed + " for the arrival");
    }

    private void arrive() {
        //the last portal did not come out where it should have: the way from here is planned afresh
        if (PlayerUtils.getDimension() != dimension()) {
            say("the route is done but the account is in the " + PlayerUtils.getDimension() + " -- planning again from here");
            legs = null;
            finalLegAdded = false;
            return;
        }

        //a portal comes out near the goal, not on it: what is left is covered the ordinary way, once
        if (!finalLegAdded && !atGoal()) {
            finalLegAdded = true;
            TravelRoute.Dim dim = dimOf(dimension());
            if (dim != null) {
                say("came out " + Math.round(goalDistance()) + " blocks off the goal -- covering the rest");
                legs.add(new TravelRoute.Leg(TravelRoute.LegKind.OPEN, dim, goalX.get(), goalZ.get(), "the last of the way to the goal"));
                return;
            }
        }

        say("arrived at " + goalX.get() + " " + goalZ.get() + " in the " + goalDimension.get());
        int x = goalX.get();
        int z = goalZ.get();
        Dimension dimension = dimension();

        toggle();

        //a website goal: reaching it starts the routine waiting for it
        RemoteFoundation.get().travelArrived(x, z, dimension);
    }

    private boolean atGoal() {
        return PlayerUtils.getDimension() == dimension() && (closeEnough || goalDistance() <= GOAL_TOLERANCE);
    }

    private double goalDistance() {
        return Math.hypot(goalX.get() - mc.player.getX(), goalZ.get() - mc.player.getZ());
    }

    private Dimension dimension() {
        return goalDimension.get() == GoalDimension.Nether ? Dimension.Nether : Dimension.Overworld;
    }

    private static TravelRoute.Dim dimOf(Dimension dimension) {
        if (dimension == Dimension.Overworld) return TravelRoute.Dim.OVERWORLD;
        if (dimension == Dimension.Nether) return TravelRoute.Dim.NETHER;
        return null;
    }

    private void say(String message) {
        chat.important("[Travel] " + message);
        HighwayScanAddon.LOG.info("Travel: {}", message);
    }
}
