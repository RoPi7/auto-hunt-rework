package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ThinTrail;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.Reactions;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.render.MeteorToast;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.meteorclient.events.world.TickEvent;
import net.minecraft.item.Items;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Everything that judges a whole area rather than a single chunk: trail centres, packet, flow and
 * 1.12 areas, spawnless areas, the combinations, and the suspicion level that brings them together
 * for portal-skip-detector. The per-chunk readings it works from are chunk-analysis's and
 * entity-analysis's.
 *
 * No event handler drives the scans: they read what chunk-analysis wrote earlier in the same tick,
 * and their order is load-bearing (trail centres before spawn and flow areas, packet areas before
 * flow areas), so chunk-analysis calls {@link #tick(ChunkPos)} at the end of its own tick.
 */
public class AreaAnalysis extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgAreas = settings.createGroup("Areas");

    //scan geometry: how the scans are shaped, not knobs
    private static final double MOB_DENSITY_RADIUS = 3;
    public static final double TRAIL_CENTER_RADIUS = 2;
    /** A thin trail centre is a chunk with the twelve around it: the diamond of this radius. */
    public static final int THIN_TRAIL_RADIUS = 2;
    private static final double PACKET_AREA_RADIUS = 2.999;
    private static final double FLOW_AREA_RADIUS_2 = 6;
    private static final int FLOW_SIMULATION_RADIUS = 6;
    //the ring that must be free of flowing lava for a hidden portal: the outer row of the 5x5
    private static final int HIDDEN_PORTAL_RING = 2;

    //--- general -------------------------------------------------------------------------------------

    public final Setting<Boolean> logOnD12Area = sgGeneral.add(new BoolSetting.Builder()
        .name("log-on-1-12-area")
        .description("Logs off if a 1.12 area is found.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> logOnSusArea = sgGeneral.add(new BoolSetting.Builder()
        .name("log-on-sus-area")
        .description("Logs off a few seconds after a recent possible portal area is found -- a flow-free area centred in a packet area -- or an unusual chunk pattern.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> checkUnusualChunkPatternsNether = sgGeneral.add(new BoolSetting.Builder()
        .name("checkUnusualChunkPatternsNether")
        .description("Mark unusual chunk patterns in the nether: an old chunk seen first with new chunks on two opposite sides of it.")
        .defaultValue(true)
        .build()
    );

    //--- areas -----------------------------------------------------------------------------------------

    private final Setting<Integer> trailCenterConsiderationRadius = sgAreas.add(new IntSetting.Builder()
        .name("trail-center-consideration-radius")
        .description("Distance to choose chunks to scan around for trail centers.")
        .defaultValue(8)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Integer> thinTrailCenterConsiderationRadius = sgAreas.add(new IntSetting.Builder()
        .name("trail-center-thin-consideration-radius")
        .description("Distance to choose chunks to scan around for thin trail centers: chunks with the diamond of thirteen chunks around them old, where a trail center needs the whole 5x5. Nether only.")
        .defaultValue(8)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Integer> trailCenter1d12ConsiderationRadius = sgAreas.add(new IntSetting.Builder()
        .name("trail-center-1-12-consideration-radius")
        .description("Distance to choose chunks to scan around for 1.12 trail centers.")
        .defaultValue(8)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Integer> areaConsiderationRadiusFlow = sgAreas.add(new IntSetting.Builder()
        .name("area-consideration-radius-flow")
        .description("Distance to choose chunks to scan around for flow free areas.")
        .defaultValue(2)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Integer> areaConsiderationRadiusPacket = sgAreas.add(new IntSetting.Builder()
        .name("area-consideration-radius-packet")
        .description("Distance to choose chunks to scan around for loaded areas.")
        .defaultValue(12)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Integer> areaConsiderationRadiusD12 = sgAreas.add(new IntSetting.Builder()
        .name("area-consideration-radius-1-12")
        .description("Distance to choose chunks to scan around for 1.12 areas.")
        .defaultValue(7)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Double> d12AreaRadius = sgAreas.add(new DoubleSetting.Builder()
        .name("1-12-Radius")
        .description("Radius for determining 1.12 area center.")
        .defaultValue(7)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Double> trailCenter1d12Radius = sgAreas.add(new DoubleSetting.Builder()
        .name("trail-center-1-12-radius")
        .description("Radius for determining 1.12 trail center.")
        .defaultValue(3)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Double> flowAreaRadius = sgAreas.add(new DoubleSetting.Builder()
        .name("flow-area-radius")
        .description("Radius for flow area scan.")
        .defaultValue(3)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Integer> areaConsiderationRadiusSpawnable = sgAreas.add(new IntSetting.Builder()
        .name("area-consideration-radius-spawnable")
        .description("Distance to choose chunks to scan around for spawn free areas.")
        .defaultValue(5)
        .min(0)
        .sliderMax(15)
        .build()
    );

    private final Setting<Double> spawnSphereDiameter = sgAreas.add(new DoubleSetting.Builder()
        .name("spawn-sphere-diameter")
        .description("Approximate areas which have a sphere without possible spawn places large enough to hide a portal without causing excessive mob spawning.")
        .defaultValue(35.0)
        .min(0)
        .sliderMax(128)
        .build()
    );

    private final Setting<Boolean> flowAreaUseCircle = sgAreas.add(new BoolSetting.Builder()
        .name("flow-area-use-circle")
        .description("Scan areas with circle instead of square.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> flowAreaUseDiamond = sgAreas.add(new BoolSetting.Builder()
        .name("flow-area-use-diamond")
        .description("Scan areas with rhombus instead of square.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> pingSusAreas = sgAreas.add(new BoolSetting.Builder()
        .name("ping-sus-spots")
        .description("A toast for spots which are both flow free and large enough, spawnless areas and unusual chunk patterns.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> trailCenterGoals = sgAreas.add(new BoolSetting.Builder()
        .name("trail-center-goals")
        .description("Use trail centers as recent goals for trail-follower.")
        .defaultValue(false)
        .build()
    );

    private final ChatLog chat = ChatLog.importantOnly(this);

    public AreaAnalysis() {
        super(HighwayScanAddon.CATEGORY, "area-analysis", "Judges whole areas from the chunk readings, and works out the suspicion level for portal-skip-detector.");
    }

    public static AreaAnalysis get() {
        return Modules.get().get(AreaAnalysis.class);
    }

    private ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    //--- the scan walk -----------------------------------------------------------------------------------
    //
    //Every area scan is the same walk over a square of chunk offsets around a centre, optionally
    //clipped to a circle or a diamond, asking one question per chunk and stopping as soon as the
    //answer is known: REJECT is "this is not an area", ABORT_INCOMPLETE "the data is not all here yet".

    private enum AreaShape { SQUARE, CIRCLE, DIAMOND }

    private enum Verdict { CONTINUE, REJECT, ABORT_INCOMPLETE }

    private record ScanOutcome(boolean accepted, boolean complete) {}

    @FunctionalInterface
    private interface ChunkTest {
        Verdict test(ChunkPos pos, int dx, int dz, double delimeter);
    }

    private ScanOutcome scanArea(ChunkPos center, int radius, ChunkTest test) {
        return scanArea(center, radius, AreaShape.SQUARE, 0, 1, 0, test);
    }

    private ScanOutcome scanArea(ChunkPos center, int radius, AreaShape shape, double clipRadius, ChunkTest test) {
        return scanArea(center, radius, shape, clipRadius, 1, 0, test);
    }

    private ScanOutcome scanArea(ChunkPos center, int radius, AreaShape shape, double clipRadius, double delimeterScale, int innerSkip, ChunkTest test) {
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (Math.abs(x) < innerSkip && Math.abs(z) < innerSkip) continue;

                double delimeter = 0;
                if (shape == AreaShape.CIRCLE) delimeter = Math.hypot(x, z) * delimeterScale;
                if (shape == AreaShape.DIAMOND) delimeter = (Math.abs(x) + Math.abs(z)) * delimeterScale;
                if (delimeter > clipRadius) continue;

                Verdict verdict = test.test(new ChunkPos(center.x + x, center.z + z), x, z, delimeter);
                if (verdict == Verdict.CONTINUE) continue;

                //a rejected area has still been looked at in full; only missing data leaves it incomplete
                return new ScanOutcome(false, verdict != Verdict.ABORT_INCOMPLETE);
            }
        }

        return new ScanOutcome(true, true);
    }

    //diamond wins when both shapes are set
    private AreaShape flowShape() {
        if (flowAreaUseDiamond.get()) return AreaShape.DIAMOND;
        if (flowAreaUseCircle.get()) return AreaShape.CIRCLE;
        return AreaShape.SQUARE;
    }

    //--- the tick ----------------------------------------------------------------------------------------

    //a toast next tick, and a logoff counting down -- see log-on-sus-area
    private boolean pingNextTick = false;
    private int logNextCountdown = -1;

    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        if (mc.player == null) return;

        if (pingNextTick) {
            pingNextTick = false;
            mc.getToastManager().add(new MeteorToast.Builder(title).text("Found sus area").icon(Items.SUSPICIOUS_GRAVEL).build());
        }

        if (logNextCountdown == 0) {
            chat.important("[AreaAnalysis] LOGOUT: area found");
            Reactions.logOff(null, "AreaAnalysis", "Area found");
        }
        if (logNextCountdown >= 0) logNextCountdown--;
    }

    @Override
    public void onDeactivate() {
        pingNextTick = false;
        logNextCountdown = -1;
    }

    /**
     * Called by chunk-analysis at the end of its tick, after every queued chunk has been analysed.
     * The order of the scans below is load-bearing.
     */
    public void tick(ChunkPos playerPos) {
        if (!isActive()) return;

        ChunkDataManager chunkData = chunkData();

        scanArea(playerPos, trailCenterConsiderationRadius.get(), (scanPos, x, z, d) -> {
            if (!chunkData.getHasScannedTrailCenter(scanPos)) searchTrailCenters(scanPos);
            return Verdict.CONTINUE;
        });

        scanArea(playerPos, trailCenter1d12ConsiderationRadius.get(), (scanPos, x, z, d) -> {
            if (!chunkData.getHasScanned1d12TrailCenter(scanPos)) search1d12TrailCenters(scanPos);
            return Verdict.CONTINUE;
        });

        if (PlayerUtils.getDimension() != Dimension.Nether) return;

        scanArea(playerPos, thinTrailCenterConsiderationRadius.get(), (scanPos, x, z, d) -> {
            if (!chunkData.getHasScannedThinTrailCenter(scanPos)) searchThinTrailCenters(scanPos);
            return Verdict.CONTINUE;
        });

        //packet areas before the flow scan, which reads the packet area centre it writes
        scanArea(playerPos, areaConsiderationRadiusPacket.get(), (scanPos, x, z, d) -> {
            if (!chunkData.getHasScannedPacketSusArea(scanPos)) searchSusAreasPacket(scanPos);
            return Verdict.CONTINUE;
        });

        scanArea(playerPos, areaConsiderationRadiusFlow.get(), (scanPos, x, z, d) -> {
            if (!chunkData.getHasScannedFlowSusArea(scanPos)) searchSusAreasFlow(scanPos);
            return Verdict.CONTINUE;
        });

        //the combinations: readings that arrive at different times, looked at every scan until they add up
        scanArea(playerPos, areaConsiderationRadiusFlow.get(), (scanPos, x, z, d) -> {
            checkCombinations(scanPos);
            return Verdict.CONTINUE;
        });

        scanArea(playerPos, areaConsiderationRadiusD12.get(), (scanPos, x, z, d) -> {
            if (!chunkData.getHasScannedD12Area(scanPos)) searchSusAreasD12(scanPos);
            return Verdict.CONTINUE;
        });

        scanArea(playerPos, areaConsiderationRadiusSpawnable.get(), (scanPos, x, z, d) -> {
            if (chunkData.getHasScannedSpawnlessArea(scanPos) != 1) searchSpawnAreas(scanPos);
            return Verdict.CONTINUE;
        });
    }

    //the 1.12 area found last, not yet taken by trail-follower's explore-areas
    private volatile ChunkPos latestAreaGoal1d12 = null;

    /** The 1.12 area found last, once, if wanted: taking it is what makes it old news; one not wanted waits. */
    public ChunkPos takeLatestAreaGoal1d12(Predicate<ChunkPos> wanted) {
        ChunkPos found = latestAreaGoal1d12;
        if (found == null || !wanted.test(found)) return null;
        latestAreaGoal1d12 = null;
        return found;
    }

    /**
     * In the nether, the checkout spots the account has come near enough to count as seen, taken
     * off. Called by chunk-analysis every tick, whether or not this module is on: it is trail-
     * follower's bookkeeping, not an area scan.
     */
    public void markReachedCheckouts(ChunkPos playerPos) {
        if (PlayerUtils.getDimension() != Dimension.Nether) return;

        ChunkDataManager chunkData = chunkData();
        int r = ChunkDataManager.CHECKOUT_REACHED_RADIUS;
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                ChunkPos pos = new ChunkPos(playerPos.x + x, playerPos.z + z);
                if (ChunkDataManager.withinCheckoutReach(playerPos, pos) && chunkData.getCheckoutCandidate(pos) == 1) {
                    chunkData.putCheckoutCandidate(pos, -1);
                }
            }
        }
    }

    //--- the scans -----------------------------------------------------------------------------------------

    private void searchSusAreasD12(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        int r = (int) Math.ceil(d12AreaRadius.get());

        ScanOutcome outcome = scanArea(chunkPos, r, (pos, x, z, d) -> {
            int terrainAge = chunkData.getTerrainAge(pos);
            if (terrainAge == -1) return Verdict.ABORT_INCOMPLETE;
            if (terrainAge != 1 && terrainAge != 0) return Verdict.REJECT;
            return Verdict.CONTINUE;
        });

        if (!outcome.complete()) return;

        boolean alreadyScanned = chunkData.getHasScannedD12Area(chunkPos);
        chunkData.putHasScannedD12Area(chunkPos, true);

        if (!outcome.accepted() || alreadyScanned) return;

        chunkData.putD12AreaCenter(chunkPos, 1);
        //news for trail-follower's explore-areas, taken by it once
        latestAreaGoal1d12 = chunkPos;

        ChunkAnalysis chunkAnalysis = Modules.get().get(ChunkAnalysis.class);
        if (chunkAnalysis != null && chunkAnalysis.pingPortals.get()) Reactions.chime();

        if (logOnD12Area.get()) {
            chat.important("[AreaAnalysis] LOGOUT: 1.12 area found at " + chunkPos);
            Reactions.logOff(null, "AreaAnalysis", "1.12 Area found");
        }
    }

    private void searchSusAreasPacket(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        int r = (int) Math.ceil(PACKET_AREA_RADIUS);

        ScanOutcome outcome = scanArea(chunkPos, r, (pos, x, z, d) -> {
            if (chunkData.getTerrainAge(pos) == -1) return Verdict.ABORT_INCOMPLETE;
            if (chunkData.getOldChunk(pos) != 1) return Verdict.REJECT;
            return Verdict.CONTINUE;
        });

        if (!outcome.complete()) return;

        chunkData.putHasScannedPacketSusArea(chunkPos, true);
        if (outcome.accepted()) {
            chunkData.putPacketSusAreaCenter(chunkPos, 1);
            //the middle of a loaded area: a spot worth checking out
            chunkData.putCheckoutCandidate(chunkPos, 1);
        }
    }

    /**
     * The spawn sphere around a chunk: whether every chunk within spawn-sphere-diameter has a
     * spawnless gap long enough for its distance from the middle. Old chunks or new, this does not
     * ask; a spawnless area is this on a trail centre. With waitForGaps, a chunk with terrain but no
     * gap measured yet leaves the answer incomplete instead of failing it.
     */
    private ScanOutcome spawnSphere(ChunkPos chunkPos, boolean waitForGaps) {
        ChunkDataManager chunkData = chunkData();
        double diameter = spawnSphereDiameter.get();
        int chunkRadius = (int) Math.ceil(diameter / 16);

        //x/z are chunk offsets while the sphere is measured in blocks, hence the scale of 16
        return scanArea(chunkPos, chunkRadius, AreaShape.CIRCLE, diameter, 16, 0, (pos, x, z, dist) -> {
            if (chunkData.getTerrainAge(pos) == -1) return Verdict.ABORT_INCOMPLETE;

            int gap = chunkData.getLeastSpawnlessStretch(pos);
            if (waitForGaps && gap == -1) return Verdict.ABORT_INCOMPLETE;

            //the half chord at this distance; clamped, since at the rim rounding can push it below zero
            double hc = Math.sqrt(Math.max(0, 4 - Math.pow(2 * dist / diameter, 2))) * diameter;
            if (hc > gap) return Verdict.REJECT;

            return Verdict.CONTINUE;
        });
    }

    /**
     * Whether the ground around this chunk could hide a portal without spawning much -- the spawn
     * sphere, on newchunks as well as old ones. Null while readings around it are still missing.
     */
    public Boolean spawnSphereClear(ChunkPos chunkPos) {
        ScanOutcome outcome = spawnSphere(chunkPos, true);
        return outcome.complete() ? outcome.accepted() : null;
    }

    private void searchSpawnAreas(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        ScanOutcome outcome = spawnSphere(chunkPos, false);

        if (!outcome.complete()) return;

        //a spawnless area is only recorded on a confirmed trail centre, and that can arrive a tick
        //later: the flag latches only once the centre's own verdict cannot change
        if (!outcome.accepted() || chunkData.getHasScannedTrailCenter(chunkPos)) chunkData.putHasScannedSpawnlessArea(chunkPos, 1);

        if (outcome.accepted() && chunkData.getTrailCenter(chunkPos) == 1) {
            chunkData.putSpawnlessArea(chunkPos, 1);
            chunkData.putCheckoutCandidate(chunkPos, 1);
        }
    }

    private void searchTrailCenters(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        int r = (int) Math.ceil(TRAIL_CENTER_RADIUS);

        ScanOutcome outcome = scanArea(chunkPos, r, (pos, x, z, d) -> {
            if (chunkData.getTerrainAge(pos) == -1) return Verdict.ABORT_INCOMPLETE;
            if (chunkData.getOldChunk(pos) != 1) return Verdict.REJECT;
            return Verdict.CONTINUE;
        });

        if (!outcome.complete()) return;

        chunkData.putHasScannedTrailCenter(chunkPos, true);
        if (!outcome.accepted()) return;

        chunkData.putTrailCenter(chunkPos, 1);

        if (trailCenterGoals.get()) {
            double xDiff = chunkPos.getCenterX() - mc.player.getX();
            double zDiff = chunkPos.getCenterZ() - mc.player.getZ();
            double yaw = MathHelper.wrapDegrees(mc.player.getYaw());
            double angle = -Math.toDegrees(Math.atan2(xDiff, zDiff));
            double angleDiff = 360 - Math.abs(yaw - angle);

            chunkData.putRecentGoal(chunkPos, Math.max(1, (int) angleDiff));

            //the centre stands for the trail around it
            for (int x = -1; x <= 1; x++) {
                for (int z = -1; z <= 1; z++) {
                    if (x != 0 || z != 0) chunkData.removeGoalRecent(new ChunkPos(chunkPos.x + x, chunkPos.z + z));
                }
            }
        }
    }

    private void searchThinTrailCenters(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();

        ThinTrail.Verdict verdict = ThinTrail.centerAt((x, z) -> {
            ChunkPos pos = new ChunkPos(x, z);
            if (chunkData.getTerrainAge(pos) == -1) return ThinTrail.UNKNOWN;
            return chunkData.getOldChunk(pos) == 1 ? ThinTrail.OLD : ThinTrail.NOT_OLD;
        }, chunkPos.x, chunkPos.z, THIN_TRAIL_RADIUS);

        if (verdict == ThinTrail.Verdict.UNCERTAIN) return;

        chunkData.putHasScannedThinTrailCenter(chunkPos, true);
        if (verdict == ThinTrail.Verdict.CENTER) chunkData.putThinTrailCenter(chunkPos, 1);
    }

    private void search1d12TrailCenters(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        int r = (int) Math.ceil(trailCenter1d12Radius.get());

        ScanOutcome outcome = scanArea(chunkPos, r, (pos, x, z, d) -> {
            int terrainAge = chunkData.getTerrainAge(pos);
            if (terrainAge == -1) return Verdict.ABORT_INCOMPLETE;
            if (terrainAge != 1 && terrainAge != 0) return Verdict.REJECT;
            return Verdict.CONTINUE;
        });

        if (!outcome.complete()) return;

        chunkData.putHasScanned1d12TrailCenter(chunkPos, true);
        if (outcome.accepted()) chunkData.put1d12TrailCenter(chunkPos, 1);
    }

    private void searchSusAreasFlow(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        PortalSkipDetector detector = PortalSkipDetector.get();

        int r = (int) Math.ceil(flowAreaRadius.get());
        int r2 = (int) Math.ceil(FLOW_AREA_RADIUS_2);
        AreaShape shape = flowShape();

        //the large pass: an old chunk with lava still flowing in it rejects the area, which still
        //counts as fully scanned -- that is what makes the small pass below the fallback
        ScanOutcome large = scanArea(chunkPos, r2, shape, FLOW_AREA_RADIUS_2, (pos, x, z, d) -> {
            if (chunkData.getTerrainAge(pos) == -1) return Verdict.ABORT_INCOMPLETE;
            if (chunkData.getOldChunk(pos) == 1 && chunkData.getUnfinishedChunk(pos) == 1) return Verdict.REJECT;
            return Verdict.CONTINUE;
        });

        int flowSusLvl = large.accepted() ? 2 : 0;
        boolean hasFinished = large.complete();

        if (hasFinished && flowSusLvl < 2) {
            ScanOutcome small = scanArea(chunkPos, r, shape, flowAreaRadius.get(), (pos, x, z, d) -> {
                if (chunkData.getOldChunk(pos) == 1 && chunkData.getUnfinishedChunk(pos) == 1) return Verdict.REJECT;
                return Verdict.CONTINUE;
            });

            flowSusLvl = small.accepted() ? 1 : 0;
        }

        if (!hasFinished) return;

        chunkData.putHasScannedFlowSusArea(chunkPos, true);

        if (flowSusLvl > 0) {
            chunkData.putFlowSusAreaCenter(chunkPos, flowSusLvl);

            if (chunkData.getPacketSusAreaCenter(chunkPos) > -1) {
                //a flow-free centre in a loaded area is a reading of its own, not a spot left to check out
                chunkData.putCheckoutCandidate(chunkPos, -1);

                //the densest cluster of position-relevant mobs in the 3x3 around it
                List<Vec3d> mobs = new ArrayList<>();
                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 1; z++) mobs.addAll(chunkData.getMobPositions(new ChunkPos(chunkPos.x + x, chunkPos.z + z)));
                }

                int densestCluster = 0;
                for (Vec3d mob : mobs) {
                    int closeby = 0;
                    for (Vec3d other : mobs) {
                        double dist = mob.distanceTo(other);
                        if (dist > 0.0 && dist < MOB_DENSITY_RADIUS) closeby++;
                    }
                    densestCluster = Math.max(densestCluster, closeby);
                }

                //once for the whole area
                if (densestCluster >= detector.localMobDensityThreshold.get() && detector.enabled(PortalSkipDetector.Indicator.HighLocalMobDensity)) {
                    detector.pingOrDc(PortalSkipDetector.Indicator.HighLocalMobDensity, "Found high mob density: " + densestCluster, chunkPos);
                    chunkData.putMark(ChunkDataManager.Mark.MobCluster, chunkPos, densestCluster);
                }

                if (pingSusAreas.get()) pingNextTick = true;
                if (logOnSusArea.get()) logNextCountdown = 80;
            }

            //a flow-free centre on a spawnless area
            if (chunkData.getSpawnlessArea(chunkPos) == 1) {
                chunkData.putCheckoutCandidate(chunkPos, -1);
                if (pingSusAreas.get()) pingNextTick = true;
                if (detector.enabled(PortalSkipDetector.Indicator.SpawnlessArea)) {
                    detector.pingOrDc(PortalSkipDetector.Indicator.SpawnlessArea, "Spawnless area found", chunkPos);
                }
            }
        }

        if (chunkData.getTrailCenter(chunkPos) == 1) detector.putSusLvl(chunkPos, calculateSusLvl(chunkPos), true);
    }

    //--- the combinations ------------------------------------------------------------------------------------

    //a combination fires once per chunk per run of the client: the readings stay true once they are
    private final Set<ChunkPos> combinationsFired = new HashSet<>();

    private void checkCombinations(ChunkPos chunkPos) {
        PortalSkipDetector detector = PortalSkipDetector.get();
        ChunkDataManager chunkData = chunkData();
        if (combinationsFired.contains(chunkPos)) return;

        if (detector.enabled(PortalSkipDetector.Indicator.ReturnPortalSpot) && returnPortalSpot(chunkPos, detector)) {
            combinationsFired.add(chunkPos);
            detector.pingOrDc(PortalSkipDetector.Indicator.ReturnPortalSpot,
                "Return-portal spot: packet and flow area centre with " + chunkData.getPreExistingMobs(chunkPos) + " mobs", chunkPos);
            return;
        }

        if (detector.enabled(PortalSkipDetector.Indicator.HiddenPortalSpot) && hiddenPortalSpot(chunkPos)) {
            combinationsFired.add(chunkPos);
            detector.pingOrDc(PortalSkipDetector.Indicator.HiddenPortalSpot,
                "Hidden-portal spot: trail centre on a spawnless area with " + chunkData.getCaveDisturbances(chunkPos) + " cave disturbance(s), no flowing lava in the outer ring", chunkPos);
        }
    }

    //packet-area centre, flow-area centre, and more mobs than veryHighAmountOfEntitiesThreshold
    private boolean returnPortalSpot(ChunkPos chunkPos, PortalSkipDetector detector) {
        ChunkDataManager chunkData = chunkData();
        if (chunkData.getPacketSusAreaCenter(chunkPos) <= -1) return false;
        if (chunkData.getFlowSusAreaCenter(chunkPos) <= 0) return false;
        return chunkData.getPreExistingMobs(chunkPos) > detector.veryHighAmountOfEntitiesThreshold.get();
    }

    //trail centre, spawnless area, a cave disturbance (chunk-analysis's cave-air scan), and the outer
    //ring of the 5x5 analysed and free of flowing lava -- a ring chunk not analysed yet is waited for,
    //not counted as free
    private boolean hiddenPortalSpot(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        if (chunkData.getTrailCenter(chunkPos) != 1) return false;
        if (chunkData.getSpawnlessArea(chunkPos) != 1) return false;
        if (chunkData.getCaveDisturbances(chunkPos) <= 0) return false;

        int r = HIDDEN_PORTAL_RING;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                ChunkPos ring = new ChunkPos(chunkPos.x + dx, chunkPos.z + dz);
                if (chunkData.getOldChunk(ring) == -1) return false;
                if (chunkData.getUnfinishedChunk(ring) == 1) return false;
            }
        }
        return true;
    }

    //--- the suspicion level ---------------------------------------------------------------------------------

    /**
     * A trail centre's suspicion level: the mobs spread over it, the spawnless area's weight (twice
     * with a flow-free ring around it) and the flow-free area's, where it is a flow-free centre in a
     * packet area or on a spawnless area; the floor-item gap's weight; and whatever the indicators
     * that fired at it have added.
     */
    public double calculateSusLvl(ChunkPos chunkPos) {
        PortalSkipDetector detector = PortalSkipDetector.get();
        ChunkDataManager chunkData = chunkData();

        double spawnlessAreaLvl = 0;
        double flowFreeAreaLvl = 0;
        double mobsCons = 0;

        if (chunkData.getFlowSusAreaCenter(chunkPos) > 0
            && (chunkData.getPacketSusAreaCenter(chunkPos) > -1 || chunkData.getSpawnlessArea(chunkPos) == 1)) {
            mobsCons = chunkData.getPreExistingMobsCons(chunkPos);

            if (chunkData.getSpawnlessArea(chunkPos) == 1) {
                //through weight(): an indicator set to Ignore, or silenced, adds nothing
                spawnlessAreaLvl = detector.weight(PortalSkipDetector.Indicator.SpawnlessArea);

                //only the ring outside the 5x5 core is inspected
                ScanOutcome ring = scanArea(chunkPos, FLOW_SIMULATION_RADIUS, AreaShape.SQUARE, 0, 1, 3, (pos, x, z, d) ->
                    chunkData.getUnfinishedChunk(pos) == 1 ? Verdict.ABORT_INCOMPLETE : Verdict.CONTINUE);

                if (ring.accepted()) spawnlessAreaLvl = detector.weight(PortalSkipDetector.Indicator.SpawnlessArea) * 2;
            }

            if (chunkData.getFlowSusAreaCenter(chunkPos) > 1) flowFreeAreaLvl = detector.flowlessAreaWeight.get();
        }

        double gapsInFloorItemsLvl = 0;
        if (detector.enabled(PortalSkipDetector.Indicator.GapsInFloorItems)) {
            ScanOutcome gaps = scanArea(chunkPos, detector.floorItemGapRadius.get(), (pos, x, z, d) ->
                chunkData.getFloorItem(pos) == 1 ? Verdict.ABORT_INCOMPLETE : Verdict.CONTINUE);

            if (gaps.accepted()) {
                gapsInFloorItemsLvl = detector.weight(PortalSkipDetector.Indicator.GapsInFloorItems);
                detector.pingOrDc(PortalSkipDetector.Indicator.GapsInFloorItems, "Despawned items in a tunnel", chunkPos);
            }
        }

        return mobsCons + spawnlessAreaLvl + flowFreeAreaLvl + gapsInFloorItemsLvl + chunkData.getIndicatorWeight(chunkPos);
    }

    //--- unusual chunk patterns --------------------------------------------------------------------------------

    /**
     * Called by chunk-analysis for an old chunk seen for the first time, before its own value is
     * written: its four neighbours are asked whether they are now an old chunk with new chunks on two
     * opposite sides.
     */
    public void checkRecentChunk(ChunkPos chunkPos) {
        if (!isActive()) return;

        ChunkDataManager chunkData = chunkData();
        for (ChunkPos neighbour : new ChunkPos[]{
            new ChunkPos(chunkPos.x, chunkPos.z - 1), new ChunkPos(chunkPos.x + 1, chunkPos.z),
            new ChunkPos(chunkPos.x, chunkPos.z + 1), new ChunkPos(chunkPos.x - 1, chunkPos.z)}) {
            if (chunkData.getTerrainAge(neighbour) != -1) checkSingularRecentChunk(neighbour);
        }
    }

    private void checkSingularRecentChunk(ChunkPos chunkPos) {
        if (PlayerUtils.getDimension() == Dimension.Overworld || !checkUnusualChunkPatternsNether.get()) return;

        ChunkDataManager chunkData = chunkData();
        boolean northSouth = chunkData.getOldChunk(new ChunkPos(chunkPos.x, chunkPos.z - 1)) == 0 && chunkData.getOldChunk(new ChunkPos(chunkPos.x, chunkPos.z + 1)) == 0;
        boolean eastWest = chunkData.getOldChunk(new ChunkPos(chunkPos.x + 1, chunkPos.z)) == 0 && chunkData.getOldChunk(new ChunkPos(chunkPos.x - 1, chunkPos.z)) == 0;
        if (!northSouth && !eastWest) return;

        chunkData.putSingularRecentChunk(chunkPos, 1);
        if (pingSusAreas.get()) pingNextTick = true;
        if (logOnSusArea.get()) logNextCountdown = 40;
    }
}
