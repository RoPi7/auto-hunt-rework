package com.highwayscan.pathing;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalXZ;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

/**
 * The Baritone side of {@link Pathing}: the only class in the addon that names Baritone's types,
 * so it is the only one the game cannot load without Baritone. {@link Pathing} touches it only
 * after {@link Pathing#available()} has said yes.
 *
 * Everything here is in {@code baritone.api}, which the official Baritone, Meteor's build and the
 * known forks share: the primary IBaritone, its custom goal process and pathing behavior, and the
 * Goal classes.
 */
final class BaritoneBridge {
    private BaritoneBridge() {
    }

    private static IBaritone baritone() {
        return BaritoneAPI.getProvider().getPrimaryBaritone();
    }

    static void pathTo(Pathing.Target target) {
        IBaritone baritone = baritone();
        baritone.getPathingBehavior().cancelEverything();
        baritone.getCustomGoalProcess().setGoalAndPath(goal(target));
    }

    static void cancel() {
        baritone().getPathingBehavior().cancelEverything();
    }

    static void elytraTo(int x, int z) {
        IBaritone baritone = baritone();
        baritone.getPathingBehavior().cancelEverything();
        baritone.getElytraProcess().pathTo(new GoalXZ(x, z));
    }

    static boolean elytraActive() {
        return baritone().getElytraProcess().isActive();
    }

    static boolean busy() {
        IBaritone baritone = baritone();
        return baritone.getCustomGoalProcess().isActive() || baritone.getPathingBehavior().isPathing();
    }

    static boolean isPathing() {
        return baritone().getPathingBehavior().isPathing();
    }

    static void getToBlock(net.minecraft.block.Block block) {
        IBaritone baritone = baritone();
        baritone.getPathingBehavior().cancelEverything();
        baritone.getGetToBlockProcess().getToBlock(block);
    }

    static boolean getToBlockActive() {
        return baritone().getGetToBlockProcess().isActive();
    }

    //--- stuck handling ---

    static java.util.List<BlockPos> walkingPath(int maxNodes) {
        try {
            baritone.api.pathing.path.IPathExecutor executor = baritone().getPathingBehavior().getCurrent();
            if (executor == null) return null;

            baritone.api.pathing.calc.IPath path = executor.getPath();
            if (path == null) return null;

            java.util.List<baritone.api.utils.BetterBlockPos> nodes = path.positions();
            int from = Math.max(0, executor.getPosition());
            int until = Math.min(nodes.size(), from + maxNodes);

            java.util.List<BlockPos> line = new java.util.ArrayList<>(Math.max(0, until - from));
            for (int i = from; i < until; i++) line.add(new BlockPos(nodes.get(i)));
            return line;
        } catch (Throwable moved) {
            //Baritone's list, read from another thread than the one changing it: no answer is claimed
            return null;
        }
    }

    //The two fields that lead to the elytra process's flight line once found, and when a search for
    //them was last made. The jar Baritone ships renames its own members to letters, so they are
    //found by what they hold: a field of the process holding something (its behaviour), and in that
    //a list of BetterBlockPos (the path it draws in red). BetterBlockPos is API and keeps its name.
    private static java.lang.reflect.Field flightBehaviorField = null;
    private static java.lang.reflect.Field flightLineField = null;
    private static long flightLineSearchedAt = 0;
    private static final long FLIGHT_LINE_SEARCH_INTERVAL_MS = 1000;
    private static final String LINE_FIELD_TYPE = "java.util.List<baritone.api.utils.BetterBlockPos>";

    static boolean flightPathReadable() {
        return flightLineField != null;
    }

    static java.util.List<BlockPos> flightPath(int maxNodes) {
        Object process = baritone().getElytraProcess();

        if (flightLineField == null) {
            //an empty search settles nothing -- it can only succeed while there is a line -- so it is
            //asked again, once a second at most
            long now = System.currentTimeMillis();
            if (now - flightLineSearchedAt < FLIGHT_LINE_SEARCH_INTERVAL_MS) return null;
            flightLineSearchedAt = now;

            findFlightLine(process);
            if (flightLineField == null) return null;
        }

        try {
            Object behavior = flightBehaviorField.get(process);
            if (behavior == null) return null;   //flying nowhere: an answer, not a failure

            Object value = flightLineField.get(behavior);
            if (!(value instanceof java.util.List<?> nodes) || nodes.isEmpty()) return null;

            int until = Math.min(nodes.size(), maxNodes);
            java.util.List<BlockPos> line = new java.util.ArrayList<>(until);
            for (int i = 0; i < until; i++) {
                if (nodes.get(i) instanceof BlockPos node) line.add(new BlockPos(node));
            }
            return line;
        } catch (Throwable gone) {
            //a different process than the fields were found on -- the stub Baritone falls back to
            //without its native library, say -- so they are no use for this one
            flightBehaviorField = null;
            flightLineField = null;
            return null;
        }
    }

