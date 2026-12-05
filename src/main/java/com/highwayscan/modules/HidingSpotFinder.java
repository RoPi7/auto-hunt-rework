package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.modules.elytrafly.AddonElytraFly;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.PersistentState;
import com.highwayscan.utils.StateJson;
import com.google.gson.JsonObject;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.movement.elytrafly.ElytraFly;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.List;

/**
 * Parks the account somewhere nothing is likely to come looking.
 *
 * A spot qualifies when the ground around the chunk underfoot is spawnless -- area-analysis's spawn
 * sphere, which cannot spawn anything, so nobody passing by gets a mob-count reading off it. Asked
 * of the chunk directly rather than read off area-analysis's spawnless areas, since those are only
 * recorded on old-chunk trail centres and a hiding spot on newchunks is as good -- with nothing still flowing in
 * the chunks around it, and nothing still flowing on the account's own trail in the wider square. A
 * still-flowing chunk is the clearest mark a flight leaves behind: one near the spot is a trail
 * leading to it, and one on ground this account flew over is a trail it left itself.
 *
 * Found, the account brakes midair the way auto-regear does -- the glide left open and pitched
 * steeply up, so it trades its speed for height -- and logs off once it has come to a stop.
 *
 * The readings are area-analysis's spawnless areas and chunk-analysis's still-flowing chunks, so
 * this module switches both on with itself, and chunk-data-manager's record of the account's own
 * trail.
 */
public class HidingSpotFinder extends Module {
    public enum Shape {
        Diamond,
        Square
    }

    private enum Step {
        Watching,
        Braking
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Shape> shape = sgGeneral.add(new EnumSetting.Builder<Shape>()
        .name("shape")
        .description("The shape of the area around the spot that has to be free of still-flowing chunks: the diamond of chunks within the radius by Manhattan distance, or the square of them.")
        .defaultValue(Shape.Diamond)
        .build()
    );

    private final Setting<Integer> unfinishedRadius = sgGeneral.add(new IntSetting.Builder()
        .name("unfinished-radius")
        .description("How far around the spot, in chunks, there may be no still-flowing chunk at all.")
        .defaultValue(2)
        .min(0)
        .sliderMax(16)
        .build()
    );

    private final Setting<Integer> trailUnfinishedRadius = sgGeneral.add(new IntSetting.Builder()
        .name("trail-unfinished-radius")
        .description("How far around the spot, in chunks and always as a square, there may be no still-flowing chunk on ground this account has been over itself. Further out than the radius above, because a still-flowing chunk this account made is a trail pointing straight at where it went.")
        .defaultValue(6)
        .min(0)
        .sliderMax(32)
        .build()
    );

    private final Setting<Double> borderDistance = sgGeneral.add(new DoubleSetting.Builder()
        .name("border-distance")
        .description("How far inside its chunk, in blocks, the account has to be. On a border it loads the chunk on the other side as well, and sits in two chunks' worth of whatever comes looking.")
        .defaultValue(1)
        .min(0)
        .sliderMax(8)
        .build()
    );

    private final Setting<Boolean> stopTheHunt = sgGeneral.add(new BoolSetting.Builder()
        .name("stop-the-hunt")
        .description("Leave trail-follower off after the logoff -- its own stay-on-when-disconnected still has the last word. Off, trail-follower is back on for when the account comes back. Either way it is off while the account brakes and parks.")
        .defaultValue(true)
        .build()
    );

    //the routine steps on log-debug, the spot and the logoff on log-important
    private final ChatLog chat = ChatLog.both(this);

    //The midair brake, as auto-regear holds it: the glide left open at a steep pitch, which turns the
    //speed into height until there is none left, the yaw turned towards the middle of the chunk it
    //is hiding in, so what speed is left carries it there and away from the borders. Stopped means
    //slow enough sideways and no longer climbing.
    private static final double BRAKE_STOPPED_HORIZONTAL = 0.08;
    private static final double BRAKE_STOPPED_VERTICAL = 0.15;
    private static final float BRAKE_PITCH = -80;
    private static final float BRAKE_TURN_PER_TICK = 45;
    //this close to the chunk's middle there is no direction to turn to
    private static final double CENTRE_REACHED = 0.5;

