package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ChunkDataRegion;
import com.highwayscan.data.ChunkPosSerializable;
import com.highwayscan.data.RegionPos;
import com.highwayscan.data.SkipPlanner;
import com.highwayscan.data.SkipPlanner.Cell;
import com.highwayscan.data.SkipPlanner.Plan;
import com.highwayscan.data.SkipPlanner.Step;
import com.highwayscan.data.SkipRoute;
import com.highwayscan.data.SusLevels;
import com.highwayscan.data.ThinTrail;
import com.highwayscan.utils.ChatLog;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.network.MeteorExecutor;
import meteordevelopment.meteorclient.utils.world.Dimension;
import net.minecraft.util.math.ChunkPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Trail-follower's skip modes: the overworld flown over what the nether data says is worth a look.
 *
 * Every nether chunk is a cell of eight by eight overworld chunks. What a cell holds is read from the
 * nether regions -- its suspicion level, a checkout spot, a portal, a trail centre -- and says two things: whether
 * it is a target, which the cluster switches decide, and what it costs to fly over on the way between
 * two clusters, which the weights decide. {@link SkipPlanner} makes the route of that, off the client
 * thread, and {@link SkipRoute} flies it. A cell seen in the overworld is neither any more.
 *
 * The route is added to at its end while it is being flown, so it does not swing about: it is only
 * thrown away when the settings change, when the account has got far off it, or when a stop of it
 * cannot be got to.
 */
public final class SkipFlight {
    /** What a cell can hold, the most telling first; the radar draws a cell in the first one's colour. */
    public enum Kind { VeryHighSus, HighSus, NormalSus, Checkout, Portaled, Area1d12, TrailCenter, TrailCenter1d12, ThinTrailCenter }

    /** A cell worth something to the last plan, and the first thing it holds. */
    public record KindCell(Cell cell, Kind kind) {
    }

    //how many clusters one plan goes over, and how few stops left have the next one made
    private static final int CLUSTERS_AHEAD = 3;
    private static final int PLAN_AHEAD_STEPS = 8;

    //how far off the route the account may get before it is planned afresh from where it is
    private static final double OFF_ROUTE_BLOCKS = 6 * SkipRoute.CELL_BLOCKS;

    //how long after a plan that found nothing the next one is made
    private static final long EMPTY_RETRY_MS = 30_000;

    /** Everything a plan is made by. A route made by other settings than the present ones is thrown away. */
    private record Params(boolean area1d12, boolean newKinds, EnumSet<Kind> targets, List<Double> weights, double gapWeight,
                          int clusterGap, int pathGap, int range, double normal, double high, double veryHigh,
                          SusLevels rings, boolean checkoutsOn1d12) {
    }

    /** A finished plan on its way back to the client thread; generation says which route it was for. */
    private record Result(int generation, boolean append, Plan plan, List<KindCell> cells) {
    }

    private final TrailFollower f;
    private final ChatLog chat;

    public final SkipRoute route = new SkipRoute();

    //targets flown over, or at for too long, without coming up as seen: left alone for this run
    private final Set<Cell> setAside = new HashSet<>();

    private List<KindCell> cells = List.of();

    private Params params = null;
    private int generation = 0;
    private boolean planning = false;
    private volatile Result result = null;

    //when a plan last found nothing: one made from the account, and one to go on the route's end. Only
    //the first means there is nothing left -- the other leaves out what the route itself still covers
    private long emptyAt = 0;
    private long emptyAppendAt = 0;

    SkipFlight(TrailFollower follower, ChatLog chat) {
        this.f = follower;
        this.chat = chat;
    }

    void reset() {
        discardRoute();
        setAside.clear();
        cells = List.of();
        params = null;
    }

    /** The targets left alone for this run, as nether chunks, for the state kept across a disconnect. */
    List<ChunkPos> setAside() {
        return setAside.stream().map(cell -> new ChunkPos(cell.x(), cell.z())).toList();
    }

    void setAside(List<ChunkPos> cells) {
        for (ChunkPos cell : cells) setAside.add(new Cell(cell.x, cell.z));
    }

    //whatever is still being planned was for the route now gone
    private void discardRoute() {
        route.clear();
        generation++;
        planning = false;
        result = null;
        emptyAt = 0;
        emptyAppendAt = 0;
    }

    /** What the last plan read the nether data as, for the radar. */
    public List<KindCell> cells() {
        return cells;
    }