    private static void findFlightLine(Object process) {
        for (java.lang.reflect.Field holder : process.getClass().getDeclaredFields()) {
            if (holder.getType().isPrimitive()) continue;

            Object behavior;
            try {
                holder.setAccessible(true);
                behavior = holder.get(process);
            } catch (Throwable shut) {
                continue;
            }
            if (behavior == null) continue;

            for (java.lang.reflect.Field candidate : behavior.getClass().getDeclaredFields()) {
                if (!java.util.List.class.isAssignableFrom(candidate.getType())) continue;

                try {
                    candidate.setAccessible(true);

                    //by the generic type where the signatures were kept, else by what is in the list
                    if (!LINE_FIELD_TYPE.equals(candidate.getGenericType().getTypeName())) {
                        Object value = candidate.get(behavior);
                        if (!(value instanceof java.util.List<?> list) || list.isEmpty()) continue;
                        if (!(list.get(0) instanceof baritone.api.utils.BetterBlockPos)) continue;
                    }
                } catch (Throwable shut) {
                    continue;
                }

                flightBehaviorField = holder;
                flightLineField = candidate;
                com.highwayscan.HighwayScanAddon.LOG.info("Baritone's flight line read from {}.{}", behavior.getClass().getName(), candidate.getName());
                return;
            }
        }
    }

    static boolean elytraHasDestination() {
        return baritone().getElytraProcess().currentDestination() != null;
    }

    private static Goal goal(Pathing.Target target) {
        return switch (target) {
            case Pathing.XZ t -> new GoalXZ(t.x(), t.z());
            case Pathing.Near t -> new GoalNear(t.pos(), t.range());
            case Pathing.Block t -> new GoalBlock(t.pos());
            case Pathing.WithinReach t -> new WithinReachOf(t.of(), t.reach());
        };
    }

    /** In goal wherever the block can be used from: its box within reach of where the eyes would be. */
    private static final class WithinReachOf implements Goal {
        private final BlockPos of;
        private final double reach;

        WithinReachOf(BlockPos of, double reach) {
            this.of = of;
            this.reach = reach;
        }

        private double distance(int x, int y, int z) {
            return Math.sqrt(new Box(of).squaredMagnitude(new Vec3d(x + 0.5, y + 1.62, z + 0.5)));
        }

        @Override
        public boolean isInGoal(int x, int y, int z) {
            return distance(x, y, z) < reach;
        }

        @Override
        public double heuristic(int x, int y, int z) {
            return GoalBlock.calculate(x - of.getX(), y - of.getY(), z - of.getZ());
        }
    }

    //--- the black box ---

    static String inControl() {
        return baritone().getPathingControlManager().mostRecentInControl().map(baritone.api.process.IBaritoneProcess::displayName).orElse("-");
    }

    static String goalText() {
        Goal goal = baritone().getPathingBehavior().getGoal();
        return goal == null ? "" : goal.toString();
    }

    static com.google.gson.JsonObject state() {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        IBaritone b = baritone();

        o.addProperty("loaded", true);
        o.addProperty("inControl", b.getPathingControlManager().mostRecentInControl().map(baritone.api.process.IBaritoneProcess::displayName).orElse(null));
        o.addProperty("mostRecentCommand", b.getPathingControlManager().mostRecentCommand().map(c -> c.commandType + " " + c.goal).orElse(null));
        o.addProperty("goal", String.valueOf(b.getPathingBehavior().getGoal()));
        o.addProperty("isPathing", b.getPathingBehavior().isPathing());
        o.addProperty("estimatedTicksToGoal", b.getPathingBehavior().estimatedTicksToGoal().map(Math::round).orElse(null));

        baritone.api.pathing.path.IPathExecutor current = b.getPathingBehavior().getCurrent();
        if (current != null && current.getPath() != null) {
            baritone.api.pathing.calc.IPath path = current.getPath();
            com.google.gson.JsonObject p = new com.google.gson.JsonObject();
            p.addProperty("length", path.length());
            p.addProperty("position", current.getPosition());
            p.addProperty("src", String.valueOf(path.getSrc()));
            p.addProperty("dest", String.valueOf(path.getDest()));
            o.add("currentPath", p);
        } else {
            o.add("currentPath", com.google.gson.JsonNull.INSTANCE);
        }

        o.addProperty("nextPathQueued", b.getPathingBehavior().getNext() != null);
        o.addProperty("customGoal", String.valueOf(b.getCustomGoalProcess().getGoal()));
        o.addProperty("customGoalActive", b.getCustomGoalProcess().isActive());
        o.addProperty("mineActive", b.getMineProcess().isActive());
        o.addProperty("elytraActive", b.getElytraProcess().isActive());
        o.addProperty("getToBlockActive", b.getGetToBlockProcess().isActive());

        try {
            BlockPos dest = b.getElytraProcess().currentDestination();
            o.addProperty("elytraDestination", dest == null ? null : dest.toShortString());
        } catch (Throwable t) {
            o.addProperty("elytraDestination", "<" + t.getClass().getSimpleName() + ">");
        }

        return o;
    }

    //--- lava escape ---

    static boolean goalActive() {
        return baritone().getCustomGoalProcess().isActive();
    }

    static java.util.List<BlockPos> pathAhead(int max) {
        baritone.api.pathing.path.IPathExecutor executor = baritone().getPathingBehavior().getCurrent();
        if (executor == null || executor.getPath() == null) return java.util.List.of();

        java.util.List<baritone.api.utils.BetterBlockPos> positions = executor.getPath().positions();
        int from = Math.max(0, executor.getPosition());
        int to = Math.min(positions.size(), from + max);

        java.util.List<BlockPos> ahead = new java.util.ArrayList<>(Math.max(0, to - from));
        for (int i = from; i < to; i++) {
            baritone.api.utils.BetterBlockPos node = positions.get(i);
            ahead.add(new BlockPos(node.x, node.y, node.z));
        }

        return ahead;
    }
}
