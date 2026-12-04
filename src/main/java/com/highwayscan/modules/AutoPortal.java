package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.PersistentState;
import com.highwayscan.utils.ProjectileShield;
import com.highwayscan.utils.StateJson;
import com.google.gson.JsonObject;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.input.Input;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.GameMessageS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerActionResponseS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a nether portal where the account is, lights it and walks into it.
 *
 * On the ground the frame goes up offset-forward blocks ahead of the account, across its line of
 * sight. With something in the way it walks (Baritone) to the nearest spot within relocate-radius
 * where the frame fits; with no such spot, to the least obstructed one, and mines that clear. In the
 * air it brakes (the old midair-brake module, as constants), puts a block of obsidian two under its
 * feet and stands the frame up around itself on that block, mining whatever is in the way.
 *
 * The frame is twelve blocks of obsidian (thirteen with the midair base, OBSIDIAN_FOR_A_PORTAL); with
 * fewer than that the module switches itself off at once. Once the frame is checked complete the
 * inside is mined clear, the frame lit with flint and steel from the hotbar, and the account walks
 * into it and the module switches off. A change of dimension at any point is the job done.
 */
public class AutoPortal extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Integer> placeDelay = sgGeneral.add(new IntSetting.Builder()
        .name("place-delay")
        .description("Ticks between each obsidian placement.")
        .defaultValue(1)
        .sliderRange(1, 20)
        .build()
    );

    private final Setting<Integer> blocksPerTick = sgGeneral.add(new IntSetting.Builder()
        .name("blocks-per-tick")
        .description("How many blocks to place each tick.")
        .defaultValue(1)
        .sliderRange(1, 5)
        .build()
    );

    private final Setting<Boolean> render = sgGeneral.add(new BoolSetting.Builder()
        .name("render")
        .description("Renders the portal frame as it's being placed.")
        .defaultValue(true)
        .build()
    );

    private final Setting<ShapeMode> shapeMode = sgGeneral.add(new EnumSetting.Builder<ShapeMode>()
        .name("shape-mode")
        .description("How the box is rendered.")
        .defaultValue(ShapeMode.Both)
        .build()
    );

    private final Setting<SettingColor> sideColor = sgGeneral.add(new ColorSetting.Builder()
        .name("side-color")
        .defaultValue(new SettingColor(100, 100, 255, 10))
        .build()
    );

    private final Setting<SettingColor> lineColor = sgGeneral.add(new ColorSetting.Builder()
        .name("line-color")
        .defaultValue(new SettingColor(100, 100, 255, 255))
        .build()
    );

    private final Setting<Integer> offsetForward = sgGeneral.add(new IntSetting.Builder()
        .name("offsetForward")
        .description("How many blocks ahead of the account the frame is measured from, on the ground.")
        .defaultValue(2)
        .sliderRange(-5, 5)
        .build()
    );

    private final Setting<Integer> offsetY = sgGeneral.add(new IntSetting.Builder()
        .name("offsetY")
        .description("offsetY")
        .defaultValue(0)
        .sliderRange(-5, 5)
        .build()
    );

    private final Setting<Integer> checkDelay = sgGeneral.add(new IntSetting.Builder()
        .name("checkDelay")
        .description("Ticks to wait after the last frame block was placed before the frame is checked.")
        .defaultValue(0)
        .sliderRange(0, 50)
        .build()
    );

    private final Setting<Integer> relocateRadius = sgGeneral.add(new IntSetting.Builder()
        .name("relocate-radius")
        .description("On the ground, how far to look for somewhere the portal fits when the spot in front of the player is blocked.")
        .defaultValue(5)
        .min(0)
        .sliderRange(0, 16)
        .build()
    );

    private final Setting<Integer> midairTickDelay = sgGeneral.add(new IntSetting.Builder()
        .name("midair-tick-delay")
        .description("delay between actions")
        .defaultValue(4)
        .sliderRange(0, 10)
        .build()
    );

    //The regear's shield, shared: building a frame is a minute of standing still in the open,
    //with mobs about and the account's attention on the blocks -- see ProjectileShield.
    private final Setting<Boolean> blockProjectiles = sgGeneral.add(new BoolSetting.Builder()
        .name("block-projectiles")
        .description("Hold the build while anything is in the air on its way to the account, and put a block in its way -- the same shield the regear uses. Not with the obsidian the frame needs, and never on the frame itself.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Double> projectileRange = sgGeneral.add(new DoubleSetting.Builder()
        .name("projectile-range")
        .description("How far away a shot still counts, in blocks.")
        .defaultValue(24)
        .min(4)
        .sliderMax(64)
        .visible(blockProjectiles::get)
        .build()
    );

    private final Setting<Double> projectileMiss = sgGeneral.add(new DoubleSetting.Builder()
        .name("projectile-miss")
        .description("How near a shot has to pass the account to count as aimed at it, in blocks, measured against the line it is actually travelling along.")
        .defaultValue(1.5)
        .min(0.5)
        .sliderMax(8)
        .visible(blockProjectiles::get)
        .build()
    );

    private final ChatLog chat = ChatLog.both(this);

    private final ProjectileShield shield = new ProjectileShield("AutoPortal", chat);

    /** The obsidian a build takes: twelve for the frame and one for the block a midair build stands on. */
    public static final int OBSIDIAN_FOR_A_PORTAL = 13;

    //how far from the block it placed below itself a midair build may stand and still be a midair build
    private static final double MIDAIR_BASE_REACH = 4.5;

    //The midair brake (the old MidairBrake module, as AutoRegear has it): a steep pitch that kills
    //the glide's forward speed, the yaw turned towards the centre of the column the account is over,
    //and "stopped" once it has. The old module's settings, as constants: the horizontal speed below
    //which the account counts as stopped, the vertical one (signed: sinking is what the brake does,
    //this only catches an account still climbing), the pitch held, and the most yaw corrected a tick.
    private static final double BRAKE_STOPPED_HORIZONTAL = 0.08;
    private static final double BRAKE_STOPPED_VERTICAL = 0.15;
    private static final float BRAKE_PITCH = -80;
    private static final float BRAKE_TURN_PER_TICK = 45;

    //ticks since activation, never reset mid-run -- tickCounter below is a step delay that is
    private int ticksAlive = 0;
    //what has been said once this run
    private boolean saidNoObsidian = false;
    private boolean saidNoFlint = false;
    //the frame position last said to be in the way, so the mining is said once per block
    private BlockPos frameObstructionSaid = null;

    private List<BlockPos> portalBlocks = new ArrayList<>();
    private List<BlockPos> centerBlocks = new ArrayList<>();

    public AutoPortal() {
        super(HighwayScanAddon.CATEGORY, "auto-portal", "For the Base Hunter who has places to be.");
    }

    //Where the portal is being built once a spot has been picked out and walked to. Kept rather
    //than recomputed from the player's facing every tick, because baritone turns the player while
    //it walks: the facing on arrival is not the one the spot was checked against, and recomputing
    //from it would anchor the portal somewhere that was never looked at.
    private BlockPos plannedAnchor = null;
    private boolean plannedAxisX = true;

    //where the player is walking to, null when it is not going anywhere
    private BlockPos relocateTarget = null;

    private boolean saidNoSpot = false;

    //true once no fully clear spot exists within relocate-radius and the player has committed to
    //walking to the least-obstructed one instead: on arrival, obstructions there are mined out in
    //place rather than triggering another relocate search that would only fail the same way
    private boolean miningOnGroundFallback = false;

    //whether the last scan was refused because a frame block would have to go through the account,
    //and whether that has been said already this run
    private boolean blockedByPlayer = false;
    private boolean saidStandingInFrame = false;

    /**
     * Which way the portal frame runs for a given facing. The frame is built across the player's
     * line of sight, so facing north or south lays it out along x.
     */
    private boolean portalAxisIsX(Direction facing) {
        return facing == Direction.NORTH || facing == Direction.SOUTH;
    }

    /**
     * The block findPortalPlace measures its frame from, for a player standing at playerPos and
     * looking in the given direction: offset-forward blocks ahead of them.
     */
    private BlockPos portalAnchor(BlockPos playerPos, Direction facing) {
        int forward = offsetForward.get();

        if (facing == Direction.NORTH) return new BlockPos(playerPos.getX(), playerPos.getY(), playerPos.getZ() - forward);
        if (facing == Direction.SOUTH) return new BlockPos(playerPos.getX(), playerPos.getY(), playerPos.getZ() + forward);
        if (facing == Direction.EAST) return new BlockPos(playerPos.getX() + forward, playerPos.getY(), playerPos.getZ());

        return new BlockPos(playerPos.getX() - forward, playerPos.getY(), playerPos.getZ());
    }

    /**
     * Whether a block position is inside the account: the block its feet are in, or the one its head
     * is in. A frame block cannot go there -- a block whose shape covers a player is refused -- so a
     * frame that wants one cannot be built from where the account is standing.
     *
     * Only the frame is asked this. Standing inside the space the portal encloses is not a problem
     * but the whole idea: the midair build puts a block under its own feet and stands the frame up
     * around itself, and the walk at the end goes to the middle of it.
     */
    private boolean insidePlayer(BlockPos pos) {
        BlockPos feet = mc.player.getBlockPos();

        return pos.equals(feet) || pos.equals(feet.up());
    }

    /**
     * Whether a position falls inside the space the frame needs -- the same 4 by 5 region
     * findPortalPlace walks.
     */
    private boolean inPortalArea(BlockPos pos, BlockPos anchor, boolean xAxis) {
        if (pos.getY() < anchor.getY() || pos.getY() > anchor.getY() + 4) return false;

        if (xAxis) {
            return pos.getZ() == anchor.getZ()
                && pos.getX() >= anchor.getX() - 1 && pos.getX() <= anchor.getX() + 2;
        }

        return pos.getX() == anchor.getX()
            && pos.getZ() >= anchor.getZ() - 1 && pos.getZ() <= anchor.getZ() + 2;
    }

    //what a frame may be built through: air, or the obsidian already there
    private static boolean clearForFrame(Block block) {
        return block == Blocks.AIR || block == Blocks.CAVE_AIR || block == Blocks.OBSIDIAN;
    }

    /**
     * The blocks standing in the way of the frame: everything in the space it needs that is not
     * air or already obsidian. Empty means the portal fits as things are.
     *
     * This is the same test findPortalPlace makes before giving up, pulled out so the module can
     * see what is in the way instead of only that something is.
     */
    private List<BlockPos> portalObstructions(BlockPos anchor, boolean xAxis) {
        List<BlockPos> inTheWay = new ArrayList<>();

        int startY = anchor.getY();
        int endY = anchor.getY() + 4;

        int start = xAxis ? anchor.getX() - 1 : anchor.getZ() - 1;
        int end = xAxis ? anchor.getX() + 2 : anchor.getZ() + 2;

        for (int a = start; a <= end; a++) {
            for (int y = startY; y <= endY; y++) {
                BlockPos b = xAxis
                    ? new BlockPos(a, y, anchor.getZ())
                    : new BlockPos(anchor.getX(), y, a);

                if (!clearForFrame(mc.world.getBlockState(b).getBlock())) inTheWay.add(b);
            }
        }

        return inTheWay;
    }

    /**
     * Somewhere within relocate-radius the player can stand and have the portal fit, or null.
     *
     * Returns the position to stand in and leaves the anchor it was checked against in
     * plannedAnchor/plannedAxisX -- see the comment on those.
     */
    private BlockPos findClearSpotNearby(Direction facing) {
        BlockPos from = mc.player.getBlockPos();
        int radius = relocateRadius.get();
        boolean xAxis = portalAxisIsX(facing);

        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                //a step up or down is still within reach on foot; anything more is a different
                //place rather than the same one shifted along
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos stand = from.add(dx, dy, dz);

                    double distance = stand.getSquaredDistance(from);
                    if (distance > radius * radius || distance >= bestDistance) continue;

                    if (!canStandAt(stand)) continue;

                    BlockPos anchor = portalAnchor(stand, facing);
                    if (!portalObstructions(anchor, xAxis).isEmpty()) continue;

                    //standing inside the frame would leave the player walled in by its own build
                    if (inPortalArea(stand, anchor, xAxis) || inPortalArea(stand.up(), anchor, xAxis)) continue;

                    best = stand;
                    bestDistance = distance;
                    plannedAnchor = anchor;
                    plannedAxisX = xAxis;
                }
            }
        }

        return best;
    }

    /**
     * Fallback for when findClearSpotNearby finds nothing: the same search, but instead of
     * requiring zero obstructions it tracks whichever standable spot within relocate-radius has
     * the fewest (ties broken by distance). Returns null only if no position in range is even
     * standable.
     */
    private BlockPos findLeastObstructedSpotNearby(Direction facing) {
        BlockPos from = mc.player.getBlockPos();
        int radius = relocateRadius.get();
        boolean xAxis = portalAxisIsX(facing);

        BlockPos best = null;
        int bestObstructionCount = Integer.MAX_VALUE;
        double bestDistance = Double.MAX_VALUE;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos stand = from.add(dx, dy, dz);

                    double distance = stand.getSquaredDistance(from);
                    if (distance > radius * radius) continue;

                    if (!canStandAt(stand)) continue;

                    BlockPos anchor = portalAnchor(stand, facing);

                    //standing inside the frame would leave the player walled in by its own build
                    if (inPortalArea(stand, anchor, xAxis) || inPortalArea(stand.up(), anchor, xAxis)) continue;

                    int obstructionCount = portalObstructions(anchor, xAxis).size();

                    if (obstructionCount > bestObstructionCount) continue;
                    if (obstructionCount == bestObstructionCount && distance >= bestDistance) continue;

                    best = stand;
                    bestObstructionCount = obstructionCount;
                    bestDistance = distance;
                    plannedAnchor = anchor;
                    plannedAxisX = xAxis;
                }
            }
        }

        return best;
    }

    private boolean canStandAt(BlockPos pos) {
        return mc.world.getBlockState(pos).isReplaceable()
            && mc.world.getBlockState(pos.up()).isReplaceable()
            && !mc.world.getBlockState(pos.down()).isReplaceable();
    }

    /**
     * Lays out a frame measured from bp: tries the slab along x first when xAxis is true, along z
     * first otherwise, then the other one. Fills the frame blocks (returned) and the six it encloses,
     * and sets portalPlaceFound; returns null when neither slab is clear of everything but air and
     * obsidian, or a frame block would have to go through the account.
     */
    public List<BlockPos> findPortalPlace(BlockPos bp, boolean xAxis) {
        portalBlocks = new ArrayList<>();
        centerBlocks = new ArrayList<>();

        blockedByPlayer = false;
        boolean noneFound;

        if (xAxis) {
            noneFound = !scanSlab(bp, true);
            if (noneFound) noneFound = !scanSlab(bp, false);
        } else {
            noneFound = !scanSlab(bp, false);
        }

        //the old scan ran the x slab once more after both of the above, whichever came first
        if (noneFound) noneFound = !scanSlab(bp, true);

        if (noneFound) {
            //Otherwise this is a silent stall: nothing is in the way, so the relocating never runs,
            //and the frame is refused here every tick with nothing said about it.
            if (blockedByPlayer && !saidStandingInFrame) {
                say("the frame wants a block where the account is standing -- moving, or an offset-forward, would clear it.");
                saidStandingInFrame = true;
            }

            return null;
        }

        portalPlaceFound = true;
        return portalBlocks;
    }

    /**
     * One slab of findPortalPlace: the 4 by 5 region from bp along x (alongX) or z, column by column
     * and bottom to top in each. Its edge, less two opposite corners, goes into portalBlocks, the rest
     * into centerBlocks. False, with both lists emptied, at the first block that is neither air nor
     * obsidian, or the first frame block inside the account.
     */
    private boolean scanSlab(BlockPos bp, boolean alongX) {
        int startA = (alongX ? bp.getX() : bp.getZ()) - 1;
        int endA = (alongX ? bp.getX() : bp.getZ()) + 2;
        int startY = bp.getY();
        int endY = bp.getY() + 4;

        for (int a = startA; a <= endA; a++) {
            for (int y = startY; y <= endY; y++) {
                BlockPos b = alongX ? new BlockPos(a, y, bp.getZ()) : new BlockPos(bp.getX(), y, a);

                //centerBlocks has to go with it: this pass has already added interior positions and
                //a later pass appends to the same list
                if (!clearForFrame(mc.world.getBlockState(b).getBlock())) {
                    portalBlocks = new ArrayList<>();
                    centerBlocks = new ArrayList<>();
                    return false;
                }

                if (a == startA || a == endA || y == startY || y == endY) {
                    if (!((a == startA && y == startY) || (a == endA && y == endY))) {
                        if (insidePlayer(b)) {
                            portalBlocks = new ArrayList<>();
                            centerBlocks = new ArrayList<>();
                            blockedByPlayer = true;
                            return false;
                        }
                        portalBlocks.add(b);
                    }
                } else {
                    centerBlocks.add(b);
                }
            }
        }

        return true;
    }

    public boolean portalPlaceFound = false;
    public boolean started = false;
    public boolean doneBuilding = false;
    public boolean checkNext = false;
    public boolean midairPortal = false;
    public boolean ignited = false;
    public int blockIndex;
    public BlockPos startPos;
    public int midairStep = 0;

    @Override
    public void onActivate() {
        if (!Pathing.require(this, chat)) return;

        midairStep = 0;
        portalPlaceFound = false;
        started = true;
        plannedAnchor = null;
        relocateTarget = null;
        saidNoSpot = false;
        saidStandingInFrame = false;
        miningOnGroundFallback = false;
        checkNext = true;
        startPos = mc.player.getBlockPos();
        midairPortal = false;
        echestPos = null;
        blockIndex = 0;
        tickCounter = 0;
        doneBuilding = false;
        ignited = false;
        lastDimension = PlayerUtils.getDimension();
        ticksAlive = 0;
        shield.reset();
        saidNoObsidian = false;
        saidNoFlint = false;
        descendSaid = false;
        placedAt.clear();
        igniteAttempts = 0;
        insideSaid = null;
        step("on at " + startPos.toShortString() + " in the " + lastDimension + ", " + (mc.player.isOnGround() ? "on the ground" : "midair")
            + ", obsidian " + InvUtils.find(Items.OBSIDIAN).count() + ", flint and steel " + (InvUtils.findInHotbar(Items.FLINT_AND_STEEL).found() ? "in the hotbar" : "NOT in the hotbar"));
        selectObsidianInHotbar();
    }

    //--- across a disconnect -------------------------------------------------------------------------

    /** What {@link PersistentState} keeps of a build: where its frame goes. Null when off. */
    public JsonObject saveState() {
        if (!isActive()) return null;

        JsonObject o = new JsonObject();
        StateJson.put(o, "startPos", startPos);
        StateJson.put(o, "anchor", plannedAnchor);
        o.addProperty("axisX", plannedAxisX);
        o.addProperty("mining", miningOnGroundFallback);
        if (midairPortal) StateJson.put(o, "midairBase", echestPos);
        return o;
    }

    /**
     * Back from a disconnect: the same frame built on, not another one beside it. In another dimension
     * the portal has done its job, and a portal already lit here is walked into. Anywhere else than
     * where it was building it builds from where it is. Says what was picked up, or null.
     */
    public String resumeState(JsonObject o, boolean sameDimension, boolean samePlace) {
        if (!sameDimension) {
            toggle();
            return "auto-portal's portal has done its job -- off";
        }
        if (!samePlace) return null;

        BlockPos anchor = StateJson.blockPos(o, "anchor");
        BlockPos base = StateJson.blockPos(o, "midairBase");
        BlockPos measuredFrom = base != null ? base : anchor;

        if (measuredFrom != null) {
            for (BlockPos pos : BlockPos.iterateOutwards(measuredFrom, 4, 5, 4)) {
                if (mc.world.getBlockState(pos).getBlock() != Blocks.NETHER_PORTAL) continue;

                BlockPos lit = pos.toImmutable();
                if (mc.world.getBlockState(mc.player.getBlockPos()).getBlock() != Blocks.NETHER_PORTAL) Pathing.pathTo(new Pathing.Block(lit));
                toggle();
                return "auto-portal's portal at " + lit.toShortString() + " is lit -- walking in";
            }
        }

        //part of the obsidian is in the frame by now, so the count before the first block is past
        ticksAlive = 1;

        if (base != null && mc.world.getBlockState(base).getBlock() == Blocks.OBSIDIAN) {
            echestPos = base;
            midairPortal = true;
            midairStep = 2;
        } else if (anchor != null) {
            plannedAnchor = anchor;
            plannedAxisX = StateJson.bool(o, "axisX");
            miningOnGroundFallback = StateJson.bool(o, "mining");
        } else {
            return null;
        }

        BlockPos start = StateJson.blockPos(o, "startPos");
        if (start != null) startPos = start;
        return "auto-portal builds on at " + (midairPortal ? base : anchor).toShortString();
    }

    /** clear-state: the build is ended. Says so, or null with none under way. */
    public String clearBuild() {
        if (!isActive()) return null;
        if (mc.player != null) Pathing.cancel();
        toggle();
        return "auto-portal off";
    }

    //--- the midair brake --------------------------------------------------------------------------

    /** Whether the brake has the account slow enough to place the block under it. */
    private boolean brakeStopped() {
        Vec3d velocity = mc.player.getVelocity();
        return Math.hypot(velocity.x, velocity.z) < BRAKE_STOPPED_HORIZONTAL && velocity.y < BRAKE_STOPPED_VERTICAL;
    }

    /**
     * The brake's attitude, held every tick (not on the step's tick delay, or the aim cannot follow
     * the drift): the given pitch, and the yaw turned towards the centre of the block column the
     * account is over by at most BRAKE_TURN_PER_TICK. Math.floor, not a remainder, for the column:
     * these accounts work at negative coordinates, where a remainder measures from the wrong edge.
     */
    private void holdBrake(float pitch) {
        mc.player.setPitch(pitch);

        double toCentreX = Math.floor(mc.player.getX()) + 0.5 - mc.player.getX();
        double toCentreZ = Math.floor(mc.player.getZ()) + 0.5 - mc.player.getZ();

        //dead centre: no direction to aim in
        if (Math.abs(toCentreX) < 1e-4 && Math.abs(toCentreZ) < 1e-4) return;

        float targetYaw = (float) Math.toDegrees(Math.atan2(-toCentreX, toCentreZ));
        float correction = MathHelper.wrapDegrees(targetYaw - mc.player.getYaw());
        if (Math.abs(correction) > BRAKE_TURN_PER_TICK) correction = Math.copySign(BRAKE_TURN_PER_TICK, correction);

        mc.player.setYaw(mc.player.getYaw() + correction);
    }

    //brake midair until stopped
    private boolean regearStep0() {
        if (brakeStopped()) {
            midairStep = 1;
            return true;
        }
        return false;
    }

    private BlockPos echestPos;

    /**
     * Once slow enough, place the block to stand on below.
     *
     * Nothing here says this is a midair build until there is a block down to build from: saying it
     * first left the module claiming a midair portal with nothing to measure one from whenever there
     * was no obsidian to place -- every login, since the inventory arrives a moment after the world.
     */
    private boolean regearStep1() {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (stack.getItem() != Items.OBSIDIAN) continue;

            mc.player.setPitch(90);

            InvUtils.move().from(i).toHotbar(3);
            InvUtils.swap(3, true);

            BlockPos pos = mc.player.getBlockPos().down(2);
            BlockHitResult bhr = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);

            //the block is going down, so from here on this is a midair build measured from it
            echestPos = pos;
            midairPortal = true;
            startPos = mc.player.getBlockPos();

            //the air-place: into the offhand, placed from there against the spot itself, and back
            mc.player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ORIGIN, Direction.DOWN));
            mc.interactionManager.sendSequencedPacket(mc.world, sequence -> new PlayerInteractBlockC2SPacket(Hand.OFF_HAND, bhr, sequence));
            mc.player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ORIGIN, Direction.DOWN));
            mc.player.swingHand(Hand.MAIN_HAND);

            step("midair: placing the block to build from at " + pos.toShortString());
            midairStep = 2;

            return true;
        }

        if (!saidNoObsidian) {
            saidNoObsidian = true;
            say("no obsidian in the inventory -- nothing to place the block to build from");
        }
        return false;
    }

    @Override
    public void onDeactivate() {
        portalPlaceFound = false;
        started = false;

        if (mc.player != null) releaseCenteringKeys();
        centeringTicks = 0;
    }

    //How near the middle of the block counts as on it, and how long to spend getting there before
    //building anyway -- a block against a wall is one the account cannot get to the middle of.
    private static final double CENTER_TOLERANCE = 0.12;
    private static final int CENTER_TIMEOUT_TICKS = 40;

    private int centeringTicks = 0;

    /**
     * Shuffles the account into the middle of the block it is standing on, and says when it is
     * there.
     *
     * Everything about a frame is measured from the block the account stands on and the direction it
     * faces: a frame measured from the edge of a block is a frame one block over from where the
     * obsidian under the account's feet is.
     *
     * The yaw the brake holds is the one pointing at the middle of the column, so from there forward
     * is the way to it. Sneaking, because the block the midair build is standing on is one block
     * wide and a walk would step straight off it.
     */
    private boolean centeredOnBlock() {
        double offX = Math.floor(mc.player.getX()) + 0.5 - mc.player.getX();
        double offZ = Math.floor(mc.player.getZ()) + 0.5 - mc.player.getZ();

        if (Math.hypot(offX, offZ) <= CENTER_TOLERANCE) {
            releaseCenteringKeys();
            centeringTicks = 0;

            return true;
        }

        if (++centeringTicks > CENTER_TIMEOUT_TICKS) {
            step("cannot get to the middle of this block -- building from where it is.");

            releaseCenteringKeys();
            centeringTicks = 0;

            return true;
        }

        //the pitch it already has: nothing here is braking, it is walking
        holdBrake(mc.player.getPitch());

        setPressed(mc.options.sneakKey, true);
        setPressed(mc.options.forwardKey, true);

        return false;
    }

    private void releaseCenteringKeys() {
        setPressed(mc.options.forwardKey, false);
        setPressed(mc.options.sneakKey, false);
    }

    private void setPressed(KeyBinding key, boolean pressed) {
        key.setPressed(pressed);
        Input.setKeyState(key, pressed);
    }

    private int tickCounter = 0;

    private Dimension lastDimension;

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null) return;

        //only just joined: where the frame was going comes first
        if (PersistentState.holding()) return;

        ticksAlive = ticksAlive + 1;

        //A change of dimension is the job done, whatever state the build is in: a build begun in the
        //overworld must not go on in the nether against overworld coordinates after somebody else's
        //portal took the account through.
        if (ticksAlive > 1 && PlayerUtils.getDimension() != lastDimension) {
            say("arrived in the " + PlayerUtils.getDimension() + " -- the portal did its job");
            this.toggle();
            return;
        }

        //nothing to build with: a frame is twelve blocks and the midair base one more
        if (ticksAlive == 1 && InvUtils.find(Items.OBSIDIAN).count() < OBSIDIAN_FOR_A_PORTAL) {
            say("only " + InvUtils.find(Items.OBSIDIAN).count() + " obsidian, a portal needs " + OBSIDIAN_FOR_A_PORTAL + " -- not building");
            this.toggle();
            return;
        }

        tickCounter = tickCounter + 1;

        if (!mc.player.isOnGround() && !doneBuilding) {
            //The brake's aim is held every tick, unlike the step dispatch below which only runs one
            //tick in every midair-tick-delay.
            //too near the top of the world for the frame: down first -- see descendingForBuildLimit()
            if (descendingForBuildLimit()) return;
            if (midairStep == 0) holdBrake(BRAKE_PITCH);

            if (tickCounter > midairTickDelay.get()) {
                tickCounter = 0;
                if (midairStep == 0) regearStep0();
                else if (midairStep == 1) regearStep1();
            }

            return;
        }

        if (!started) return;

        //A shot on the way owns the tick -- see ProjectileShield. Only on the ground: midair the
        //brake and the block below come first, and there is nothing to place a shield against.
        if (blockProjectiles.get() && shield.hold(ticksAlive, projectileRange.get(), projectileMiss.get(),
            this::frameBlock, this::goodShieldBlock)) return;

        //Standing in the middle of the block before anything is measured from it -- see
        //centeredOnBlock(). Not once the frame is up, because from there the account is walking
        //into it, and not while baritone is walking it to the spot either: the keys this holds
        //would be two things steering one account.
        if (!doneBuilding && !Pathing.isPathing() && !centeredOnBlock()) return;

        //No base block down and the account on the ground: the frame is measured from where it
        //stands now, not from where it was switched on.
        if (!midairPortal && !doneBuilding && plannedAnchor == null && relocateTarget == null && mc.player.isOnGround()) {
            startPos = mc.player.getBlockPos();
        }

        BlockPos playerPos = startPos;

        /*
         * Whether there is still a frame to work out. A finished one is not looked for again, and a
         * lit one cannot be: the six blocks it encloses are nether portal, which is neither air nor
         * obsidian, so the scan would throw away the plan it is holding and portalObstructions would
         * report the portal itself as something standing in the way of a portal.
         */
        boolean planning = !doneBuilding;

        if (!midairPortal) {
            //Still on the way to a spot that fits: nothing to build until the player gets there.
            if (relocateTarget != null) {
                if (!mc.player.getBlockPos().isWithinDistance(relocateTarget, 1.5)) return;

                //arrived -- build from here, and let baritone go
                startPos = mc.player.getBlockPos();
                playerPos = startPos;
                relocateTarget = null;
                Pathing.cancel();
            }

            Direction facing = mc.player.getHorizontalFacing();

            boolean xAxis = plannedAnchor != null ? plannedAxisX : portalAxisIsX(facing);
            BlockPos anchor = plannedAnchor != null ? plannedAnchor : portalAnchor(playerPos, facing);

            //On the ground the frame cannot be dug out from under the player's own feet at the
            //CURRENT spot, and mining it away would drop them into the hole they are trying to
            //build in. So if anything is in the way here, the answer is to build somewhere else:
            //walk to the nearest spot within relocate-radius where it fits and start again from
            //there. Once there though, mining is fine -- canStandAt() already guaranteed solid
            //footing under that spot specifically, and the frame obstructions are elsewhere.
            if (planning && !portalObstructions(anchor, xAxis).isEmpty()) {
                if (miningOnGroundFallback) {
                    //already walked to the least-obstructed spot available because no fully
                    //clear one exists in range -- dig it out instead of searching again
                    List<BlockPos> inTheWay = portalObstructions(anchor, xAxis);
                    selectPickaxeInHotbar();
                    BlockUtils.breakBlock(inTheWay.get(0), true);
                    return;
                }

                //whatever was planned is not usable, so look again from where the player is
                plannedAnchor = null;

                BlockPos spot = findClearSpotNearby(facing);

                if (spot == null) {
                    spot = findLeastObstructedSpotNearby(facing);
                    miningOnGroundFallback = spot != null;
                }

                if (spot == null) {
                    if (!saidNoSpot) {
                        say("no room for a portal within " + relocateRadius.get() + " blocks");
                        saidNoSpot = true;
                    }
                    return;
                }

                saidNoSpot = false;
                relocateTarget = spot;

                step(miningOnGroundFallback
                    ? "no clear spot in range, walking to the least-obstructed one at " + spot.toShortString() + " to mine it out"
                    : "spot blocked, walking to " + spot.toShortString());

                Pathing.pathTo(new Pathing.Block(spot));

                return;
            }

            //obstructions are gone (mining finished, or there never were any) -- obsidian has to
            //be back in hand before findPortalPlace can place any of it
            if (miningOnGroundFallback) {
                selectObsidianInHotbar();
                miningOnGroundFallback = false;
            }

            if (planning) findPortalPlace(anchor, xAxis);
        } else {
            //Without the block from step 1 there is nothing to measure a frame from, so whatever
            //set this, it was not a midair build.
            if (echestPos == null) {
                midairPortal = false;
                return;
            }

            //On the ground and out of reach of the block it put down -- the brake let it drift, or
            //the block went into a hillside and the account slid off -- this is a ground build from
            //here, not a midair one round a block it cannot touch.
            if (mc.player.isOnGround() && !mc.player.getBlockPos().isWithinDistance(echestPos, MIDAIR_BASE_REACH)) {
                step("on the ground " + (int) Math.sqrt(mc.player.getBlockPos().getSquaredDistance(echestPos))
                    + " blocks from the block it placed -- building from here instead");
                midairPortal = false;
                midairStep = 0;
                echestPos = null;
                plannedAnchor = null;
                relocateTarget = null;
                miningOnGroundFallback = false;
                portalPlaceFound = false;
                startPos = mc.player.getBlockPos();
                return;
            }

            //Midair the portal stands on the single block placed below the player in step 1, so
            //there is nowhere to walk to and nothing underfoot to fall into: anything in the way
            //is simply mined out, one block at a time, and the build carries on once it is clear.
            List<BlockPos> inTheWay = planning ? portalObstructions(echestPos, true) : new ArrayList<>();

            if (!inTheWay.isEmpty()) {
                //obsidian mines obsidian at bare-hand speed; a pickaxe is faster and, at high
                //enough tiers, the only thing that drops it at all
                selectPickaxeInHotbar();
                BlockUtils.breakBlock(inTheWay.get(0), true);
                return;
            }

            //mining is done (or was never needed this pass) -- obsidian has to be back in hand
            //before findPortalPlace can place any of it
            selectObsidianInHotbar();
            if (planning) findPortalPlace(echestPos, true);
        }

        if (!portalPlaceFound) return;

        if (tickCounter <= placeDelay.get()) return;
        tickCounter = 0;

        if (PlayerUtils.getDimension() != lastDimension) {
            say("arrived in the " + PlayerUtils.getDimension() + " -- the portal did its job");
            this.toggle();
            return;
        }

        boolean inNetherPortal = mc.world.getBlockState(mc.player.getBlockPos()).getBlock() == Blocks.NETHER_PORTAL;

        //An empty list means one of two things: nothing has been worked out yet, or there is
        //nothing left to place. Only the first is a reason to stop -- the check pass leaves the
        //list holding whatever is still missing, so a frame that is finished leaves it empty.
        if (portalBlocks.isEmpty() && !doneBuilding) return;

        //Standing in a portal is a reason not to go on building one, and no reason at all to
        //stop once one is built: the branch below is written for arriving in it.
        if (inNetherPortal && !doneBuilding) return;

        //check finished
        if (checkNext) {
            doneBuilding = true;
            checkNext = false;

            ArrayList<BlockPos> newBlockList = new ArrayList<>();

            for (BlockPos p : portalBlocks) {
                if (mc.world.getBlockState(p).getBlock() != Blocks.OBSIDIAN) {
                    blockIndex = 0;
                    doneBuilding = false;
                    newBlockList.add(p);
                }
            }

            portalBlocks = newBlockList;
            if (portalBlocks.isEmpty()) log("frame check: every block is obsidian");
            else log("frame check: " + portalBlocks.size() + " blocks still missing -- placing again");
        } else if (!doneBuilding && blockIndex == portalBlocks.size()) {
            checkNext = true;
            tickCounter = -checkDelay.get();
            return;
        }

        if (doneBuilding) ignite(inNetherPortal);
        else placeNext();
    }

    /**
     * The frame is complete: mine its inside clear, light it, and once it is lit walk into it and
     * switch off.
     */
    private void ignite(boolean inNetherPortal) {
        //a completed scan always leaves the 2 by 3 interior in here; anything shorter
        //means the scan bailed part way, and there is nothing to ignite or walk into
        if (centerBlocks.size() < 6) return;

        //any of the six it encloses rather than the last one on the list: one block of the
        //interior being portal is the portal being lit
        ignited = false;

        for (BlockPos inside : centerBlocks) {
            if (mc.world.getBlockState(inside).getBlock() == Blocks.NETHER_PORTAL) {
                ignited = true;
                break;
            }
        }

        if (ignited) {
            if (!inNetherPortal) Pathing.pathTo(new Pathing.Block(centerBlocks.get(0)));

            //the portal is lit; baritone keeps walking it there on its own from the goal above (or
            //it's already standing in the portal). Everything else is done.
            say("portal lit, walking into it at " + centerBlocks.get(0).toShortString() + " -- switching off");
            this.toggle();
            return;
        }

        //A frame lights only round an inside of air. Anything else in there -- a surplus block of
        //the frame's own, gravel, a mob's doing -- is mined out first.
        BlockPos filled = null;
        for (BlockPos inside : centerBlocks) {
            if (!mc.world.getBlockState(inside).isAir()) {
                filled = inside;
                break;
            }
        }
        if (filled != null) {
            if (!filled.equals(insideSaid)) {
                insideSaid = filled;
                step("the frame's inside is not clear: " + mc.world.getBlockState(filled).getBlock().getName().getString() + " at " + filled.toShortString() + " -- mining it out before lighting");
            }
            selectPickaxeInHotbar();
            BlockUtils.breakBlock(filled, true);
            return;
        }

        //Too many strikes with nothing lit: the plan is wrong in a way this cannot see (a frame the
        //server sees differently, a block it will not take), so it is thrown away and made again
        //from where the account stands.
        if (igniteAttempts >= MAX_IGNITE_ATTEMPTS) {
            say("lit " + igniteAttempts + " times and no portal came of it -- planning again from here");
            igniteAttempts = 0;
            plannedAnchor = null;
            portalPlaceFound = false;
            portalBlocks = new ArrayList<>();
            centerBlocks = new ArrayList<>();
            blockIndex = 0;
            checkNext = true;
            doneBuilding = false;
            placedAt.clear();
            startPos = mc.player.getBlockPos();
            return;
        }

        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getStack(i).getItem() != Items.FLINT_AND_STEEL) continue;

            InvUtils.swap(i, false);

            BlockPos firePos = centerBlocks.get(0).up();
            BlockHitResult fireHit = new BlockHitResult(Vec3d.ofCenter(firePos), Direction.UP, firePos, false);

            //The server lights a portal only across the axis the account faces through: from where
            //it looks it takes the frame to run crosswise. So it is turned to look through the frame.
            faceThroughFrame();

            mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, fireHit);
            mc.player.swingHand(Hand.MAIN_HAND);
            igniteAttempts = igniteAttempts + 1;
            if (igniteAttempts == 1) step("frame complete, lighting it at " + firePos.toShortString());
            else log("lighting it at " + firePos.toShortString() + " (attempt " + igniteAttempts + ")");

            ignited = true;
            break;
        }

        if (!ignited && !saidNoFlint) {
            saidNoFlint = true;
            say("frame complete but no flint and steel in the hotbar -- cannot light it");
        }
    }

    /** The next frame block: mined clear if something is in it, else obsidian placed there. */
    private void placeNext() {
        BlockPos pos = portalBlocks.get(blockIndex);

        //a frame block out of reach is a plan made from somewhere the account no longer is;
        //placing at it only ever earns an acknowledgement. Plan again from here.
        if (!mc.player.canInteractWithBlockAt(pos, 1)) {
            step("frame block " + pos.toShortString() + " is out of reach from " + mc.player.getBlockPos().toShortString() + " -- planning again from here");
            plannedAnchor = null;
            portalPlaceFound = false;
            portalBlocks = new ArrayList<>();
            centerBlocks = new ArrayList<>();
            blockIndex = 0;
            checkNext = true;
            midairPortal = false;
            startPos = mc.player.getBlockPos();
            return;
        }

        if (mc.world.getBlockState(pos).getBlock() != Blocks.OBSIDIAN) {
            //Ground where the frame goes is mined out first, as the frame's inside is: obsidian
            //cannot go where soul soil is, and the frame check would find the block missing forever.
            BlockState inTheFrame = mc.world.getBlockState(pos);
            if (!inTheFrame.isReplaceable()) {
                if (!pos.equals(frameObstructionSaid)) {
                    frameObstructionSaid = pos;
                    step("frame block " + pos.toShortString() + " is " + inTheFrame.getBlock().getName().getString() + " -- mining it out first");
                }
                selectPickaxeInHotbar();
                BlockUtils.breakBlock(pos, true);
                return;
            }

            //Through Meteor's placer, which clicks a neighbour's face towards pos and refuses a pos
            //that is not replaceable: a raw click on pos itself put the block ON pos whenever the
            //server already had obsidian there, and a frame with obsidian inside never lights. A
            //position is also left alone for PLACE_SETTLE_TICKS after a placement, time for the
            //server's answer to arrive before it is judged missing.
            Integer sentAt = placedAt.get(pos);
            if (sentAt == null || ticksAlive - sentAt >= PLACE_SETTLE_TICKS) {
                FindItemResult obsidian = InvUtils.findInHotbar(Items.OBSIDIAN);
                if (!obsidian.found()) {
                    //in the inventory but not the hotbar: bring a stack down, the way the midair
                    //step does, rather than stand there saying so
                    FindItemResult anywhere = InvUtils.find(Items.OBSIDIAN);
                    if (anywhere.found()) {
                        log("obsidian is in the inventory but not the hotbar -- moving a stack to hotbar slot 3");
                        InvUtils.move().from(anywhere.slot()).toHotbar(3);
                    } else if (!saidNoObsidian) {
                        saidNoObsidian = true;
                        say("no obsidian in the inventory for the frame");
                    }
                } else {
                    log("placing obsidian " + (blockIndex + 1) + " of " + portalBlocks.size() + " at " + pos.toShortString());
                    if (BlockUtils.place(pos, obsidian, true, 50, true, true, true)) {
                        placedAt.put(pos, ticksAlive);
                    } else {
                        log("no way to place at " + pos.toShortString() + " yet (nothing beside it, or something in it)");
                    }
                }
            }
        }

        blockIndex = blockIndex + 1;
    }

    //--- the build limit ---------------------------------------------------------------------------

    //The frame findPortalPlace() lays out stands on the base block's row and the four rows above it,
    //and a midair build puts that base block two below the account's feet (regearStep1). So the
    //feet have to be at least this far under the world's top block for every frame block to be
    //placeable, plus a block of margin.
    private static final int FRAME_ROWS_ABOVE_BASE = 4;
    private static final int MIDAIR_BASE_DEPTH = 2;
    private static final int BUILD_LIMIT_MARGIN = 1;
    //the pitch dived at while losing the height -- steep enough to lose blocks quickly, not a stall
    private static final float DESCENT_PITCH = 35f;
    private boolean descendSaid = false;

    //the highest the feet may be for the frame to fit under the build limit (320 in the overworld
    //makes this 316)
    private int highestBuildFeetY() {
        return mc.world.getTopYInclusive() - FRAME_ROWS_ABOVE_BASE + MIDAIR_BASE_DEPTH - BUILD_LIMIT_MARGIN;
    }

    /**
     * Whether the account is too near the top of the world for a midair frame, and if so, the dive
     * that fixes it: nothing is placed, the brake's hold is skipped, and the account glides down at
     * DESCENT_PITCH until the frame fits, then brakes again from scratch.
     */
    private boolean descendingForBuildLimit() {
        int limit = highestBuildFeetY();
        if (mc.player.getBlockY() <= limit) {
            if (descendSaid) {
                descendSaid = false;
                log("down to y " + mc.player.getBlockY() + ", the frame fits under the build limit -- braking again");
            }
            return false;
        }
        if (!descendSaid) {
            descendSaid = true;
            step("too near the build limit for a frame at y " + mc.player.getBlockY() + " (feet at " + limit + " or lower needed) -- descending first");
        }
        midairStep = 0;
        mc.player.setPitch(DESCENT_PITCH);
        return true;
    }

    //--- the frame's blocks and its lighting -----------------------------------------------------

    //when each frame position was last placed at (ticksAlive), and how long one is left alone after
    private final Map<BlockPos, Integer> placedAt = new HashMap<>();
    private static final int PLACE_SETTLE_TICKS = 20;
    //strikes with the flint and steel this frame, and how many before the plan is given up
    private int igniteAttempts = 0;
    private static final int MAX_IGNITE_ATTEMPTS = 20;
    //the inside block last said to be in the way
    private BlockPos insideSaid = null;

    //Turns the account to look through the frame: along x for a frame that runs along z (plannedAxisX
    //false), along z for one that runs along x -- towards the frame's plane from where it stands.
    private void faceThroughFrame() {
        if (plannedAnchor == null || mc.player == null) return;
        float yaw;
        if (plannedAxisX) {
            //the frame's plane is z = anchor.z; look across it
            yaw = plannedAnchor.getZ() + 0.5 > mc.player.getZ() ? 0f : 180f;
        } else {
            //the plane is x = anchor.x; +x is yaw -90, -x is yaw 90
            yaw = plannedAnchor.getX() + 0.5 > mc.player.getX() ? -90f : 90f;
        }
        mc.player.setYaw(yaw);
        mc.player.setPitch(0f);
    }

    //--- what the module says and what the server answers -------------------------------------------

    //what matters (warnings, the outcome): log-important, and the game log
    private void say(String message) {
        chat.important("AutoPortal: " + message);
        HighwayScanAddon.LOG.info("AutoPortal: {}", message);
    }

    //a routine step: log-debug, and the game log
    private void step(String message) {
        chat.debug("AutoPortal: " + message);
        HighwayScanAddon.LOG.info("AutoPortal: {}", message);
    }

    //a line for the game log only: the per-block detail
    private void log(String message) {
        HighwayScanAddon.LOG.info("AutoPortal: {}", message);
    }

    //the frame, its inside and the block the midair build stands on: not somewhere for a shield
    private boolean frameBlock(BlockPos pos) {
        return portalBlocks.contains(pos) || centerBlocks.contains(pos) || pos.equals(echestPos);
    }

    //any block in the hotbar that is neither a shulker box nor the obsidian the frame is made of
    private boolean goodShieldBlock(ItemStack stack) {
        return ProjectileShield.notAShulker(stack) && stack.getItem() != Items.OBSIDIAN;
    }

    /**
     * Where the build stands, for a state line. "off" when the module is off.
     */
    public String phase() {
        if (!isActive()) return "off";
        if (ignited) return "ignited";
        if (doneBuilding) return "built";
        if (!started) return "searching";
        if (mc.player != null && !mc.player.isOnGround() && midairStep < 2) return midairStep == 0 ? "midair braking" : "midair base block";
        if (relocateTarget != null) return "walking to spot " + relocateTarget.toShortString();
        if (miningOnGroundFallback) return "mining the spot clear";
        if (!portalPlaceFound) return "planning";
        return "placing " + Math.min(blockIndex, portalBlocks.size()) + "/" + portalBlocks.size();
    }

    /**
     * What the server answers while a portal is being built, written to the game log: on a headless
     * client the only place to see why a block did not go down or the portal did not light. On the
     * network thread, so it only reads packets -- and the lists it reads are the main thread's, so a
     * change under its feet is caught rather than thrown.
     */
    @EventHandler
    private void onReceivePacket(PacketEvent.Receive event) {
        if (!isActive()) return;
        try {
            if (event.packet instanceof PlayerPositionLookS2CPacket p) {
                Vec3d to = p.change().position();
                log("server moved the player to " + to.x + " " + to.y + " " + to.z + " (teleport " + p.teleportId() + ", relative " + p.relatives() + ")");
            } else if (event.packet instanceof PlayerActionResponseS2CPacket p) {
                log("server acknowledged action " + p.sequence());
            } else if (event.packet instanceof BlockUpdateS2CPacket p && frameBlock(p.getPos())) {
                log("block at " + p.getPos().toShortString() + " is " + p.getState());
            } else if (event.packet instanceof GameMessageS2CPacket p && !p.overlay()) {
                log("server says: " + p.content().getString());
            }
        } catch (RuntimeException e) {
            //the frame lists moved under the read; the next packet logs fine
        }
    }

    //true if a pickaxe was found in the hotbar and selected. Obsidian mines obsidian at bare-hand
    //speed and won't drop at all without one -- if none is carried, mining just falls back to
    //whatever was already selected.
    private boolean selectPickaxeInHotbar() {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getStack(i).isIn(ItemTags.PICKAXES)) {
                InvUtils.swap(i, false);
                return true;
            }
        }
        return false;
    }

    //obsidian back in hand from the hotbar -- on activation, and once mining an obstruction is
    //done, so obsidian is in hand before findPortalPlace places any
    private void selectObsidianInHotbar() {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getStack(i).getItem() == Items.OBSIDIAN) {
                InvUtils.swap(i, false);
                break;
            }
        }
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (!render.get()) return;
        //the frame blocks still to place: blockIndex is how far the build has got
        for (int i = blockIndex; i < portalBlocks.size(); i++) {
            BlockPos pos = portalBlocks.get(i);
            event.renderer.box(pos, sideColor.get(), lineColor.get(), shapeMode.get(), 0);
        }
    }
}