    private Step step = Step.Watching;
    //the chunk the spot was found in, whose middle the brake steers for; null for wherever it is
    private ChunkPos parkChunk = null;
    private boolean followerWasOn = false;
    private boolean armNextTick = false;

    public HidingSpotFinder() {
        super(HighwayScanAddon.CATEGORY, "hiding-spot-finder", "Brakes midair over the middle of the chunk and logs off where nothing is likely to come looking.");
    }

    public static HidingSpotFinder get() {
        return Modules.get().get(HidingSpotFinder.class);
    }

    private ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    @Override
    public void onActivate() {
        step = Step.Watching;
        parkChunk = null;
        followerWasOn = false;
        //the modules it reads come on with the first tick, not from inside Meteor's world-join loop
        armNextTick = true;
    }

    //--- across a disconnect -------------------------------------------------------------------------------

    /** What {@link PersistentState} keeps: that the account was parking, and the follower off for it. Null otherwise. */
    public JsonObject saveState() {
        if (!isActive() || step == Step.Watching) return null;

        JsonObject o = new JsonObject();
        o.addProperty("step", step.name());
        o.addProperty("followerWasOn", followerWasOn);
        if (parkChunk != null) {
            o.addProperty("chunkX", parkChunk.x);
            o.addProperty("chunkZ", parkChunk.z);
        }
        return o;
    }

    /** Back from a disconnect in the middle of parking: parked from here. */
    public String resumeState(JsonObject o) {
        followerWasOn = StateJson.bool(o, "followerWasOn");
        parkChunk = o.has("chunkX") && o.has("chunkZ") ? new ChunkPos(o.get("chunkX").getAsInt(), o.get("chunkZ").getAsInt()) : null;
        TrailFollower follower = TrailFollower.get();
        if (follower != null && follower.isActive()) follower.toggle();

        step = Step.Braking;
        return "hiding-spot-finder goes on parking";
    }

    /** clear-state: no parking any more, the spots are watched for again. Says so, or null when it was not parking. */
    public String clearParking() {
        if (!isActive() || step == Step.Watching) return null;

        boolean followerOff = followerWasOn;
        step = Step.Watching;
        parkChunk = null;
        followerWasOn = false;
        return "hiding-spot-finder no longer parking" + (followerOff ? ", trail-follower left off" : "");
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null) return;
        if (PersistentState.holding()) return;

        if (armNextTick) {
            armNextTick = false;
            for (Class<? extends Module> type : List.of(ChunkDataManager.class, ChunkAnalysis.class, AreaAnalysis.class)) {
                Module module = Modules.get().get(type);
                if (module != null && !module.isActive()) {
                    module.toggle();
                    chat.debug("[HidingSpotFinder] switched " + module.name + " on: the readings come from it");
                }
            }
        }

        switch (step) {
            case Watching -> {
                if (!qualifies()) return;

                chat.important("[HidingSpotFinder] hiding spot at " + mc.player.getChunkPos() + " -- braking");

                //nothing else may steer while the account parks
                TrailFollower follower = TrailFollower.get();
                followerWasOn = follower != null && follower.isActive();
                if (followerWasOn) follower.toggle();

                stopSteering();
                parkChunk = mc.player.getChunkPos();
                step = Step.Braking;
            }

            case Braking -> {
                //every tick: the flights have their own ideas about where to go, and the aim has to
                //track the drift
                stopSteering();

                //not gliding -- standing, or falling with the wings shut -- there is no flight to brake
                if (!mc.player.isGliding()) {
                    logOff(mc.player.isOnGround() ? "Hiding spot reached" : "Hiding spot reached, falling");
                    return;
                }

                holdBrake();
                if (brakeStopped()) logOff("Hiding spot reached, braked in the air");
            }
        }
    }

