package com.highwayscan.data;

import com.highwayscan.modules.NetherHighways;

import java.util.ArrayList;
import java.util.List;

/**
 * How to get from one place to another, and what it costs. Pure arithmetic over NetherHighways --
 * no client classes anywhere in here, so the routing can be run and checked on its own, away from
 * a running game. The travel module does the driving; this only decides where to go.
 *
 * Everything is priced per overworld block of ground covered, whichever dimension the ground is
 * covered in. A nether block is eight of them, so a cost of 3 in the nether against 12 in the
 * overworld is a four-to-one preference on top of the eight-to-one the dimension already gives,
 * and a highway at 1 is twelve times better than flying it in the overworld. Those numbers are
 * roughly what the three actually do: a bounce along a paved highway covers ground about twelve
 * times as fast as an overworld elytra flight, and the open nether about four.
 *
 * The routes it weighs up are the ones there are: fly it in the overworld, fly it across the open
 * nether, or ride the highways. Every route pays for a portal at each end it needs one, so a short
 * hop does not go through the nether for the sake of it.
 *
 * Any highway will do, not only the ones through the origin: both ends are hung off every road in
 * NetherHighways in turn -- cardinals, diagonals, ring roads, the diamonds, the 100k grid and the
 * two named ones -- and the best pair of them wins. Two roads are changed between where they run
 * closest, which for roads that cross is the crossing itself and costs nothing, and for two rings
 * is the gap between them, paid at the open-nether rate. A route over three roads is not
 * considered; with everything crossing the cardinals somewhere, two is nearly always the answer.
 */
public class TravelRoute {

    /** The two dimensions travel knows how to move between. */
    public enum Dim { OVERWORLD, NETHER }

    /** One nether block of ground is this many overworld blocks of ground. */
    public static final double NETHER_SCALE = 8;

    /** How far (blocks) off a road's centre line still reads as standing on the road, for the route's note. */
    public static final double ON_ROAD_GAP = 4;

    public enum LegKind {
        /** Build a portal here and step through it; the position is where it comes out. */
        PORTAL,
        /** Fly there across whatever is in the way. */
        OPEN,
        /** Ride a highway there: a straight run along one road, corner to corner. */
        HIGHWAY
    }

    public static class Leg {
        public final LegKind kind;
        public final Dim dim;
        /** Where the leg ends, in its own dimension's coordinates. */
        public final double x, z;
        /** What this leg is, for the log. */
        public final String what;

        public Leg(LegKind kind, Dim dim, double x, double z, String what){
            this.kind = kind;
            this.dim = dim;
            this.x = x;
            this.z = z;
            this.what = what;
        }

        @Override
        public String toString(){
            return kind + " " + dim + " " + Math.round(x) + " " + Math.round(z) + " (" + what + ")";
        }
    }

    public static class Costs {
        public final double highway, nether, overworld, portal;

        public Costs(double highway, double nether, double overworld, double portal){
            this.highway = highway;
            this.nether = nether;
            this.overworld = overworld;
            this.portal = portal;
        }
    }

    public static class Plan {
        public final List<Leg> legs;
        public final double cost;
        public final String what;
        /** Something worth saying about the route, or null -- the start being on a road already. */
        public final String note;

        public Plan(List<Leg> legs, double cost, String what){
            this(legs, cost, what, null);
        }

        public Plan(List<Leg> legs, double cost, String what, String note){
            this.legs = legs;
            this.cost = cost;
            this.what = what;
            this.note = note;
        }

        @Override
        public String toString(){
            return what + ", cost " + Math.round(cost) + ", " + legs.size() + " legs";
        }
    }

    /**
     * The cheapest of the routes on offer. Never null: flying it in the goal's own dimension is
     * always possible, however dear.
     */
    public static Plan plan(double startX, double startZ, Dim startDim,
                            double goalX, double goalZ, Dim goalDim,
                            Costs costs, boolean useHighways){
        return plan(startX, startZ, startDim, goalX, goalZ, goalDim, costs, useHighways, 0);
    }

