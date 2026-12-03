package com.highwayscan.data;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Plans the overworld route of trail-follower's skip modes: over clusters of nether chunks, and from
 * each cluster to the next along the cheapest ground.
 *
 * Everything here is in cells. A cell is one nether chunk, which is eight by eight chunks of
 * overworld, and the route is flown in the overworld over the middles of them.
 *
 * The plan is made one cluster at a time. A search spreads out from where the route has got to,
 * every cell costing its weight, and the first target it reaches is the next cluster -- the nearest
 * by what the way there costs, not by the straight line -- and the way it was reached by is the way
 * flown. Over the cluster itself the route is a tour: in at the target reached, out at the side the
 * next cluster is on, each stop covering the cells within the path gap of it.
 *
 * Nothing in here knows about minecraft, so it can be tested on its own.
 */
public final class SkipPlanner {
    //how many cells of a cluster one tour takes on, and how many steps a plan may have; what is left
    //over is planned when the route gets there
    private static final int MAX_CLUSTER_CELLS = 2048;
    private static final int MAX_STEPS = 768;
    private static final int MAX_TOUR_PASSES = 12;
    //how far along a path one straight line may reach, in cells
    private static final int MAX_STRAIGHT = 64;

    private static final double DIAGONAL = Math.sqrt(2);
    private static final int[][] NEIGHBOURS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    public record Cell(int x, int z) {
    }

    /** One step of a route: a target is a cell to be covered, anything else is ground flown over on the way. */
    public record Step(int x, int z, boolean target) {
        public Cell cell() {
            return new Cell(x, z);
        }
    }

    /** The steps in the order flown, every target they cover between them, how many clusters that is, and how far a stop covers. */
    public record Plan(List<Step> steps, Set<Cell> covered, int clusters, int pathGap) {
    }

    /** What a cell of ground costs to cross. Anything under 1 counts as 1. */
    @FunctionalInterface
    public interface Ground {
        double weight(int x, int z);
    }

    //the searched square: its middle, how far it reaches, and the weights in it, each asked for once
    private final int originX, originZ, radius, width;
    private final double[] weights;

    private final double[] best;
    private final int[] from;

    private SkipPlanner(int originX, int originZ, int radius, Ground ground) {
        this.originX = originX;
        this.originZ = originZ;
        this.radius = radius;
        this.width = 2 * radius + 1;
        this.weights = new double[width * width];
        this.best = new double[width * width];
        this.from = new int[width * width];

        for (int z = -radius; z <= radius; z++) {
            for (int x = -radius; x <= radius; x++) {
                weights[index(originX + x, originZ + z)] = Math.max(1, ground.weight(originX + x, originZ + z));
            }
        }
    }

    private boolean inside(int x, int z) {
        return Math.abs(x - originX) <= radius && Math.abs(z - originZ) <= radius;
    }

    private int index(int x, int z) {
        return (z - originZ + radius) * width + (x - originX + radius);
    }

    private Cell cellAt(int index) {
        return new Cell(index % width - radius + originX, index / width - radius + originZ);
    }

    /**
     * A route from a cell over the targets within radius of it.
     *
     * @param clusterGap    how far apart two targets may be and still be one cluster, a square, in cells
     * @param pathGap       how far from a stop a target counts as covered by it, Manhattan, in cells
     * @param clustersAhead how many clusters to plan over
     */
    public static Plan plan(Cell start, Set<Cell> targets, Ground ground, int clusterGap, int pathGap, int clustersAhead, int radius) {
        SkipPlanner planner = new SkipPlanner(start.x(), start.z(), radius, ground);

        Set<Cell> left = new HashSet<>();
        for (Cell target : targets) if (planner.inside(target.x(), target.z())) left.add(target);

        List<Step> steps = new ArrayList<>();
        Set<Cell> covered = new HashSet<>();
        int clusters = 0;
        Cell at = start;

        while (clusters < clustersAhead && !left.isEmpty() && steps.size() < MAX_STEPS) {
            List<Cell> way = planner.pathToNearest(at, left);
            if (way == null) break;

            Cell entry = way.get(way.size() - 1);
            List<Cell> cluster = clusterAround(entry, left, clusterGap);

            Set<Cell> others = new HashSet<>(left);
            cluster.forEach(others::remove);

            Set<Cell> done = new HashSet<>();
            List<Cell> tour = tour(cluster, entry, exitOf(cluster, entry, others), pathGap, MAX_STEPS - steps.size(), done);

            planner.addTransit(steps, way);

            for (int i = 0; i < tour.size(); i++) {
                //a hop across ground the cluster does not cover is found a way over like any other
                if (i > 0 && chebyshev(tour.get(i - 1), tour.get(i)) > clusterGap + 2 * pathGap + 1) {
                    List<Cell> hop = planner.pathToNearest(tour.get(i - 1), Set.of(tour.get(i)));
                    if (hop != null) planner.addTransit(steps, hop);
                }
                steps.add(new Step(tour.get(i).x(), tour.get(i).z(), true));
            }

            covered.addAll(done);
            left.removeAll(done);
            at = tour.get(tour.size() - 1);
            clusters++;
        }

        return new Plan(steps, covered, clusters, pathGap);
    }

