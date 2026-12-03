package com.highwayscan.data;

/**
 * Whether a cell sits in the middle of a trail too thin for the ordinary trail-centre scan.
 *
 * That scan asks for old ground across a square: at its radius of two that is five cells either way,
 * so a trail has to be five wide before any cell of it is a centre at all. This asks for a diamond --
 * everything within a manhattan radius -- which at a radius of one is the cell and its four
 * neighbours, so three wide is enough, and the thinner trails get centres of their own.
 *
 * Nothing here says a cell cannot be both kinds. A trail wide enough for the square is wide enough
 * for the diamond as well, and a chunk being a trail centre and a thin trail centre at once is fine:
 * they are separate types, drawn, followed and weighted separately. Neighbouring cells can both be
 * thin centres too, which is what a trail four wide gives -- each of its two middle columns has the
 * other, and a cell above and below, to make its diamond up.
 *
 * Nothing in here knows about minecraft, regions or dimensions: it is the shape and the counting, with
 * the ground handed in.
 */
public final class ThinTrail {
    private ThinTrail() {
    }

    /** What a cell is: ground nobody has been over yet, ground that is not old, ground that is. */
    public static final int UNKNOWN = -1;
    public static final int NOT_OLD = 0;
    public static final int OLD = 1;

    /**
     * What came of asking. UNCERTAIN is the important one: it means some of the ground in the diamond
     * has not been seen yet, so the answer may be different once it has -- which is what keeps a cell
     * asked about before its chunks were analysed from being written off for good.
     */
    public enum Verdict { CENTER, NOT_CENTER, UNCERTAIN }

    /** Whatever can say what the ground of a cell is: UNKNOWN, NOT_OLD or OLD. */
    @FunctionalInterface
    public interface Ground {
        int at(int cellX, int cellZ);
    }

    /**
     * Whether every cell of the diamond of the given radius around this one is old ground.
     *
     * A cell nobody has been over is not an answer either way, so a diamond holding one is UNCERTAIN
     * rather than false -- the same thing the scans around this one mean by an incomplete area.
     * Ground known to be new settles it at once.
     */
    public static Verdict centerAt(Ground ground, int cellX, int cellZ, int radius) {
        boolean uncertain = false;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                //the diamond, rather than the square the ordinary scan walks
                if (Math.abs(dx) + Math.abs(dz) > radius) continue;

                int here = ground.at(cellX + dx, cellZ + dz);

                if (here == UNKNOWN) {
                    uncertain = true;
                    continue;
                }

                if (here != OLD) return Verdict.NOT_CENTER;
            }
        }

        return uncertain ? Verdict.UNCERTAIN : Verdict.CENTER;
    }
}
