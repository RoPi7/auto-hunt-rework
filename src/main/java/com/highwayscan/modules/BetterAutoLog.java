package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.meteor.KeyEvent;
import meteordevelopment.meteorclient.events.meteor.MouseClickEvent;
import meteordevelopment.meteorclient.events.meteor.MouseScrollEvent;
import meteordevelopment.meteorclient.events.packets.InventoryEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EntityTypeListSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.entity.DamageUtils;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.Mouse;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Items;
import net.minecraft.world.World;

import java.lang.ref.WeakReference;
import java.util.Set;

/**
 * Meteor's AutoLog, made for an account nobody is watching: it only logs off once there has been no
 * real keyboard or mouse input for a minute (somebody at the keyboard can react themselves), never
 * in the login queue's waiting room, counts totems only once the server has sent the inventory, and
 * not while AutoRegear trades the inventory for a shulker's. Every logoff goes through the remote
 * foundation, so the reason is recorded and AutoReconnect goes off.
 *
 * The Coord log group is the old coord-log module: a logoff on crossing an X, Y or Z coordinate. It
 * runs on its own tickbox rather than with the module, waits for no idle minute, and firing unticks
 * that box alone. A website goal with log-off-on-arrival arms it (see {@link #armForGoal}).
 */
public class BetterAutoLog extends Module {
    //seconds without real keyboard or mouse input before anything here may log off; other modules
    //press keys through Input.setKeyState(), which does not count -- only the hardware callbacks do
    private static final int AFK_THRESHOLD_SECONDS = 60;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgEntities = settings.createGroup("Entities");
    private final SettingGroup sgCoord = settings.createGroup("Coord log");

