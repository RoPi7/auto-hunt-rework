package com.highwayscan.pathing;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * Decides which Baritone class ElytraLandingMixin goes into: the elytra process with the landing
 * check in its onTick, whatever this build calls it. Runs before the game's classes are loaded, so
 * nothing of the game, Meteor or the rest of the addon may be named here.
 */
public class BaritoneMixinPlugin implements IMixinConfigPlugin {
    private static final String ELYTRA_PROCESS = "baritone/api/process/IElytraProcess";
    private static final Double LANDING_DISTANCE_SQUARED = 48.0 * 48.0;

    private static volatile String landingIn = null;

    /** The Baritone class whose landing at the goal trail-follower can hold off, or null without one. */
    public static String landingIn() {
        return landingIn;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        ClassNode target;
        try {
            target = MixinService.getService().getBytecodeProvider().getClassNode(targetClassName.replace('.', '/'));
        } catch (ClassNotFoundException | IOException | RuntimeException missing) {
            return false;
        }

        if (target == null || !target.interfaces.contains(ELYTRA_PROCESS) || !landsAtTheGoal(target)) return false;

        landingIn = targetClassName.replace('/', '.');
        return true;
    }

    private static boolean landsAtTheGoal(ClassNode target) {
        for (MethodNode method : target.methods) {
            if (!method.name.equals("onTick")) continue;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof LdcInsnNode ldc && LANDING_DISTANCE_SQUARED.equals(ldc.cst)) return true;
            }
        }
        return false;
    }

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
