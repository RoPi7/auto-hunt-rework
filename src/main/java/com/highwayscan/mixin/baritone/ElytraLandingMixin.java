package com.highwayscan.mixin.baritone;

import com.highwayscan.modules.TrailFollower;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * No landing at the goal while trail-follower is on. Baritone's elytra process looks for a spot to
 * land on as soon as its path is complete and the account within 48 blocks of the end of it ("Path
 * complete, searching for safe landing spot..."), and then flies there and lands. Trail-follower's
 * goals are only where the trail has got to so far: the next one follows, and the landing cost a takeoff.
 *
 * The 48 blocks are the one thing about it that is the same in every build, as a constant in onTick
 * (48 * 48, against a squared distance), so that is what is changed: no distance is below -1. Without
 * a landing Baritone goes on circling the end of its path until it gets another goal.
 *
 * Nor the emergency landing, low on rockets or elytra durability ("Emergency landing - almost out of
 * elytra durability or fireworks"): keeping the account supplied is the follower's, which regears
 * for both, and a landing in the middle of the nether only costs a takeoff. That is
 * shouldLandForSafety, which also holds off Baritone's own jump-off takeoff the follower does not
 * use. Only by its name, which only the builds that keep their names have (Meteor's among them): in
 * a renamed one the injection finds nothing and is left out (defaultRequire 0), and the emergency
 * landing stays.
 *
 * The process is baritone.process.ElytraProcess in the fork, the unoptimized jar and Meteor's build.
 * The official api jar has its classes renamed in order, and where this one ends up depends on the
 * commit it is built from: eb in 1.17.0, ee in a build for 1.21.4, hence the names around them. BaritoneMixinPlugin picks
 * the right one by what is in it and turns the others down.
 */
@Pseudo
@Mixin(targets = {
    "baritone.process.ElytraProcess",
    "baritone.da", "baritone.db", "baritone.dc", "baritone.dd", "baritone.de", "baritone.df", "baritone.dg", "baritone.dh", "baritone.di",
    "baritone.dj", "baritone.dk", "baritone.dl", "baritone.dm", "baritone.dn", "baritone.do", "baritone.dp", "baritone.dq", "baritone.dr",
    "baritone.ds", "baritone.dt", "baritone.du", "baritone.dv", "baritone.dw", "baritone.dx", "baritone.dy", "baritone.dz",
    "baritone.ea", "baritone.eb", "baritone.ec", "baritone.ed", "baritone.ee", "baritone.ef", "baritone.eg", "baritone.eh", "baritone.ei",
    "baritone.ej", "baritone.ek", "baritone.el", "baritone.em", "baritone.en", "baritone.eo", "baritone.ep", "baritone.eq", "baritone.er",
    "baritone.es", "baritone.et", "baritone.eu", "baritone.ev", "baritone.ew", "baritone.ex", "baritone.ey", "baritone.ez"
}, remap = false)
public abstract class ElytraLandingMixin {
    @ModifyConstant(method = "onTick", constant = @Constant(doubleValue = 48 * 48), remap = false)
    private double highwayScan$noLandingAtTheGoal(double withinSquared) {
        return following() ? -1 : withinSquared;
    }

    @Inject(method = "shouldLandForSafety", at = @At("HEAD"), cancellable = true, remap = false)
    private void highwayScan$noEmergencyLanding(CallbackInfoReturnable<Boolean> cir) {
        if (following()) cir.setReturnValue(false);
    }

    private static boolean following() {
        TrailFollower follower = TrailFollower.get();
        return follower != null && follower.isActive();
    }
}
