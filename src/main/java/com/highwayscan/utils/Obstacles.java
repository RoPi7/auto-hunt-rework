package com.highwayscan.utils;

import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/** What is in the way of a flight. */
public final class Obstacles {
    private Obstacles() {
    }

    /** The first block with a collision on the line out of from along direction (of length 1), or null with none within range. */
    public static BlockHitResult ahead(Vec3d from, Vec3d direction, double range) {
        BlockHitResult hit = mc.world.raycast(new RaycastContext(from, from.add(direction.multiply(range)),
            RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));
        return hit != null && hit.getType() == HitResult.Type.BLOCK ? hit : null;
    }
}
