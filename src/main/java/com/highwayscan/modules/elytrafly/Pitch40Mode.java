package com.highwayscan.modules.elytrafly;

import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.Util;
import net.minecraft.util.math.MathHelper;

/**
 * Pitch40, the overworld's glide: a sawtooth between pitch40-lower-bounds and pitch40-upper-bounds.
 * Down at pitch-down until soar-below, then flattened to pitch-soar; at the lower bound up at
 * pitch-up, with one rocket per climb above rocket-at and a rocket every 45 ticks while below
 * emergency-rocket. The pitch is eased towards each target by pitch40-rotate-speed a tick.
 *
 * A climb that tops out below soar-below is flattened to pitch-soar from above as well. The old mode
 * only ever lowered the nose to it from a dive, so such a climb kept its nose up all the way down:
 * stalled, with no speed to make height from at the bottom, and the next climb ended the same way.
 *
 * The yaw is not touched: whoever flies the account steers it (the trail follower turns it to its
 * goal). Not gliding, the mode takes off on its own -- a jump from the ground, the elytra opened on
 * the way down, level -- and a start below the lower bound climbs on the emergency rockets: unlike
 * the old mode it does not switch itself off for starting low.
 */
public class Pitch40Mode {
    //ticks between two rockets below emergency-rocket, between two jumps, and between two tries to open the elytra
    private static final int EMERGENCY_ROCKET_TICKS = 45;
    private static final int JUMP_RETRY_TICKS = 10;
    private static final int OPEN_RETRY_TICKS = 4;

    private static final int NEVER = Integer.MIN_VALUE / 2;

    private final MinecraftClient mc;
    private final AddonElytraFly elytraFly;

    private boolean pitchingDown = true;
    private double pitch;
    private boolean rocketDone = false;
    private int tick = 0;
    private int lastRocket = NEVER;
    private long lastRocketAt = 0;   //in milliseconds, for a restart: the ticks stand still while the mode is off
    private int lastJump = NEVER;
    private int lastOpen = NEVER;

    public Pitch40Mode(AddonElytraFly elytraFly) {
        this.elytraFly = elytraFly;
        this.mc = MinecraftClient.getInstance();
    }

    public void onActivate() {
        tick = 0;
        lastJump = NEVER;
        lastOpen = NEVER;

        //switched off and on again in the air, the rocket just used still counts
        rocketDone = Util.getMeasuringTimeMs() - lastRocketAt < EMERGENCY_ROCKET_TICKS * 50L;
        lastRocket = rocketDone ? 0 : NEVER;

        //the glide is taken over as it is, its pitch included: down to the lower bound first, from below it up
        pitchingDown = mc.player != null && mc.player.getY() > elytraFly.pitch40lowerBounds.get();
        pitch = mc.player == null ? 0 : MathHelper.clamp(mc.player.getPitch(), elytraFly.pitchUp.get(), elytraFly.pitchDown.get());
    }

    public void onDeactivate() {
    }

    public void onTick() {
        tick++;

        if (!mc.player.isGliding()) {
            takeOff();
            return;
        }

        double y = mc.player.getY();

        if (pitchingDown && y <= elytraFly.pitch40lowerBounds.get()) {
            pitchingDown = false;
            elytraFly.chat().debug("[ElytraFly] Pitch40: at the lower bound -- climbing");
        } else if (!pitchingDown && y >= elytraFly.pitch40upperBounds.get()) {
            pitchingDown = true;
            rocketDone = false;
            elytraFly.chat().debug("[ElytraFly] Pitch40: at the upper bound -- diving");
        }

        double speed = elytraFly.pitch40rotationSpeed.get();

        if (!pitchingDown) {
            //climbing: towards pitch-up
            if (mc.player.getPitch() > elytraFly.pitchUp.get()) pitch -= speed;
            if (pitch < elytraFly.pitchUp.get()) pitch = elytraFly.pitchUp.get();
        } else if (y >= elytraFly.soarBelow.get()) {
            //diving: towards pitch-down
            if (mc.player.getPitch() < elytraFly.pitchDown.get()) pitch += speed;
            if (pitch > elytraFly.pitchDown.get()) pitch = elytraFly.pitchDown.get();
        } else if (pitch > elytraFly.pitchSoar.get()) {
            //low in the dive: flattened to pitch-soar
            pitch = Math.max(elytraFly.pitchSoar.get(), pitch - speed);
        } else if (mc.player.getVelocity().y <= 0) {
            //a climb that ended below soar-below. While it still rises the nose stays up: the upper
            //bound is passed early in the climb, not at its top
            pitch = Math.min(elytraFly.pitchSoar.get(), pitch + speed);
        }

        if (!pitchingDown && y > elytraFly.rocketAt.get() && !rocketDone) {
            rocketDone = true;
            useRocket();
        }

        if (y < elytraFly.emergencyRocket.get() && tick > lastRocket + EMERGENCY_ROCKET_TICKS) {
            useRocket();
        }

        mc.player.setPitch((float) pitch);
    }

    /**
     * Not gliding: a jump off the ground, and the elytra opened once the jump is on its way down --
     * level, so the glide does not open into a dive. The climb that follows starts from the bottom of
     * the sawtooth.
     */
    private void takeOff() {
        if (mc.player.isOnGround()) {
            if (tick - lastJump >= JUMP_RETRY_TICKS) {
                lastJump = tick;
                mc.player.jump();
            }
            return;
        }

        if (mc.player.getVelocity().y >= 0 || tick - lastOpen < OPEN_RETRY_TICKS) return;
        if (!BounceMode.checkConditions(mc.player)) return;

        lastOpen = tick;
        mc.player.setPitch(0);

        if (BounceMode.startGliding(mc.player)) {
            mc.player.networkHandler.sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
            pitchingDown = false;
            pitch = 0;
            elytraFly.chat().debug("[ElytraFly] Pitch40: elytra opened at y " + mc.player.getBlockY());
        }
    }

    /** A rocket from the hotbar or the offhand; none there, none used. */
    private void useRocket() {
        lastRocket = tick;
        lastRocketAt = Util.getMeasuringTimeMs();

        FindItemResult rockets = InvUtils.findInHotbar(Items.FIREWORK_ROCKET);
        if (!rockets.found()) {
            elytraFly.chat().debug("[ElytraFly] Pitch40: a rocket was due, but there is none in the hotbar");
            return;
        }

        elytraFly.chat().debug(String.format("[ElytraFly] Pitch40: rocket at y %.1f, pitch %.0f, %.2f blocks a tick, %.2f of them up",
            mc.player.getY(), pitch, mc.player.getVelocity().length(), mc.player.getVelocity().y));

        if (rockets.isOffhand()) {
            mc.interactionManager.interactItem(mc.player, Hand.OFF_HAND);
            mc.player.swingHand(Hand.OFF_HAND);
            return;
        }

        InvUtils.swap(rockets.slot(), true);
        mc.interactionManager.interactItem(mc.player, Hand.MAIN_HAND);
        mc.player.swingHand(Hand.MAIN_HAND);
        InvUtils.swapBack();
    }
}
