package com.highwayscan.data;

import com.highwayscan.data.SkipPlanner.Cell;
import com.highwayscan.data.SkipPlanner.Plan;
import com.highwayscan.data.SkipPlanner.Step;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * The route a skip mode is flying: the planner's steps, how far along them the account is, and the
 * point to steer at.
 *
 * What is drawn is what is flown. The steps are the goals, one after the other, and the point steered
 * at lies on the line between the last step and the next, so an account pushed off the line comes
 * back onto it instead of cutting across to the next step.
 *
 * A target is done once its cell has been seen, and every cell it was to cover beside it, which
 * happens as their chunks arrive and usually well before the account is over it. Ground on the way is done once it has been reached or passed.
 *
 * Positions are overworld blocks, steps are cells (see {@link SkipPlanner}). No minecraft in here
 * either, so the following can be tested together with the planning. Moved along from one thread; the
 * steps may be read from others.
 */
public final class SkipRoute {
    public static final int CELL_CHUNKS = 8;
    public static final int CELL_BLOCKS = CELL_CHUNKS * 16;

    //how near the middle of a cell counts as there, in blocks: over a target, whose chunks have
    //then long arrived, and at a turn, which is better cut a little than overflown
    private static final double TARGET_REACHED = 40;
    private static final double TURN_REACHED = 32;

    //how far ahead along the line the steering aims, in blocks
    private static final double LOOK_AHEAD = 64;

    public final List<Step> steps = new CopyOnWriteArrayList<>();
    private volatile int index = 0;

    //every target the steps cover, the ones no step stands on included
    private final Set<Cell> covered = new HashSet<>();
    //how far from a stop a cell counts as covered by it, as the plan had it
    private int pathGap = 0;

    //where the leg now flown began
    private double legX, legZ;

    public static double centreX(Step step) {
        return (step.x() + 0.5) * CELL_BLOCKS;
    }

    public static double centreZ(Step step) {
        return (step.z() + 0.5) * CELL_BLOCKS;
    }

    /** The cell an overworld position lies in. */
    public static Cell cellOf(double x, double z) {
        return new Cell((int) Math.floor(x / CELL_BLOCKS), (int) Math.floor(z / CELL_BLOCKS));
    }

    public void clear() {
        steps.clear();
        covered.clear();
        index = 0;
    }

    /** A plan taken up from where the account is, in place of whatever there was. */
    public void set(Plan plan, double x, double z) {
        clear();
        steps.addAll(plan.steps());
        covered.addAll(plan.covered());
        pathGap = plan.pathGap();
        legX = x;
        legZ = z;
    }

    /** A plan made from this route's last step, put on the end of it. */
    public void append(Plan plan) {
        steps.addAll(plan.steps());
        covered.addAll(plan.covered());
    }

    public boolean finished() {
        return index >= steps.size();
    }

    /** The place in the steps of the one being flown to. */
    public int index() {
        return index;
    }

    public int remaining() {
        return Math.max(0, steps.size() - index);
    }

    public Step current() {
        return finished() ? null : steps.get(index);
    }

    public Step last() {
        return steps.isEmpty() ? null : steps.get(steps.size() - 1);
    }

    public Set<Cell> covered() {
        return covered;
    }

    /**
     * Moves the route on to the first step not done yet and gives it back, null at the end. A target
     * flown right over without its cell coming up as seen goes into unseen: it is done all the same,
     * and is not to be planned over again.
     */
    public Step update(double x, double z, Predicate<Cell> seen, Set<Cell> unseen) {
        while (!finished()) {
            Step step = steps.get(index);
            double distance = Math.hypot(centreX(step) - x, centreZ(step) - z);

            boolean done;
            if (step.target()) {
                done = coveredSeen(step, seen);
                if (!done && distance < TARGET_REACHED) {
                    if (!seen.test(step.cell())) unseen.add(step.cell());
                    done = true;
                }
            } else {
                done = distance < TURN_REACHED || passed(step, x, z);
            }
            if (!done) return step;

            //The next leg begins where this one ended: at the step when the account got there, and at
            //the account when a target was seen from further off, since the way on is from here then.
            boolean there = distance < TURN_REACHED;
            legX = there ? centreX(step) : x;
            legZ = there ? centreZ(step) : z;
            index++;
        }
        return null;
    }

    //whether the stop's own cell and every target within the path gap of it have been seen
    private boolean coveredSeen(Step step, Predicate<Cell> seen) {
        if (!seen.test(step.cell())) return false;
        for (int x = -pathGap; x <= pathGap; x++) {
            for (int z = Math.abs(x) - pathGap; z <= pathGap - Math.abs(x); z++) {
                Cell cell = new Cell(step.x() + x, step.z() + z);
                if (covered.contains(cell) && !seen.test(cell)) return false;
            }
        }
        return true;
    }

    //a turn is passed once the account is nearer the step after it than the turn itself is
    private boolean passed(Step step, double x, double z) {
        if (index + 1 >= steps.size()) return false;
        Step next = steps.get(index + 1);
        double fromHere = Math.hypot(centreX(next) - x, centreZ(next) - z);
        double fromStep = Math.hypot(centreX(next) - centreX(step), centreZ(next) - centreZ(step));
        return fromHere <= fromStep;
    }

    /**
     * The point to steer at, {x, z}: on the line of the leg being flown, a look-ahead past the place
     * on it nearest the account, and never past the step the leg ends at.
     */
    public double[] aim(double x, double z) {
        Step step = current();
        if (step == null) return null;

        double endX = centreX(step);
        double endZ = centreZ(step);
        double dx = endX - legX;
        double dz = endZ - legZ;
        double length = Math.hypot(dx, dz);
        if (length < 1) return new double[]{endX, endZ};

        double along = Math.max(0, ((x - legX) * dx + (z - legZ) * dz) / length);
        double ahead = Math.min(length, along + LOOK_AHEAD);
        return new double[]{legX + dx / length * ahead, legZ + dz / length * ahead};
    }

    /** How far the account is off the leg being flown, in blocks. */
    public double offRoute(double x, double z) {
        Step step = current();
        if (step == null) return 0;

        double dx = centreX(step) - legX;
        double dz = centreZ(step) - legZ;
        double lengthSquared = dx * dx + dz * dz;
        double t = lengthSquared == 0 ? 0 : Math.max(0, Math.min(1, ((x - legX) * dx + (z - legZ) * dz) / lengthSquared));
        return Math.hypot(x - (legX + dx * t), z - (legZ + dz * t));
    }
}