    //the turns of a path, its two ends left out: the start is where the route already is, and the end
    //is a stop of its own
    private void addTransit(List<Step> steps, List<Cell> path) {
        List<Cell> turns = straighten(path);
        for (int i = 1; i < turns.size() - 1; i++) steps.add(new Step(turns.get(i).x(), turns.get(i).z(), false));
    }

    //--- the weighted search -----------------------------------------------------------------------------

    private record Open(int index, double cost) {
    }

    /**
     * The cheapest way from a cell to whichever of the goals is cheapest to get to, both ends
     * included; null when none can be got to. Dijkstra over the eight neighbours: a step costs its
     * length times the average weight of the two cells, so a path costs the same both ways.
     */
    private List<Cell> pathToNearest(Cell start, Set<Cell> goals) {
        Arrays.fill(best, Double.MAX_VALUE);
        Arrays.fill(from, -1);

        PriorityQueue<Open> open = new PriorityQueue<>((a, b) -> Double.compare(a.cost(), b.cost()));
        int startIndex = index(start.x(), start.z());
        best[startIndex] = 0;
        open.add(new Open(startIndex, 0));

        while (!open.isEmpty()) {
            Open current = open.poll();
            //an entry a cheaper way has since replaced
            if (current.cost() > best[current.index()]) continue;

            Cell cell = cellAt(current.index());
            if (goals.contains(cell)) return backFrom(current.index());

            for (int[] n : NEIGHBOURS) {
                int x = cell.x() + n[0];
                int z = cell.z() + n[1];
                if (!inside(x, z)) continue;

                int next = index(x, z);
                double length = n[0] != 0 && n[1] != 0 ? DIAGONAL : 1;
                double cost = current.cost() + length * (weights[current.index()] + weights[next]) / 2;

                if (cost < best[next] - 1e-9) {
                    best[next] = cost;
                    from[next] = current.index();
                    open.add(new Open(next, cost));
                }
            }
        }

        return null;
    }

    private List<Cell> backFrom(int index) {
        List<Cell> path = new ArrayList<>();
        for (int i = index; i != -1; i = from[i]) path.add(cellAt(i));
        Collections.reverse(path);
        return path;
    }

    /** What a path costs, cell by cell. For the tests as much as for the straightening. */
    static double cost(List<Cell> path, Ground ground) {
        double cost = 0;
        for (int i = 1; i < path.size(); i++) {
            Cell a = path.get(i - 1);
            Cell b = path.get(i);
            cost += lineCost(a, b, ground);
        }
        return cost;
    }

    /** What flying straight from one cell's middle to another's costs: the weight of the ground under the line, along it. */
    static double lineCost(Cell a, Cell b, Ground ground) {
        double length = Math.hypot(b.x() - a.x(), b.z() - a.z());
        if (length == 0) return 0;

        int samples = (int) Math.ceil(length * 8);
        double sum = 0;
        for (int i = 0; i < samples; i++) {
            double t = (i + 0.5) / samples;
            int x = (int) Math.floor(a.x() + 0.5 + (b.x() - a.x()) * t);
            int z = (int) Math.floor(a.z() + 0.5 + (b.z() - a.z()) * t);
            sum += Math.max(1, ground.weight(x, z));
        }
        return sum * length / samples;
    }

    /**
     * The path with its steps run together wherever flying straight costs no more: the search only
     * knows eight directions, and over even ground that is a staircase where a line would do. Ground
     * the search went round stays gone round, since the line across it costs more.
     */
    private List<Cell> straighten(List<Cell> path) {
        Ground known = (x, z) -> inside(x, z) ? weights[index(x, z)] : 1;

        List<Cell> turns = new ArrayList<>();
        turns.add(path.get(0));

        int at = 0;
        while (at < path.size() - 1) {
            int reach = at + 1;
            double along = lineCost(path.get(at), path.get(at + 1), known);

            for (int to = at + 2; to < path.size() && to - at <= MAX_STRAIGHT; to++) {
                along += lineCost(path.get(to - 1), path.get(to), known);
                if (lineCost(path.get(at), path.get(to), known) <= along * 1.0001) reach = to;
            }

            turns.add(path.get(reach));
            at = reach;
        }

        return turns;
    }

    //--- the clusters -------------------------------------------------------------------------------------

    private static int chebyshev(Cell a, Cell b) {
        return Math.max(Math.abs(a.x() - b.x()), Math.abs(a.z() - b.z()));
    }