    /**
     * The same, with how far (nether blocks, sideways) the start may be from a road and still count
     * as on it: from there a highway route has no flight over to the road -- the ride starts where
     * the account is, and the highway leg's own walk up gets it onto the road.
     */
    public static Plan plan(double startX, double startZ, Dim startDim,
                            double goalX, double goalZ, Dim goalDim,
                            Costs costs, boolean useHighways, double nearRoad){

        double startOwX = toOverworld(startX, startDim), startOwZ = toOverworld(startZ, startDim);
        double goalOwX  = toOverworld(goalX, goalDim),   goalOwZ  = toOverworld(goalZ, goalDim);

        Plan best = overworldRoute(startOwX, startOwZ, startDim, goalOwX, goalOwZ, goalDim, costs);
        best = cheaper(best, netherRoute(startOwX, startOwZ, startDim, goalOwX, goalOwZ, goalDim, costs));

        if(useHighways){
            best = cheaper(best, highwayRoute(startOwX, startOwZ, startDim, goalOwX, goalOwZ, goalDim, costs, nearRoad));
        }

        return best;
    }

    //--- the routes -----------------------------------------------------------------------------

    //Fly it in the overworld. A portal at either end when the account or the goal is in the nether:
    //a portal built in the nether comes out eight times further from the origin, and one built in
    //the overworld eight times closer, so no travel is needed to line either end up.
    private static Plan overworldRoute(double startOwX, double startOwZ, Dim startDim,
                                       double goalOwX, double goalOwZ, Dim goalDim, Costs costs){
        List<Leg> legs = new ArrayList<>();
        double cost = 0;

        if(startDim != Dim.OVERWORLD){
            legs.add(new Leg(LegKind.PORTAL, Dim.OVERWORLD, startOwX, startOwZ, "portal up to the overworld"));
            cost += costs.portal;
        }

        double distance = Math.hypot(goalOwX - startOwX, goalOwZ - startOwZ);
        if(distance > 0){
            legs.add(new Leg(LegKind.OPEN, Dim.OVERWORLD, goalOwX, goalOwZ, "fly it in the overworld"));
            cost += distance * costs.overworld;
        }

        cost += arrivalPortal(legs, goalOwX, goalOwZ, goalDim, Dim.OVERWORLD, costs);

        return new Plan(legs, cost, "overworld");
    }

    //Fly it across the open nether: eight times less ground for whatever the nether costs.
    private static Plan netherRoute(double startOwX, double startOwZ, Dim startDim,
                                    double goalOwX, double goalOwZ, Dim goalDim, Costs costs){
        List<Leg> legs = new ArrayList<>();
        double cost = 0;

        double startNeX = toNether(startOwX), startNeZ = toNether(startOwZ);
        double goalNeX = toNether(goalOwX), goalNeZ = toNether(goalOwZ);

        if(startDim != Dim.NETHER){
            legs.add(new Leg(LegKind.PORTAL, Dim.NETHER, startNeX, startNeZ, "portal down to the nether"));
            cost += costs.portal;
        }

        cost += open(legs, startNeX, startNeZ, goalNeX, goalNeZ, costs, "fly it across the nether");
        cost += arrivalPortal(legs, goalOwX, goalOwZ, goalDim, Dim.NETHER, costs);

        return new Plan(legs, cost, "nether");
    }

