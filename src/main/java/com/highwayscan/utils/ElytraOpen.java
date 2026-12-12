package com.highwayscan.utils;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;

/**
 * Opening the elytra in the air the way the vanilla client does on a jump: the glide started on the
 * client first, then asked of the server.
 *
 * The packet alone is not enough. The client goes on falling while the server already glides, the
 * anticheat sets the account back for moving unlike a glider, and the client, not gliding yet, asks
 * again a few ticks later -- and the server takes START_FALL_FLYING from an account that already glides
 * as an order to stop (ServerPlayNetworkHandler: checkGliding() false, stopGliding()). That is the
 * takeoff that opens and shuts and needs several jumps. Started here, the account glides at once, so
 * nothing asks a second time while the first answer is under way.
 */
public final class ElytraOpen {
    private ElytraOpen() {
    }

    /**
     * Starts the glide and asks the server for it. False, with nothing sent, when the account cannot
     * glide now: on the ground, already gliding, in water, levitating, or with nothing to glide with.
     */
    public static boolean open(ClientPlayerEntity player) {
        if (player.getAbilities().flying || !player.checkGliding()) return false;
        player.networkHandler.sendPacket(new ClientCommandC2SPacket(player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
        return true;
    }
}
