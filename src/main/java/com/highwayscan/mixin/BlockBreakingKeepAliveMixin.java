package com.highwayscan.mixin;

import com.highwayscan.utils.LavaEscape;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Keeps a break going while the addon is the one breaking, whoever is or is not looking at the
 * window.
 *
 * Holding the attack key is the only thing that actually breaks a block: handleBlockBreaking is
 * called every tick with attackKey.isPressed() and a handful of other conditions, and called with
 * false it does not merely skip the tick -- it aborts the break and throws away every bit of
 * progress made so far. One of those other conditions is that the cursor is captured, which it is
 * only while the window has focus. So a client sat in the background mined for exactly as long as
 * somebody was watching it and stopped the moment they looked away.
 *
 * Only the addon's own digging is forced through, and only for as long as it is digging: the flag
 * goes up in the same place the attack key does and comes down with it (see LavaEscape.dig). What
 * gets broken is still whatever the crosshair is on, which is the block the escape has aimed at.
 */
@Mixin(MinecraftClient.class)
public abstract class BlockBreakingKeepAliveMixin {
    @ModifyVariable(method = "handleBlockBreaking(Z)V", at = @At("HEAD"), argsOnly = true)
    private boolean highwayScan$keepBreakingAlive(boolean breaking) {
        return breaking || LavaEscape.breakingByHand;
    }
}