    private final Setting<Boolean> logOnHealth = sgGeneral.add(new BoolSetting.Builder()
        .name("log-on-health")
        .description("Disconnects on low health: at or below health, or, with smart, about to fall below it.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> health = sgGeneral.add(new IntSetting.Builder()
        .name("health")
        .description("Automatically disconnects when health is lower or equal to this value.")
        .defaultValue(6)
        .range(0, 19)
        .sliderMax(19)
        .visible(logOnHealth::get)
        .build()
    );

    private final Setting<Boolean> smart = sgGeneral.add(new BoolSetting.Builder()
        .name("smart")
        .description("Disconnects when you're about to take enough damage to kill you.")
        .defaultValue(true)
        .visible(logOnHealth::get)
        .build()
    );

    private final Setting<Boolean> smartToggle = sgGeneral.add(new BoolSetting.Builder()
        .name("smart-toggle")
        .description("After a low-health logoff, switches the module on again once health is back above health.")
        .defaultValue(false)
        .visible(logOnHealth::get)
        .build()
    );

    private final Setting<Boolean> logOnTotems = sgGeneral.add(new BoolSetting.Builder()
        .name("log-on-totems")
        .description("Disconnects when fewer totems of undying than min-totems are left, however high health is.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Integer> minTotems = sgGeneral.add(new IntSetting.Builder()
        .name("min-totems")
        .description("Disconnects when fewer totems of undying than this are left in the inventory and offhand. Totems inside shulker boxes don't count.")
        .defaultValue(2)
        .min(1)
        .sliderRange(1, 10)
        .visible(logOnTotems::get)
        .build()
    );

    private final Setting<Boolean> onlyTrusted = sgGeneral.add(new BoolSetting.Builder()
        .name("only-trusted")
        .description("Disconnects when a player not on your friends list appears in render distance.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> instantDeath = sgGeneral.add(new BoolSetting.Builder()
        .name("32K")
        .description("Disconnects when a player near you can instantly kill you.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Set<EntityType<?>>> entities = sgEntities.add(new EntityTypeListSetting.Builder()
        .name("entities")
        .description("Disconnects when a specified entity is present within a specified range.")
        .defaultValue(EntityType.END_CRYSTAL)
        .build()
    );

    private final Setting<Boolean> useTotalCount = sgEntities.add(new BoolSetting.Builder()
        .name("use-total-count")
        .description("Toggle between counting the total number of all selected entities or each entity individually.")
        .defaultValue(true)
        .visible(() -> !entities.get().isEmpty())
        .build()
    );

    private final Setting<Integer> combinedEntityThreshold = sgEntities.add(new IntSetting.Builder()
        .name("combined-entity-threshold")
        .description("The minimum total number of selected entities that must be near you before disconnection occurs.")
        .defaultValue(10)
        .min(1)
        .sliderMax(32)
        .visible(() -> useTotalCount.get() && !entities.get().isEmpty())
        .build()
    );

    private final Setting<Integer> individualEntityThreshold = sgEntities.add(new IntSetting.Builder()
        .name("individual-entity-threshold")
        .description("The minimum number of entities individually that must be near you before disconnection occurs.")
        .defaultValue(2)
        .min(1)
        .sliderMax(16)
        .visible(() -> !useTotalCount.get() && !entities.get().isEmpty())
        .build()
    );

    private final Setting<Integer> range = sgEntities.add(new IntSetting.Builder()
        .name("range")
        .description("How close an entity has to be to you before you disconnect.")
        .defaultValue(5)
        .min(1)
        .sliderMax(16)
        .visible(() -> !entities.get().isEmpty())
        .build()
    );

    public final Setting<Boolean> coordLog = sgCoord.add(new BoolSetting.Builder()
        .name("coord-log")
        .description("Logs off on crossing the coordinates below. Its own switch: better-auto-log need not be on, there is no wait for a minute without input, and firing unticks this box (and the wire that fired) but leaves the module as it is. A website goal with log-off-on-arrival ticks it and arms the wire of the goal's longer leg.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> logOnX = sgCoord.add(new BoolSetting.Builder()
        .name("log-on-x-coord")
        .description("Logs off on crossing log-coord-x. A website goal with log-off-on-arrival sets it, and arms it when the goal lies further off along X than along Z.")
        .defaultValue(false)
        .visible(coordLog::get)
        .build()
    );

    private final Setting<Integer> logCoordX = sgCoord.add(new IntSetting.Builder()
        .name("log-coord-x")
        .description("The X coordinate log-on-x-coord watches, in blocks.")
        .defaultValue(0)
        .sliderRange(-30000000, 30000000)
        .visible(() -> coordLog.get() && logOnX.get())
        .build()
    );

    private final Setting<Boolean> logOnY = sgCoord.add(new BoolSetting.Builder()
        .name("log-on-y-coord")
        .description("Logs off on crossing log-coord-y.")
        .defaultValue(false)
        .visible(coordLog::get)
        .build()
    );

    private final Setting<Integer> logCoordY = sgCoord.add(new IntSetting.Builder()
        .name("log-coord-y")
        .description("The Y coordinate log-on-y-coord watches, in blocks.")
        .defaultValue(-320)
        .sliderRange(-128, 10000)
        .visible(() -> coordLog.get() && logOnY.get())
        .build()
    );

    private final Setting<Boolean> logOnZ = sgCoord.add(new BoolSetting.Builder()
        .name("log-on-z-coord")
        .description("Logs off on crossing log-coord-z. A website goal with log-off-on-arrival sets it, and arms it when the goal lies further off along Z than along X.")
        .defaultValue(false)
        .visible(coordLog::get)
        .build()
    );

    private final Setting<Integer> logCoordZ = sgCoord.add(new IntSetting.Builder()
        .name("log-coord-z")
        .description("The Z coordinate log-on-z-coord watches, in blocks.")
        .defaultValue(0)
        .sliderRange(-30000000, 30000000)
        .visible(() -> coordLog.get() && logOnZ.get())
        .build()
    );

    private final Object2IntMap<EntityType<?>> entityCounts = new Object2IntOpenHashMap<>();

    public BetterAutoLog() {
        super(HighwayScanAddon.CATEGORY, "better-auto-log", "Logs off on danger, only once nobody has touched the keyboard or mouse for a minute.");

        //for the life of the client, not only while the module runs: Meteor switches every active
        //module on again at each world join, and a watch that started over then would hold every
        //logoff off for the first minute back in a world
        MeteorClient.EVENT_BUS.subscribe(new InputWatch());
        MeteorClient.EVENT_BUS.subscribe(new InventoryWatch());
        MeteorClient.EVENT_BUS.subscribe(new CoordWatch());
    }

    public static BetterAutoLog get() {
        return Modules.get().get(BetterAutoLog.class);
    }

    //--- the input watch ---------------------------------------------------------------------------

    //when real keyboard or mouse input last arrived, wall-clock: a minute stays a minute while the
    //auto-timer has the game's ticks slowed down
    private long lastRealInputMs = 0;

    private class InputWatch {
        private double lastX = Double.NaN;
        private double lastY = Double.NaN;
        private boolean lastLocked = false;

        //posted only from Meteor's keyboard and mouse mixins, straight off the GLFW callbacks
        @EventHandler
        private void onKey(KeyEvent event) {
            lastRealInputMs = System.currentTimeMillis();
        }

        @EventHandler
        private void onMouseClick(MouseClickEvent event) {
            lastRealInputMs = System.currentTimeMillis();
        }

        @EventHandler
        private void onMouseScroll(MouseScrollEvent event) {
            lastRealInputMs = System.currentTimeMillis();
        }

        //the cursor has no event of its own and is polled; the game recentres it itself whenever it
        //grabs or lets go of it, on every join, which is not a hand on the mouse
        @EventHandler
        private void onTick(TickEvent.Post event) {
            Mouse mouse = MinecraftClient.getInstance().mouse;

            double x = mouse.getX();
            double y = mouse.getY();
            boolean locked = mouse.isCursorLocked();

            if (locked == lastLocked && !Double.isNaN(lastX) && (x != lastX || y != lastY)) {
                lastRealInputMs = System.currentTimeMillis();
            }

            lastX = x;
            lastY = y;
            lastLocked = locked;
        }
    }

    /** When real keyboard or mouse input last arrived, 0 for never. */
    public long lastRealInputMs() {
        return lastRealInputMs;
    }

    /** No real keyboard or mouse input for a minute: only then may anything here log off. */
    public boolean isAfk() {
        return System.currentTimeMillis() - lastRealInputMs >= AFK_THRESHOLD_SECONDS * 1000L;
    }

    //--- the inventory watch -------------------------------------------------------------------------

    //the player object the server last sent a whole inventory for: a join, a respawn or a portal
    //makes a new player whose inventory is empty until the server's copy follows, and totems
    //counted in between are none. Weak, so a replaced player and its world can be collected
    private WeakReference<PlayerEntity> inventoryArrivedFor = new WeakReference<>(null);

    private class InventoryWatch {
        //sync id 0 is the player's own inventory, any other an open container's
        @EventHandler
        private void onInventory(InventoryEvent event) {
            if (event.packet.syncId() == 0) inventoryArrivedFor = new WeakReference<>(MinecraftClient.getInstance().player);
        }
    }

    //--- the checks ------------------------------------------------------------------------------------

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null) return;

        if (!isAfk()) return;

        //the queue's waiting room: nothing there is the account's, and a logoff there ends the session
        if (HighwayScan.inEndLoginLimbo()) return;

        float playerHealth = mc.player.getHealth();
        if (playerHealth <= 0) {
            toggle();
            return;
        }

        //each check returns once it has logged off: the first reason is the one that counts

        if (logOnHealth.get()) {
            if (playerHealth <= health.get()) {
                disconnect("Health was lower than " + health.get() + ".");
                if (smartToggle.get()) enableHealthListener();
                return;
            }

            if (smart.get() && playerHealth + mc.player.getAbsorptionAmount() - PlayerUtils.possibleHealthReductions() < health.get()) {
                disconnect("Health was going to be lower than " + health.get() + ".");
                return;
            }
        }

        AutoRegear regear = Modules.get().get(AutoRegear.class);
        boolean regearing = regear != null && regear.currentlyRegearing;

        if (logOnTotems.get() && inventoryArrivedFor.get() == mc.player && !regearing) {
            int totems = InvUtils.find(Items.TOTEM_OF_UNDYING).count();
            if (totems < minTotems.get()) {
                disconnect("Totems of undying were down to " + totems + ", fewer than " + minTotems.get() + ".");
                return;
            }
        }

        if (onlyTrusted.get() || instantDeath.get()) {
            for (Entity entity : mc.world.getEntities()) {
                if (!(entity instanceof PlayerEntity player) || player.getUuid().equals(mc.player.getUuid())) continue;

                if (onlyTrusted.get() && !Friends.get().isFriend(player)) {
                    disconnect("A non-trusted player appeared in your render distance.");
                    return;
                }

                if (instantDeath.get() && PlayerUtils.isWithin(entity, 8)
                    && DamageUtils.getAttackDamage(player, mc.player) > playerHealth + mc.player.getAbsorptionAmount()) {
                    disconnect("Anti-32k measures.");
                    return;
                }
            }
        }

        if (!entities.get().isEmpty()) {
            int total = 0;
            entityCounts.clear();

            for (Entity entity : mc.world.getEntities()) {
                if (PlayerUtils.isWithin(entity, range.get()) && entities.get().contains(entity.getType())) {
                    total++;
                    if (!useTotalCount.get()) entityCounts.put(entity.getType(), entityCounts.getOrDefault(entity.getType(), 0) + 1);
                }
            }

            if (useTotalCount.get()) {
                if (total >= combinedEntityThreshold.get()) disconnect("Total number of selected entities within range exceeded the limit.");
            } else {
                for (Object2IntMap.Entry<EntityType<?>> entry : entityCounts.object2IntEntrySet()) {
                    if (entry.getIntValue() >= individualEntityThreshold.get()) {
                        disconnect("Number of " + entry.getKey().getName().getString() + " within range exceeded the limit.");
                        return;
                    }
                }
            }
        }
    }

    /** Logs off through the remote foundation, which records "[AutoLog] reason"; the module goes off with every logoff. */
    public void disconnect(String reason) {
        if (isActive()) toggle();
        HighwayScanAddon.LOG.info("BetterAutoLog: logging off -- {}", reason);
        RemoteFoundation.get().logOff("AutoLog", reason);
    }

    //--- coord-log ---------------------------------------------------------------------------------------

    //where the account was last tick, and in which world: a new one (a join, a portal) starts over,
    //since the jump there crosses nothing
    private double lastX, lastY, lastZ;
    private WeakReference<World> lastWorld = new WeakReference<>(null);

    //for the life of the client: the tickbox, not the module, says whether it watches
    private class CoordWatch {
        @EventHandler
        private void onTick(TickEvent.Post event) {
            if (mc.player == null || mc.world == null) {
                lastWorld = new WeakReference<>(null);
                return;
            }

            double x = mc.player.getX();
            double y = mc.player.getY();
            double z = mc.player.getZ();
            boolean sameWorld = lastWorld.get() == mc.world;

            if (sameWorld && coordLog.get() && !HighwayScan.inEndLoginLimbo()) checkCoords(x, y, z);

            lastX = x;
            lastY = y;
            lastZ = z;
            lastWorld = new WeakReference<>(mc.world);
        }
    }

    private void checkCoords(double x, double y, double z) {
        String reason = null;

        if (logOnX.get() && crossed(lastX, x, logCoordX.get())) {
            logOnX.set(false);
            reason = "Crossed X " + logCoordX.get() + ".";
        } else if (logOnZ.get() && crossed(lastZ, z, logCoordZ.get())) {
            logOnZ.set(false);
            reason = "Crossed Z " + logCoordZ.get() + ".";
        } else if (logOnY.get() && crossed(lastY, y, logCoordY.get())) {
            logOnY.set(false);
            reason = "Crossed Y " + logCoordY.get() + ".";
        }

        if (reason == null) return;

        //one-shot: the wire and the tickbox go off, so a rejoin beside the coordinate does not fire
        //it again; the rest of better-auto-log stays as it was
        coordLog.set(false);
        HighwayScanAddon.LOG.info("BetterAutoLog: coord-log logging off -- {}", reason);
        RemoteFoundation.get().logOff("CoordLog", reason);
    }

    private static boolean crossed(double from, double to, int at) {
        return (from < at && to >= at) || (from > at && to <= at);
    }

    /**
     * A goal from the website: log-coord-x/z follow it whatever comes with it. With log-off-on-arrival
     * the wire of the longer leg is armed and coord-log ticked -- the goal is only reached once that
     * coordinate is crossed, and arming the near one too would fire on drifting across a coordinate
     * the account is already beside. Without, the X and Z wires are disarmed, so one left from an
     * earlier goal does not fire at this one. Says what was armed, or null.
     */
    public String armForGoal(int goalX, int goalZ, boolean arm) {
        logCoordX.set(goalX);
        logCoordZ.set(goalZ);

        if (!arm || mc.player == null) {
            disarmGoalWires();
            return null;
        }

        boolean useX = Math.abs(goalX + 0.5 - mc.player.getX()) >= Math.abs(goalZ + 0.5 - mc.player.getZ());
        logOnX.set(useX);
        logOnZ.set(!useX);
        coordLog.set(true);
        return "coord-log armed on " + (useX ? "X " + goalX : "Z " + goalZ);
    }

    /** The website's goal cleared: its X and Z wires go with it. */
    public void disarmGoalWires() {
        logOnX.set(false);
        logOnZ.set(false);
    }

    //--- smart-toggle: back on once healed ---------------------------------------------------------

    private class StaticListener {
        @EventHandler
        private void healthListener(TickEvent.Post event) {
            if (isActive()) {
                disableHealthListener();
            } else if (Utils.canUpdate() && !mc.player.isDead() && mc.player.getHealth() > health.get()
                && PlayerUtils.getDimension() != Dimension.End) {
                toggle();
                disableHealthListener();
            }
        }
    }

    private final StaticListener staticListener = new StaticListener();

    private void enableHealthListener() {
        MeteorClient.EVENT_BUS.subscribe(staticListener);
    }

    private void disableHealthListener() {
        MeteorClient.EVENT_BUS.unsubscribe(staticListener);
    }
}