    private ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    static ChunkPos middleChunk(Step step) {
        int half = SkipRoute.CELL_CHUNKS / 2;
        return new ChunkPos(step.x() * SkipRoute.CELL_CHUNKS + half, step.z() * SkipRoute.CELL_CHUNKS + half);
    }

    private boolean seen(Cell cell) {
        return chunkData().seenInOverworld(new ChunkPos(cell.x(), cell.z()));
    }

    //--- flying the route -----------------------------------------------------------------------------------

    enum Answer { Flying, Planning, NothingLeft }

    /** Every tick: the route moved on; the chunk to fly to, or null when it is at its end. */
    ChunkPos advance() {
        Step step = route.update(mc.player.getX(), mc.player.getZ(), this::seen, setAside);
        return step == null ? null : middleChunk(step);
    }

    /** The point to steer at, {x, z}, or null without a route. */
    double[] aim() {
        return route.aim(mc.player.getX(), mc.player.getZ());
    }

    /**
     * With every decision: plans taken up and asked for. area1d12 flies Skip's targets, newKinds
     * SkipNew's; both, as a priority level of the two, flies them on one route.
     */
    Answer decide(boolean area1d12, boolean newKinds) {
        Params now = readParams(area1d12, newKinds);
        if (!now.equals(params)) {
            if (params != null) chat.debug("[TrailFollower] the skip settings changed -- planning afresh");
            discardRoute();
            params = now;
        }

        takeResult();

        double x = mc.player.getX();
        double z = mc.player.getZ();

        if (advance() != null && route.offRoute(x, z) > OFF_ROUTE_BLOCKS) {
            chat.debug("[TrailFollower] " + Math.round(route.offRoute(x, z)) + " blocks off the skip route -- planning afresh from here");
            discardRoute();
        }

        if (route.finished()) {
            //an account that had nothing left still has nothing left while it looks again
            boolean lost = emptyAt != 0;
            if (!lost || longAgo(emptyAt)) request(SkipRoute.cellOf(x, z), false);
            return lost ? Answer.NothingLeft : Answer.Planning;
        }

        if (route.remaining() <= PLAN_AHEAD_STEPS && longAgo(emptyAppendAt)) request(route.last().cell(), true);
        return Answer.Flying;
    }

    private static boolean longAgo(long at) {
        return System.currentTimeMillis() - at >= EMPTY_RETRY_MS;
    }

    /** The flight got no nearer to the step it is at: the target it leads to is set aside, and the rest planned afresh. */
    void giveUpStep() {
        for (int i = route.index(); i < route.steps.size(); i++) {
            Step step = route.steps.get(i);
            if (!step.target()) continue;
            setAside.add(step.cell());
            break;
        }
        discardRoute();
    }

    private void takeResult() {
        Result done = result;
        if (done == null) return;
        result = null;
        if (done.generation() != generation) return;

        planning = false;
        cells = done.cells();

        if (done.plan().steps().isEmpty()) {
            if (done.append()) emptyAppendAt = System.currentTimeMillis();
            else emptyAt = System.currentTimeMillis();
            return;
        }
        emptyAt = 0;

        if (done.append()) route.append(done.plan());
        else route.set(done.plan(), mc.player.getX(), mc.player.getZ());

        long stops = done.plan().steps().stream().filter(Step::target).count();
        chat.debug("[TrailFollower] skip route " + (done.append() ? "carried on" : "planned") + ": " + stops + " stop(s) over "
            + done.plan().covered().size() + " spot(s) in " + done.plan().clusters() + " cluster(s)");
    }

    //--- planning ----------------------------------------------------------------------------------------------

    private Params readParams(boolean area1d12, boolean newKinds) {
        EnumSet<Kind> targets = EnumSet.noneOf(Kind.class);
        if (area1d12) targets.add(Kind.Area1d12);
        if (newKinds) {
            if (f.clusterVeryHighSus.get()) targets.add(Kind.VeryHighSus);
            if (f.clusterHighSus.get()) targets.add(Kind.HighSus);
            if (f.clusterNormalSus.get()) targets.add(Kind.NormalSus);
            if (f.clusterCheckouts.get()) targets.add(Kind.Checkout);
            if (f.clusterPortaled.get()) targets.add(Kind.Portaled);
            if (f.clusterTrailCenters.get()) targets.add(Kind.TrailCenter);
            if (f.clusterThinTrailCenters.get()) targets.add(Kind.ThinTrailCenter);
        }

        List<Double> weights = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            weights.add(switch (kind) {
                case VeryHighSus, Area1d12 -> 1.0;
                case HighSus -> f.weightHighSus.get();
                case NormalSus -> f.weightNormalSus.get();
                case Checkout -> f.weightCheckouts.get();
                case Portaled -> f.weightPortaled.get();
                case TrailCenter, TrailCenter1d12 -> f.weightTrailCenters.get();
                case ThinTrailCenter -> f.weightThinTrailCenters.get();
            });
        }