    /**
     * Ride the roads: out to one, along it, over to another where that is worth it, along that one,
     * and off it at the far end. Every road is tried for both ends, so the one that gets used is
     * whichever pair is cheapest and not whichever happens to be nearest.
     */
    private static Plan highwayRoute(double startOwX, double startOwZ, Dim startDim,
                                     double goalOwX, double goalOwZ, Dim goalDim, Costs costs, double nearRoad){
        double startNeX = toNether(startOwX), startNeZ = toNether(startOwZ);
        double goalNeX = toNether(goalOwX), goalNeZ = toNether(goalOwZ);

        List<NetherHighways.Highway> roads = NetherHighways.all();

        double perBlock = NETHER_SCALE * costs.nether;
        double perBlockOn = NETHER_SCALE * costs.highway;

        Attach[] onA = new Attach[roads.size()];
        Attach[] onB = new Attach[roads.size()];

        for(int i = 0; i < roads.size(); i++){
            onA[i] = attach(roads.get(i), startNeX, startNeZ);
            onB[i] = attach(roads.get(i), goalNeX, goalNeZ);
        }

        double bestCost = Double.MAX_VALUE;
        int bestA = -1, bestB = -1;
        Transfer bestTransfer = null;

        for(int i = 0; i < roads.size(); i++){
            //Off to the road and back again is paid whichever way the middle goes, so a road whose
            //two ends alone already cost more than the best whole route cannot win.
            double ends = (onA[i].gap + onB[i].gap) * perBlock;
            if(ends >= bestCost) continue;

            //one road the whole way
            double alone = ends + alongDistance(roads.get(i), onA[i].along, onB[i].along) * perBlockOn;

            if(alone < bestCost){
                bestCost = alone;
                bestA = i;
                bestB = i;
                bestTransfer = null;
            }

            for(int j = 0; j < roads.size(); j++){
                if(j == i) continue;

                double bothEnds = (onA[i].gap + onB[j].gap) * perBlock;
                if(bothEnds >= bestCost) continue;

                Transfer transfer = closest(roads.get(i), roads.get(j));

                double pair = bothEnds
                    + alongDistance(roads.get(i), onA[i].along, transfer.alongA) * perBlockOn
                    + transfer.gap * perBlock
                    + alongDistance(roads.get(j), transfer.alongB, onB[j].along) * perBlockOn;

                if(pair < bestCost){
                    bestCost = pair;
                    bestA = i;
                    bestB = j;
                    bestTransfer = transfer;
                }
            }
        }

        if(bestA < 0) return null;

        //--- the same route again, as legs ---------------------------------------------------------
        List<Leg> legs = new ArrayList<>();
        double cost = 0;

        if(startDim != Dim.NETHER){
            legs.add(new Leg(LegKind.PORTAL, Dim.NETHER, startNeX, startNeZ, "portal down to the nether"));
            cost += costs.portal;
        }

        NetherHighways.Highway roadA = roads.get(bestA);
        NetherHighways.Highway roadB = roads.get(bestB);

        /*
         * Already on the road, or near enough that the highway leg's own walk up gets there: no
         * flight over to it. Planned as a flight, that leg went at a point on the road's centre
         * line at y 64 -- inside the rock the road is a tunnel through -- stalled there and was
         * walked, when the account had been standing on the road the whole time. The ride starts
         * from where the account is; the walk onto the road is the highway leg's to make.
         */
        String note = null;

        if(onA[bestA].gap <= nearRoad){
            note = (onA[bestA].gap <= ON_ROAD_GAP ? "already on the " : "within " + Math.round(onA[bestA].gap) + " blocks of the ")
                + roadA.label + " -- no flight over to it, the ride starts here";
        } else {
            cost += open(legs, startNeX, startNeZ, onA[bestA].x, onA[bestA].z, costs, "over to the " + roadA.label);
        }

        if(bestTransfer == null){
            cost += ride(legs, roadA, onA[bestA].along, onB[bestB].along, costs, "along the " + roadA.label);
        } else {
            cost += ride(legs, roadA, onA[bestA].along, bestTransfer.alongA, costs, "along the " + roadA.label);
            cost += open(legs, bestTransfer.x1, bestTransfer.z1, bestTransfer.x2, bestTransfer.z2, costs, "across to the " + roadB.label);
            cost += ride(legs, roadB, bestTransfer.alongB, onB[bestB].along, costs, "along the " + roadB.label);
        }

        cost += open(legs, onB[bestB].x, onB[bestB].z, goalNeX, goalNeZ, costs, "off the road to the goal");
        cost += arrivalPortal(legs, goalOwX, goalOwZ, goalDim, Dim.NETHER, costs);

        return new Plan(legs, cost, "highway", note);
    }

