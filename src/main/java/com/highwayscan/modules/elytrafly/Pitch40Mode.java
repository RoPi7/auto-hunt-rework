package com.highwayscan.modules.elytrafly;

import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.util.Hand;

/**
 * Pitch40, the overworld's glide: a sawtooth between pitch40-lower-bounds and pitch40-upper-bounds.
 * Down at pitch-down until soar-below, then flattened to pitch-soar; at the lower bound up at
 * pitch-up, with one rocket per climb above rocket-at and a rocket every 45 ticks while below
 * emergency-rocket. The pitch is eased towards each target by pitch40-rotate-speed a tick.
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
    private int lastJump = NEVER;
    private int lastOpen = NEVER;

    public Pitch40Mode(AddonElytraFly elytraFly) {
        this.elytraFly = elytraFly;
        this.mc = MinecraftClient.getInstance();
    }

    public void onActivate() {
        tick = 0;
        lastRocket = NEVER;
        lastJump = NEVER;
        lastOpen = NEVER;
        rocketDone = false;

        //above the upper bound the sawtooth starts with the dive, anywhere lower with the climb
        pitchingDown = mc.player != null && mc.player.getY() >= elytraFly.pitch40upperBounds.get();
        pitch = pitchingDown ? elytraFly.pitchDown.get() : elytraFly.pitchUp.get();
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
        } else {
            //low in the dive: flattened to pitch-soar
            if (mc.player.getPitch() > elytraFly.pitchSoar.get()) pitch -= speed;
            if (pitch < elytraFly.pitchSoar.get()) pitch = elytraFly.pitchSoar.get();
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

        FindItemResult rockets = InvUtils.findInHotbar(Items.FIREWORK_ROCKET);
        if (!rockets.found()) {
            elytraFly.chat().debug("[ElytraFly] Pitch40: a rocket was due, but there is none in the hotbar");
            return;
        }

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