    /** Whether the spot the account is at this moment is one to hide in, cheapest question first. */
    private boolean qualifies() {
        ChunkPos at = mc.player.getChunkPos();

        if (!insideChunk()) return false;
        AreaAnalysis area = AreaAnalysis.get();
        if (area == null || !Boolean.TRUE.equals(area.spawnSphereClear(at))) return false;
        if (anyUnfinished(at, unfinishedRadius.get(), shape.get() == Shape.Diamond, false)) return false;
        return !anyUnfinished(at, trailUnfinishedRadius.get(), false, true);
    }

    /** At least border-distance blocks inside its chunk on both axes, measured from the chunk's own start. */
    private boolean insideChunk() {
        ChunkPos at = mc.player.getChunkPos();

        double margin = borderDistance.get();
        double offsetX = mc.player.getX() - at.getStartX();
        double offsetZ = mc.player.getZ() - at.getStartZ();

        return offsetX >= margin && offsetX <= 16 - margin && offsetZ >= margin && offsetZ <= 16 - margin;
    }

    /**
     * Whether anything still flowing lies within radius chunks of this one -- the diamond of them or
     * the square, and either every such chunk or only the ones on ground this account has been over.
     */
    private boolean anyUnfinished(ChunkPos center, int radius, boolean diamond, boolean onlyOwnTrail) {
        ChunkDataManager chunkData = chunkData();

        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (diamond && Math.abs(x) + Math.abs(z) > radius) continue;

                ChunkPos chunk = new ChunkPos(center.x + x, center.z + z);
                if (chunkData.getUnfinishedChunk(chunk) <= 0) continue;
                if (onlyOwnTrail && chunkData.getOwnTrail(chunk) != 1) continue;

                return true;
            }
        }

        return false;
    }

    //nothing is braked out of a flight that is still being steered; the glide itself stays open,
    //since it is what the brake works with
    private void stopSteering() {
        Pathing.cancel();

        AddonElytraFly efly = Modules.get().get(AddonElytraFly.class);
        if (efly != null && efly.isActive()) efly.toggle();

        ElytraFly elytraFly = Modules.get().get(ElytraFly.class);
        if (elytraFly != null && elytraFly.isActive()) elytraFly.toggle();
    }

    private boolean brakeStopped() {
        Vec3d velocity = mc.player.getVelocity();
        return Math.hypot(velocity.x, velocity.z) < BRAKE_STOPPED_HORIZONTAL && velocity.y < BRAKE_STOPPED_VERTICAL;
    }

    private void holdBrake() {
        mc.player.setPitch(BRAKE_PITCH);

        ChunkPos chunk = parkChunk != null ? parkChunk : mc.player.getChunkPos();
        double toCentreX = chunk.getStartX() + 8.0 - mc.player.getX();
        double toCentreZ = chunk.getStartZ() + 8.0 - mc.player.getZ();
        if (Math.hypot(toCentreX, toCentreZ) < CENTRE_REACHED) return;

        float targetYaw = (float) Math.toDegrees(Math.atan2(-toCentreX, toCentreZ));
        float correction = MathHelper.wrapDegrees(targetYaw - mc.player.getYaw());
        if (Math.abs(correction) > BRAKE_TURN_PER_TICK) correction = Math.copySign(BRAKE_TURN_PER_TICK, correction);
        mc.player.setYaw(mc.player.getYaw() + correction);
    }

    /**
     * Off, and not back on by itself: the module switches off so that coming back to a spot that
     * still qualifies does not park the account all over again. The remote foundation records the
     * reason for the website and keeps AutoReconnect from bringing the account straight back.
     */
    private void logOff(String reason) {
        if (isActive()) toggle();

        //trail-follower back on for the next join unless the hunt is to stop, or its own setting keeps it on anyway
        TrailFollower follower = TrailFollower.get();
        if (followerWasOn && follower != null && !follower.isActive() && (!stopTheHunt.get() || follower.stayOnWhenDisconnected.get())) {
            follower.toggle();
        }
        followerWasOn = false;

        chat.important("[HidingSpotFinder] LOGOUT: " + reason);
        RemoteFoundation.get().logOff("HidingSpotFinder", reason);
    }
}
