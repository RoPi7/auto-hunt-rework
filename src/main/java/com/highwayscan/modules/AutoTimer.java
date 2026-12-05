package com.highwayscan.modules;

import com.highwayscan.utils.ChatLog;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.utils.ChunkLoading;
import com.highwayscan.utils.Obstacles;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.world.Timer;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/**
 * Slows the game clock down when the account is about to fly out of what the server has loaded, so
 * that flying outruns the server's chunk sending less. The measure is how far the nearest chunk
 * that is not loaded is: full speed while nothing unloaded is within sample-radius, and the speed
 * falls away as that ground gets nearer. A glide about to hit a wall is slowed down as well, and let
 * back up to speed over a second.
 */
public class AutoTimer extends Module {
    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    public final Setting<Boolean> breakOnRenderDist = sgGeneral.add(new BoolSetting.Builder()
        .name("on-nearing-unloaded")
        .description("Automatically adjust the timer speed when nearing unloaded chunks.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> sampleRadius = sgGeneral.add(new IntSetting.Builder()
        .name("sample-radius")
        .description("How far around the account, in chunks, to look for unloaded chunks. Keep it inside what the server actually sends, or the timer stays slowed down forever.")
        .defaultValue(14)
        .min(1)
        .sliderRange(1, 16)
        .build()
    );

    private final Setting<Double> fullSpeedRatio = sgGeneral.add(new DoubleSetting.Builder()
        .name("full-speed-ratio")
        .description("How far away the nearest unloaded chunk has to be, as a share of sample-radius, for the timer to run at normal speed. Below this the timer falls away on a curve -- see falloff.")
        .defaultValue(1.0)
        .sliderRange(0.1, 1)
        .min(0.01)
        .build()
    );

    private final Setting<Double> timerMin = sgGeneral.add(new DoubleSetting.Builder()
        .name("timer-min")
        .description("Min timer speed.")
        .defaultValue(0.1)
        .sliderRange(0.001, 1)
        .min(0.001)
        .build()
    );

    private final Setting<Double> factor = sgGeneral.add(new DoubleSetting.Builder()
        .name("factor")
        .description("What the timer drops to the moment unloaded chunks come nearer than full-speed-ratio, before the curve takes over. 1 starts the curve at normal speed; lower values take a step down first.")
        .defaultValue(1)
        .sliderRange(0.1, 1)
        .min(0.01)
        .build()
    );

    private final Setting<Double> falloff = sgGeneral.add(new DoubleSetting.Builder()
        .name("falloff")
        .description("How sharply the timer falls once unloaded chunks are nearer than full-speed-ratio, as the power the shortfall is raised to. 1 is a straight line, 2 quadratic, 3 and up fall away faster still.")
        .defaultValue(3)
        .sliderRange(1, 8)
        .min(1)
        .build()
    );

    private final Setting<Integer> fullSpeedHealth = sgGeneral.add(new IntSetting.Builder()
        .name("full-speed-at-health")
        .description("At or below this much health, and whenever in lava, the timer runs at full speed regardless, so AutoLog keeps up with the damage. Keep it above AutoLog's own health.")
        .defaultValue(12)
        .range(0, 20)
        .sliderRange(0, 20)
        .build()
    );

    private final Setting<Integer> joinGraceSeconds = sgGeneral.add(new IntSetting.Builder()
        .name("join-grace-seconds")
        .description("How long after joining a world the timer is left at full speed, whatever is loaded: right after a join the server is still sending the first chunks and slowing down cannot make them arrive any sooner. 0 switches the grace off.")
        .defaultValue(8)
        .min(0)
        .sliderRange(0, 120)
        .build()
    );

    private final Setting<Boolean> onNearingWall = sgGeneral.add(new BoolSetting.Builder()
        .name("on-nearing-wall")
        .description("Also slow down while gliding at a wall: from twenty ticks before the hit on (a second of flight; 40 blocks at 2 blocks a tick), in proportion to the ticks left, down to a quarter of full speed from five ticks before it. With the wall out of the way the speed comes back over one second.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> onServerBacklog = sgGeneral.add(new BoolSetting.Builder()
        .name("on-server-backlog")
        .description("Also slow down while the web map server has more than 20 uploaded regions still to draw, in proportion to how many: the map the account flies by stays current. Needs remote-foundation's region uploads.")
        .defaultValue(true)
        .build()
    );

    //how many regions the server may have waiting before the timer slows down for it
    private static final int SERVER_BACKLOG_REGIONS = 20;

    //a wall ahead: how many ticks before the hit the timer starts to slow down, the slowest it gets, how
    //long it takes back to full speed, and the speed into a wall, in blocks a tick, below which the game
    //deals no damage for it
    private static final double WALL_TICKS = 20;
    private static final double WALL_MIN_SPEED = 0.25;
    private static final long WALL_RELEASE_MS = 1000;
    private static final double WALL_HARMLESS_SPEED = 0.3;

    //what the timer sees and computes every tick: routine only
    private final ChatLog chat = ChatLog.debugOnly(this);

    public AutoTimer() {
        super(HighwayScanAddon.CATEGORY, "auto-timer", "Slows the game down when flying out of the loaded chunks.");
    }

    //wall-clock time of the last world join: the game's own ticks are what this module slows down
    private long joinedAtMs = -1;

    @EventHandler
    private void onGameJoined(GameJoinedEvent event) {
        joinedAtMs = System.currentTimeMillis();
    }

    private boolean withinJoinGrace() {
        return joinGraceSeconds.get() > 0 && joinedAtMs > 0
            && System.currentTimeMillis() - joinedAtMs < joinGraceSeconds.get() * 1000L;
    }

    //the lowest the last wall took the timer to, and when that was: in real time, as above
    private double wallLowest = 1;
    private long wallLowestAtMs = 0;

    /** The timer speed for the wall ahead: down at once as it gets nearer, back up over WALL_RELEASE_MS. */
    private double speedForWall() {
        double wanted = Math.max(WALL_MIN_SPEED, Math.min(1, ticksToWall() / WALL_TICKS));
        long now = System.currentTimeMillis();

        double released = wallLowest + (1 - wallLowest) * Math.min(1, (now - wallLowestAtMs) / (double) WALL_RELEASE_MS);

        if (wanted > released) return released;

        wallLowest = wanted;
        wallLowestAtMs = now;
        return wanted;
    }

    /**
     * In how many ticks the glide hits a wall the way it is going; infinite with none near enough to
     * matter. Only the sides of blocks are walls, and only what the glide hits hard enough to be hurt
     * by: not the floor or the ceiling, nor a wall it brushes along.
     */
    private double ticksToWall() {
        if (!mc.player.isGliding()) return Double.POSITIVE_INFINITY;

        Vec3d velocity = mc.player.getVelocity();
        double speed = velocity.length();
        if (speed < WALL_HARMLESS_SPEED) return Double.POSITIVE_INFINITY;

        Vec3d eye = mc.player.getEyePos();
        BlockHitResult hit = Obstacles.ahead(eye, velocity.multiply(1 / speed), speed * WALL_TICKS);
        if (hit == null || hit.getSide().getAxis() == Direction.Axis.Y) return Double.POSITIVE_INFINITY;

        double into = Math.abs(hit.getSide().getAxis() == Direction.Axis.X ? velocity.x : velocity.z);
        return into < WALL_HARMLESS_SPEED ? Double.POSITIVE_INFINITY : eye.distanceTo(hit.getPos()) / speed;
    }

    private void setAutoTimer() {
        Timer timer = Modules.get().get(Timer.class);
        if (mc.player == null || mc.world == null) return;

        double timerSpeed = 1;

        AutoRegear regear = Modules.get().get(AutoRegear.class);
        boolean regearing = regear != null && regear.currentlyRegearing;

        //in trouble, nothing else is worth slowing down for: the server goes on dealing damage at its own rate
        boolean inDanger = mc.player.isInLava() || mc.player.getHealth() <= fullSpeedHealth.get();

        //joining: the loading screen, the queue's waiting room, and the grace after
        boolean joining = !ChunkLoading.playerPlaced() || HighwayScan.inEndLoginLimbo() || withinJoinGrace();

        boolean fullSpeed = inDanger || joining;

        if (fullSpeed && chat.debugOn()) {
            chat.debug("AutoTimer: full speed -- inLava=" + mc.player.isInLava() + ", health=" + mc.player.getHealth() + ", joining=" + joining);
        }

        if (!fullSpeed && breakOnRenderDist.get()) {
            boolean onGround = mc.player.isOnGround();

            if (regearing || onGround) {
                chat.debug("AutoTimer: full speed -- regearing=" + regearing + ", onGround=" + onGround);
            } else {
                int radius = sampleRadius.get();
                int toUnloaded = ChunkLoading.distanceToUnloaded(radius);

                //how near the unloaded ground is, as a share of the radius: 1 with none inside it,
                //0 standing on the edge of it
                double ratio = Math.min(1.0, (double) toUnloaded / Math.max(1, radius));

                if (ratio < fullSpeedRatio.get()) {
                    double shortfall = ratio / fullSpeedRatio.get();
                    timerSpeed = Math.pow(shortfall, falloff.get()) * factor.get();
                }

                timerSpeed = Math.min(Math.max(timerMin.get(), timerSpeed), 1);

                if (chat.debugOn()) {
                    chat.debug("AutoTimer: nearest unloaded chunk " + toUnloaded + " of " + radius + " away, ratio=" + ratio
                        + " (need " + fullSpeedRatio.get() + " for full speed, falloff " + falloff.get() + ") -> timerSpeed=" + timerSpeed);
                }
            }
        }

        //the web map falling behind: an account scanning regions faster than the server draws them
        //loses nothing, but flies by a map minutes out of date
        if (!fullSpeed && !regearing && !mc.player.isOnGround() && onServerBacklog.get()) {
            RemoteFoundation remote = RemoteFoundation.get();
            int queued = remote != null && remote.enabled() ? remote.regions().serverQueue() : 0;

            if (queued > SERVER_BACKLOG_REGIONS) {
                double cap = Math.max(timerMin.get(), (double) SERVER_BACKLOG_REGIONS / queued);
                if (cap < timerSpeed) {
                    timerSpeed = cap;
                    chat.debug("AutoTimer: the server has " + queued + " regions to draw -> timerSpeed=" + timerSpeed);
                }
            }
        }

        if (!fullSpeed && !regearing && !mc.player.isOnGround() && onNearingWall.get()) {
            double cap = Math.max(timerMin.get(), speedForWall());
            if (cap < timerSpeed) {
                timerSpeed = cap;
                chat.debug("AutoTimer: a wall ahead, or just out of the way -> timerSpeed=" + timerSpeed);
            }
        } else {
            wallLowest = 1;
        }

        timer.setOverride(timerSpeed);
    }

    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        setAutoTimer();
    }

    @Override
    public void onDeactivate() {
        Modules.get().get(Timer.class).setOverride(Timer.OFF);
    }
}