        double normal = f.skipNormalSusLvl.get();
        PortalSkipDetector detector = PortalSkipDetector.get();
        return new Params(area1d12, newKinds, targets, weights, f.weightGap.get(), f.skipClusterGap.get(), f.skipPathGap.get(), f.skipRange.get(),
            normal, f.skipHighSusLvl.get(), detector.veryHighSusLvlThresh.get(), detector.ringsOver(normal), !f.ignoreAreasOn1d12.get());
    }

    /**
     * Asks for a plan from a cell. Nothing is planned until every nether region in range is in memory:
     * in the overworld they are read from disk in the background, and this is asked again until then.
     */
    private void request(Cell from, boolean append) {
        if (planning) return;

        Params p = params;
        List<ChunkDataRegion> regions = regionsAround(from, p.range());
        if (regions == null) return;

        planning = true;
        int forRoute = generation;
        Set<Cell> leaveOut = new HashSet<>(setAside);
        if (append) leaveOut.addAll(route.covered());
        //the filter as it stands now: a trailing bound moves every tick, which is no reason to plan afresh
        TrailFollower.FilterBounds bounds = f.filterBounds();

        MeteorExecutor.execute(() -> {
            Result made;
            try {
                made = plan(p, regions, from, leaveOut, bounds, append, forRoute);
            } catch (RuntimeException e) {
                HighwayScanAddon.LOG.error("TrailFollower: planning the skip route failed", e);
                made = new Result(forRoute, append, new Plan(List.of(), Set.of(), 0, p.pathGap()), List.of());
            }
            result = made;
        });
    }

    /** The nether regions a plan from a cell reads, or null while one of them is still being read in, which asking starts. */
    private List<ChunkDataRegion> regionsAround(Cell from, int range) {
        List<ChunkDataRegion> regions = new ArrayList<>();
        boolean loaded = true;

        int reach = range + Kinds.RIM;
        for (int rx = RegionPos.toRegionCoord(from.x() - reach); rx <= RegionPos.toRegionCoord(from.x() + reach); rx++) {
            for (int rz = RegionPos.toRegionCoord(from.z() - reach); rz <= RegionPos.toRegionCoord(from.z() + reach); rz++) {
                ChunkDataRegion region = chunkData().regionIfLoaded(new RegionPos(rx, rz), Dimension.Nether);
                if (region == null) loaded = false;
                else regions.add(region);
            }
        }

        return loaded ? regions : null;
    }

    private static Kinds read(Params p, List<ChunkDataRegion> regions, Cell from) {
        Kinds kinds = new Kinds(from, p.range());
        for (ChunkDataRegion region : regions) {
            if (p.area1d12()) kinds.read1d12(region);
            if (p.newKinds()) kinds.read(region, p);
        }
        if (p.newKinds()) kinds.findTrailCenters();
        for (ChunkDataRegion region : regions) kinds.dropSeen(region);
        return kinds;
    }

    //--- how near the nearest target is, for trail-follower's priority levels ---------------------------------

    //how long a look holds, and how many cells the account may get from where it was made
    private static final long PROBE_MS = 15_000;
    private static final int PROBE_MOVED_CELLS = 4;

    //what a look found: the target nearest the cell it was made from, null for none
    private record Probe(Params params, Cell from, long at, Cell nearest) {
    }

    private volatile Probe probe = null;
    private volatile boolean probing = false;

    /**
     * How far, in blocks, the nearest target of the given skip modes lies from the account, of those
     * within skip-range: MAX_VALUE for none, NaN while that is not known yet. Looked up in the
     * background, and again once the last look is old or was made some way off.
     */
    double nearestTarget(boolean area1d12, boolean newKinds) {
        Params p = readParams(area1d12, newKinds);
        Cell here = SkipRoute.cellOf(mc.player.getX(), mc.player.getZ());

        Probe known = probe;
        if (known != null && !known.params().equals(p)) known = null;

        boolean fresh = known != null && System.currentTimeMillis() - known.at() < PROBE_MS
            && Math.max(Math.abs(known.from().x() - here.x()), Math.abs(known.from().z() - here.z())) <= PROBE_MOVED_CELLS;
        if (!fresh) startProbe(p, here);

        if (known == null) return Double.NaN;
        if (known.nearest() == null) return Double.MAX_VALUE;

        double half = SkipRoute.CELL_BLOCKS / 2.0;
        return Math.hypot(known.nearest().x() * SkipRoute.CELL_BLOCKS + half - mc.player.getX(),
            known.nearest().z() * SkipRoute.CELL_BLOCKS + half - mc.player.getZ());
    }

    /** A plan from the account came back empty: so does the look, until the next one is made. */
    void noteNothingLeft(boolean area1d12, boolean newKinds) {
        probe = new Probe(readParams(area1d12, newKinds), SkipRoute.cellOf(mc.player.getX(), mc.player.getZ()), System.currentTimeMillis(), null);
    }

    private void startProbe(Params p, Cell from) {
        if (probing) return;
        List<ChunkDataRegion> regions = regionsAround(from, p.range());
        if (regions == null) return;

        probing = true;
        Set<Cell> leaveOut = new HashSet<>(setAside);
        TrailFollower.FilterBounds bounds = f.filterBounds();

        MeteorExecutor.execute(() -> {
            try {
                Kinds kinds = read(p, regions, from);
                int targetBits = targetBits(p);
                Cell nearest = null;
                double best = Double.MAX_VALUE;

                for (int z = from.z() - p.range(); z <= from.z() + p.range(); z++) {
                    for (int x = from.x() - p.range(); x <= from.x() + p.range(); x++) {
                        if ((kinds.at(x, z) & targetBits) == 0) continue;
                        Cell cell = new Cell(x, z);
                        if (leaveOut.contains(cell) || filtered(bounds, cell)) continue;
                        double distance = Math.hypot(x - from.x(), z - from.z());
                        if (distance < best) {
                            best = distance;
                            nearest = cell;
                        }
                    }
                }

                probe = new Probe(p, from, System.currentTimeMillis(), nearest);
            } catch (RuntimeException e) {
                HighwayScanAddon.LOG.error("TrailFollower: looking for skip targets failed", e);
            } finally {
                probing = false;
            }
        });
    }

    private static int targetBits(Params p) {
        int bits = 0;
        for (Kind kind : p.targets()) bits |= 1 << kind.ordinal();
        return bits;
    }

    /** The nether data in range read into cells, and the route over them. Off the client thread; the regions' maps are concurrent. */
    /** Whether a cell lies outside trail-follower's filter, tested at its middle in overworld blocks. */
    private static boolean filtered(TrailFollower.FilterBounds bounds, Cell cell) {
        int half = SkipRoute.CELL_BLOCKS / 2;
        return bounds != null && bounds.outside(cell.x() * SkipRoute.CELL_BLOCKS + half, cell.z() * SkipRoute.CELL_BLOCKS + half);
    }

    private static Result plan(Params p, List<ChunkDataRegion> regions, Cell from, Set<Cell> leaveOut, TrailFollower.FilterBounds bounds, boolean append, int generation) {
        Kinds kinds = read(p, regions, from);

        int targetBits = targetBits(p);

        Set<Cell> targets = new HashSet<>();
        List<KindCell> found = new ArrayList<>();
        for (int z = from.z() - p.range(); z <= from.z() + p.range(); z++) {
            for (int x = from.x() - p.range(); x <= from.x() + p.range(); x++) {
                int here = kinds.at(x, z);
                if (here == 0) continue;

                Cell cell = new Cell(x, z);
                found.add(new KindCell(cell, Kind.values()[Integer.numberOfTrailingZeros(here)]));
                if ((here & targetBits) != 0 && !leaveOut.contains(cell) && !filtered(bounds, cell)) targets.add(cell);
            }
        }

        //the cheapest thing a cell holds is what it costs, whether or not that is clustered
        Plan plan = SkipPlanner.plan(from, targets, (x, z) -> {
            int here = kinds.at(x, z);
            double weight = p.gapWeight();
            for (int kind = 0; here != 0; kind++, here >>= 1) {
                if ((here & 1) != 0) weight = Math.min(weight, p.weights().get(kind));
            }
            return weight;
        }, p.clusterGap(), p.pathGap(), CLUSTERS_AHEAD, p.range());

        return new Result(generation, append, plan, found);
    }

    /** What every cell within range holds, a bit for each kind. */
    private static final class Kinds {
        //the edge past the range that the trail scans look over
        static final int RIM = (int) AreaAnalysis.TRAIL_CENTER_RADIUS;

        private final int originX, originZ, width;
        private final byte[] ground;
        private final int[] kinds;

        Kinds(Cell middle, int range) {
            originX = middle.x() - range - RIM;
            originZ = middle.z() - range - RIM;
            width = 2 * (range + RIM) + 1;
            kinds = new int[width * width];
            ground = new byte[width * width];
            Arrays.fill(ground, (byte) ThinTrail.UNKNOWN);
        }

        private int index(int x, int z) {
            int column = x - originX;
            int row = z - originZ;
            return column < 0 || row < 0 || column >= width || row >= width ? -1 : row * width + column;
        }

        int at(int x, int z) {
            int index = index(x, z);
            return index < 0 ? 0 : kinds[index];
        }

        private void add(ChunkPosSerializable chunk, Kind kind) {
            int index = index(chunk.x, chunk.z);
            if (index >= 0) kinds[index] |= 1 << kind.ordinal();
        }

        private void addAll(Map<ChunkPosSerializable, Integer> map, Kind kind) {
            map.forEach((chunk, value) -> {
                if (value > 0) add(chunk, kind);
            });
        }

        void read1d12(ChunkDataRegion region) {
            addAll(region.d12SusAreaCenters, Kind.Area1d12);
            addAll(region.trailCenters1d12, Kind.TrailCenter1d12);
        }

        void read(ChunkDataRegion region, Params p) {
            addAll(region.trailCenters, Kind.TrailCenter);
            addAll(region.thinTrailCentersR2, Kind.ThinTrailCenter);
            addAll(region.portaled, Kind.Portaled);

            region.checkoutCandidates.forEach((chunk, value) -> {
                if (value == 1 && (p.checkoutsOn1d12() || !SusLevels.oldTerrain(region, chunk))) add(chunk, Kind.Checkout);
            });

            for (ChunkPosSerializable chunk : region.susLvl.keySet()) {
                double level = SusLevels.own(region, chunk);
                if (Double.isNaN(level)) continue;
                level += p.rings().surroundingWeight(region, chunk);

                if (level > p.veryHigh()) add(chunk, Kind.VeryHighSus);
                else if (level > p.high()) add(chunk, Kind.HighSus);
                else if (level > p.normal()) add(chunk, Kind.NormalSus);
            }

            region.oldChunks.forEach((chunk, value) -> {
                int index = index(chunk.x, chunk.z);
                if (index < 0 || !region.terrainAge.containsKey(chunk)) return;
                ground[index] = (byte) (value == 1 ? ThinTrail.OLD : ThinTrail.NOT_OLD);
            });
        }

        /**
         * The middles of trails worked out from the ground itself, beside the ones area-analysis wrote
         * down: ground recorded before it was on, or before it knew thin ones, has them too.
         */
        void findTrailCenters() {
            for (int row = RIM; row < width - RIM; row++) {
                for (int column = RIM; column < width - RIM; column++) {
                    if (groundAt(column, row) != ThinTrail.OLD) continue;
                    if (ThinTrail.centerAt(this::groundAt, column, row, AreaAnalysis.THIN_TRAIL_RADIUS) != ThinTrail.Verdict.CENTER) continue;

                    kinds[row * width + column] |= 1 << Kind.ThinTrailCenter.ordinal();
                    //a square of old ground has the diamond in it, so only these can be the wider kind
                    if (oldSquare(column, row)) kinds[row * width + column] |= 1 << Kind.TrailCenter.ordinal();
                }
            }
        }

        private int groundAt(int column, int row) {
            return ground[row * width + column];
        }

        private boolean oldSquare(int column, int row) {
            for (int dz = -RIM; dz <= RIM; dz++) {
                for (int dx = -RIM; dx <= RIM; dx++) {
                    if (groundAt(column + dx, row + dz) != ThinTrail.OLD) return false;
                }
            }
            return true;
        }

        void dropSeen(ChunkDataRegion region) {
            for (ChunkPosSerializable chunk : region.seenInOverworld.keySet()) {
                int index = index(chunk.x, chunk.z);
                if (index >= 0) kinds[index] = 0;
            }
        }
    }
}