    //--- the pieces they are built from -----------------------------------------------------------

    //a flight across open nether, priced per overworld block of ground it covers
    private static double open(List<Leg> legs, double fromX, double fromZ, double toX, double toZ, Costs costs, String what){
        double distance = Math.hypot(toX - fromX, toZ - fromZ);
        if(distance <= 0.5) return 0;

        legs.add(new Leg(LegKind.OPEN, Dim.NETHER, toX, toZ, what));
        return distance * NETHER_SCALE * costs.nether;
    }

    /**
     * A ride along one road, as one leg per straight run of it: a ring road is ridden round its
     * corners, so the corners passed on the way are legs of their own and the flight between two
     * of them is a straight line, which is what a highway leg has to be.
     */
    private static double ride(List<Leg> legs, NetherHighways.Highway road, double fromAlong, double toAlong, Costs costs, String what){
        double distance = alongDistance(road, fromAlong, toAlong);
        if(distance <= 0.5) return 0;

        double[] marks = marks(road);
        double perimeter = marks[marks.length - 1];

        //which way round: on a closed road the shorter way, which may be the one that wraps
        boolean forwards = toAlong >= fromAlong;
        if(road.closed && Math.abs(toAlong - fromAlong) > perimeter / 2) forwards = !forwards;

        double at = fromAlong;

        //the corners passed on the way there, in order
        for(int guard = 0; guard < marks.length * 2; guard++){
            double next = nextCorner(marks, perimeter, at, forwards, road.closed);
            if(next < 0) break;

            double toNext = walked(at, next, forwards, perimeter, road.closed);
            double left = walked(at, toAlong, forwards, perimeter, road.closed);

            if(toNext >= left || toNext <= 0.5) break;

            double[] point = pointAt(road, marks, next);
            legs.add(new Leg(LegKind.HIGHWAY, Dim.NETHER, point[0], point[1], what + ", to its corner"));
            at = next;
        }

        double[] end = pointAt(road, marks, toAlong);
        legs.add(new Leg(LegKind.HIGHWAY, Dim.NETHER, end[0], end[1], what));

        return distance * NETHER_SCALE * costs.highway;
    }

    /**
     * The last portal, when the route travelled in the other dimension from the one the goal is
     * in. travelledIn is passed rather than read off the last leg: a route with nothing to travel
     * -- the goal is where the account already stands, one dimension up -- has no last leg to read
     * it from, and still has a portal to take.
     */
    private static double arrivalPortal(List<Leg> legs, double goalOwX, double goalOwZ, Dim goalDim, Dim travelledIn, Costs costs){
        if(travelledIn == goalDim) return 0;

        if(goalDim == Dim.OVERWORLD){
            legs.add(new Leg(LegKind.PORTAL, Dim.OVERWORLD, goalOwX, goalOwZ, "portal up to the goal"));
        } else {
            legs.add(new Leg(LegKind.PORTAL, Dim.NETHER, toNether(goalOwX), toNether(goalOwZ), "portal down to the goal"));
        }

        return costs.portal;
    }

    private static Plan cheaper(Plan a, Plan b){
        if(a == null) return b;
        if(b == null) return a;
        return b.cost < a.cost ? b : a;
    }

    //--- where things are on a road -----------------------------------------------------------------

    /** A place hung off a road: the point on it, how far off the road the place is, and how far along. */
    public static class Attach {
        public final double x, z, gap, along;

        Attach(double x, double z, double gap, double along){
            this.x = x;
            this.z = z;
            this.gap = gap;
            this.along = along;
        }
    }

    /** Where two roads run closest: a point on each, how far apart they are, and how far along each. */
    public static class Transfer {
        public final double x1, z1, x2, z2, gap, alongA, alongB;

        Transfer(double x1, double z1, double x2, double z2, double gap, double alongA, double alongB){
            this.x1 = x1;
            this.z1 = z1;
            this.x2 = x2;
            this.z2 = z2;
            this.gap = gap;
            this.alongA = alongA;
            this.alongB = alongB;
        }
    }