    private static int manhattan(Cell a, Cell b) {
        return Math.abs(a.x() - b.x()) + Math.abs(a.z() - b.z());
    }

    private static double distance(Cell a, Cell b) {
        return Math.hypot(a.x() - b.x(), a.z() - b.z());
    }

    /** Every target that can be got to from this one in steps of the gap; the nearest ones first, up to the limit. */
    private static List<Cell> clusterAround(Cell seed, Set<Cell> targets, int gap) {
        List<Cell> cluster = new ArrayList<>();
        Set<Cell> taken = new HashSet<>();
        ArrayDeque<Cell> frontier = new ArrayDeque<>();

        cluster.add(seed);
        taken.add(seed);
        frontier.add(seed);

        while (!frontier.isEmpty() && cluster.size() < MAX_CLUSTER_CELLS) {
            Cell at = frontier.poll();

            for (int x = -gap; x <= gap && cluster.size() < MAX_CLUSTER_CELLS; x++) {
                for (int z = -gap; z <= gap && cluster.size() < MAX_CLUSTER_CELLS; z++) {
                    Cell next = new Cell(at.x() + x, at.z() + z);
                    if (!targets.contains(next) || !taken.add(next)) continue;

                    cluster.add(next);
                    frontier.add(next);
                }
            }
        }

        return cluster;
    }

    /** The cell to leave a cluster by: the one nearest the next target outside it. Null when there is none, and the tour ends where it ends. */
    private static Cell exitOf(List<Cell> cluster, Cell entry, Set<Cell> others) {
        if (cluster.size() < 2 || others.isEmpty()) return null;

        long sumX = 0;
        long sumZ = 0;
        for (Cell cell : cluster) {
            sumX += cell.x();
            sumZ += cell.z();
        }
        Cell middle = new Cell((int) (sumX / cluster.size()), (int) (sumZ / cluster.size()));

        Cell next = nearest(others, middle, null);
        return nearest(cluster, next, entry);
    }

    private static Cell nearest(Iterable<Cell> cells, Cell to, Cell except) {
        Cell nearest = null;
        double bestDistance = Double.MAX_VALUE;
        for (Cell cell : cells) {
            if (cell.equals(except)) continue;
            double d = distance(cell, to);
            if (d < bestDistance) {
                bestDistance = d;
                nearest = cell;
            }
        }
        return nearest;
    }

    /**
     * The stops over one cluster: from the entry to the nearest cell not covered yet, again and
     * again, out at the exit -- and then shortened. Every cell the stops cover goes into covered.
     */
    private static List<Cell> tour(List<Cell> cluster, Cell entry, Cell exit, int pathGap, int maxStops, Set<Cell> covered) {
        List<Cell> left = new ArrayList<>(cluster);
        List<Cell> stops = new ArrayList<>();

        //the exit keeps its place at the end, whatever is covered from elsewhere
        if (exit != null) left.remove(exit);

        Cell at = entry;
        while (at != null && stops.size() < Math.max(1, maxStops - 1)) {
            Cell stop = at;
            stops.add(stop);
            left.removeIf(cell -> {
                if (manhattan(cell, stop) > pathGap) return false;
                covered.add(cell);
                return true;
            });
            at = nearest(left, stop, null);
        }

        if (exit != null) {
            stops.add(exit);
            covered.add(exit);
        }

        shorten(stops, exit != null);
        return stops;
    }

    //2-opt: a stretch of the tour turned round wherever that makes it shorter. The first stop stays
    //the first; the last one stays the last when the way out is given
    private static void shorten(List<Cell> stops, boolean keepEnd) {
        int size = stops.size();
        if (size < 3) return;

        for (int pass = 0; pass < MAX_TOUR_PASSES; pass++) {
            boolean improved = false;
            int lastEnd = keepEnd ? size - 2 : size - 1;

            for (int i = 1; i < lastEnd; i++) {
                for (int j = i + 1; j <= lastEnd; j++) {
                    double asItIs = distance(stops.get(i - 1), stops.get(i));
                    double turned = distance(stops.get(i - 1), stops.get(j));
                    if (j + 1 < size) {
                        asItIs += distance(stops.get(j), stops.get(j + 1));
                        turned += distance(stops.get(i), stops.get(j + 1));
                    }
                    if (turned >= asItIs - 1e-9) continue;

                    Collections.reverse(stops.subList(i, j + 1));
                    improved = true;
                }
            }

            if (!improved) return;
        }
    }

    //--- for the tests -----------------------------------------------------------------------------------------

    /** The raw path the search finds between two cells, before it is straightened. */
    static List<Cell> path(Cell start, Cell end, Ground ground, int radius) {
        return new SkipPlanner(start.x(), start.z(), radius, ground).pathToNearest(start, Set.of(end));
    }
}