    //the distance from the road's start to each of its corners, the last being the whole length
    private static double[] marks(NetherHighways.Highway road){
        int corners = road.xs.length;
        int runs = road.closed ? corners : corners - 1;

        double[] marks = new double[runs + 1];

        for(int i = 0; i < runs; i++){
            int next = (i + 1) % corners;
            marks[i + 1] = marks[i] + Math.hypot(road.xs[next] - road.xs[i], road.zs[next] - road.zs[i]);
        }

        return marks;
    }

    public static Attach attach(NetherHighways.Highway road, double x, double z){
        double[] marks = marks(road);
        int corners = road.xs.length;
        int runs = marks.length - 1;

        double bestGap = Double.MAX_VALUE, bestX = road.xs[0], bestZ = road.zs[0], bestAlong = 0;

        for(int i = 0; i < runs; i++){
            int next = (i + 1) % corners;

            double t = along(road.xs[i], road.zs[i], road.xs[next], road.zs[next], x, z);
            double px = road.xs[i] + (road.xs[next] - road.xs[i]) * t;
            double pz = road.zs[i] + (road.zs[next] - road.zs[i]) * t;
            double gap = Math.hypot(x - px, z - pz);

            if(gap < bestGap){
                bestGap = gap;
                bestX = px;
                bestZ = pz;
                bestAlong = marks[i] + (marks[i + 1] - marks[i]) * t;
            }
        }

        return new Attach(bestX, bestZ, bestGap, bestAlong);
    }

    /** How far apart two places on the same road are, following the road. */
    public static double alongDistance(NetherHighways.Highway road, double a, double b){
        double straight = Math.abs(a - b);
        if(!road.closed) return straight;

        double[] marks = marks(road);
        double perimeter = marks[marks.length - 1];

        return Math.min(straight, perimeter - straight);
    }

    /**
     * Where two roads come nearest each other. Roads that cross meet at the crossing and the gap is
     * nothing, which is what makes changing roads there free; two that never touch -- one ring
     * inside another -- meet across the gap between them, which is flown.
     */
    public static Transfer closest(NetherHighways.Highway a, NetherHighways.Highway b){
        double[] marksA = marks(a), marksB = marks(b);

        double bestGap = Double.MAX_VALUE;
        double bx1 = a.xs[0], bz1 = a.zs[0], bx2 = b.xs[0], bz2 = b.zs[0], bAlongA = 0, bAlongB = 0;

        for(int i = 0; i < marksA.length - 1; i++){
            int ai = (i + 1) % a.xs.length;

            for(int j = 0; j < marksB.length - 1; j++){
                int bi = (j + 1) % b.xs.length;

                double[] near = closestOnSegments(
                    a.xs[i], a.zs[i], a.xs[ai], a.zs[ai],
                    b.xs[j], b.zs[j], b.xs[bi], b.zs[bi]);

                if(near[4] < bestGap){
                    bestGap = near[4];
                    bx1 = near[0];
                    bz1 = near[1];
                    bx2 = near[2];
                    bz2 = near[3];
                    bAlongA = marksA[i] + (marksA[i + 1] - marksA[i]) * near[5];
                    bAlongB = marksB[j] + (marksB[j + 1] - marksB[j]) * near[6];
                }
            }
        }

        return new Transfer(bx1, bz1, bx2, bz2, bestGap, bAlongA, bAlongB);
    }

    //--- the geometry underneath ----------------------------------------------------------------------

    //how far along a segment the nearest point to (x, z) is, 0 to 1
    private static double along(double x1, double z1, double x2, double z2, double x, double z){
        double dx = x2 - x1, dz = z2 - z1;
        double lengthSquared = dx * dx + dz * dz;
        if(lengthSquared == 0) return 0;

        double t = ((x - x1) * dx + (z - z1) * dz) / lengthSquared;
        return Math.max(0, Math.min(1, t));
    }

    /**
     * The nearest pair of points on two segments: {x1, z1, x2, z2, gap, t1, t2}. In two dimensions
     * either they cross, and the crossing is the answer, or the nearest pair has one of the four
     * ends in it -- so this tries the crossing first and then the four.
     */
    private static double[] closestOnSegments(double ax1, double az1, double ax2, double az2,
                                              double bx1, double bz1, double bx2, double bz2){
        double adx = ax2 - ax1, adz = az2 - az1;
        double bdx = bx2 - bx1, bdz = bz2 - bz1;

        double denominator = adx * bdz - adz * bdx;

        if(denominator != 0){
            double t = ((bx1 - ax1) * bdz - (bz1 - az1) * bdx) / denominator;
            double u = ((bx1 - ax1) * adz - (bz1 - az1) * adx) / denominator;

            if(t >= 0 && t <= 1 && u >= 0 && u <= 1){
                double x = ax1 + adx * t, z = az1 + adz * t;
                return new double[]{ x, z, x, z, 0, t, u };
            }
        }

        double[] best = null;

        double[][] ends = {
            endToSegment(ax1, az1, bx1, bz1, bx2, bz2, 0, false),
            endToSegment(ax2, az2, bx1, bz1, bx2, bz2, 1, false),
            endToSegment(bx1, bz1, ax1, az1, ax2, az2, 0, true),
            endToSegment(bx2, bz2, ax1, az1, ax2, az2, 1, true)
        };

        for(double[] candidate : ends){
            if(best == null || candidate[4] < best[4]) best = candidate;
        }

        return best;
    }

    //one end against the other segment, as the same seven numbers
    private static double[] endToSegment(double x, double z, double sx1, double sz1, double sx2, double sz2, double tOfEnd, boolean endIsOnB){
        double t = along(sx1, sz1, sx2, sz2, x, z);
        double px = sx1 + (sx2 - sx1) * t;
        double pz = sz1 + (sz2 - sz1) * t;
        double gap = Math.hypot(x - px, z - pz);

        if(endIsOnB) return new double[]{ px, pz, x, z, gap, t, tOfEnd };

        return new double[]{ x, z, px, pz, gap, tOfEnd, t };
    }

    //the point a given distance along a road
    private static double[] pointAt(NetherHighways.Highway road, double[] marks, double along){
        int corners = road.xs.length;

        for(int i = 0; i < marks.length - 1; i++){
            if(along > marks[i + 1] && i < marks.length - 2) continue;

            int next = (i + 1) % corners;
            double run = marks[i + 1] - marks[i];
            double t = run == 0 ? 0 : Math.max(0, Math.min(1, (along - marks[i]) / run));

            return new double[]{
                road.xs[i] + (road.xs[next] - road.xs[i]) * t,
                road.zs[i] + (road.zs[next] - road.zs[i]) * t
            };
        }

        return new double[]{ road.xs[0], road.zs[0] };
    }

    //the next corner along from here, going the given way round, or -1 when there is none
    private static double nextCorner(double[] marks, double perimeter, double at, boolean forwards, boolean closed){
        double best = -1;

        for(double mark : marks){
            double corner = mark;
            if(closed && corner >= perimeter) continue; //the closing corner is the starting one

            double gap = walked(at, corner, forwards, perimeter, closed);
            if(gap <= 0.5) continue;

            if(best < 0 || gap < walked(at, best, forwards, perimeter, closed)) best = corner;
        }

        return best;
    }

    //how far it is from one mark to another going the given way round
    private static double walked(double from, double to, boolean forwards, double perimeter, boolean closed){
        double gap = forwards ? to - from : from - to;

        if(closed){
            gap = gap % perimeter;
            if(gap < 0) gap += perimeter;
        }

        return gap;
    }

    //--- coordinates ------------------------------------------------------------------------------

    public static double toOverworld(double coordinate, Dim of){
        return of == Dim.NETHER ? coordinate * NETHER_SCALE : coordinate;
    }

    public static double toNether(double overworldCoordinate){
        return overworldCoordinate / NETHER_SCALE;
    }
}
