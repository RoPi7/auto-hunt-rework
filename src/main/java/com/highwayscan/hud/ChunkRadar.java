package com.highwayscan.hud;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ChunkDataRegion;
import com.highwayscan.data.ChunkPosSerializable;
import com.highwayscan.data.RegionPos;
import com.highwayscan.data.TrailGoals;
import com.highwayscan.modules.HighwayScan;
import com.highwayscan.modules.ChunkDataManager;
import com.highwayscan.modules.NetherHighways;
import com.highwayscan.modules.TrailFollower;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.hud.Hud;
import meteordevelopment.meteorclient.systems.hud.HudElement;
import meteordevelopment.meteorclient.systems.hud.HudElementInfo;
import meteordevelopment.meteorclient.systems.hud.HudRenderer;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.Dimension;
import net.minecraft.util.math.ChunkPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * A map of the chunks around the account: the terrain age and the old chunks the analysis has
 * written down, the trail goals the hunt follows, the hunt's goal and return spot, the highway
 * network, and the account itself with its travel direction.
 */
public class ChunkRadar extends HudElement {
    public static final HudElementInfo<ChunkRadar> INFO = new HudElementInfo<>(HighwayScanAddon.HUD_GROUP, "chunk-radar", "Shows the chunk data around the account.", ChunkRadar::new);

    private static final int TERRAIN_AGE_ANCIENT = 0;
    private static final int TERRAIN_AGE_1_12 = 1;
    private static final int TERRAIN_AGE_1_19 = 2;

    private static final int OLD_CHUNK = 1;
    private static final int NEW_CHUNK = 0;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgColors = settings.createGroup("Colors");

    //the radar whose colours and layer switches the web map's region pictures are drawn with; one
    //at a time: switched on here, it goes off on every other chunk radar element
    public final Setting<Boolean> mainRadar = sgGeneral.add(new BoolSetting.Builder()
        .name("main-chunk-radar")
        .description("The region pictures the remote foundation uploads for the web map are drawn with this radar's colours and layer switches. One radar at a time: switching it on here switches it off on the others. With none switched on, the first chunk radar on the HUD is used.")
        .defaultValue(false)
        .onChanged(on -> {
            if (!on) return;
            for (HudElement element : Hud.get()) {
                if (element instanceof ChunkRadar other && other != this && other.mainRadar.get()) other.mainRadar.set(false);
            }
        })
        .build()
    );

    private final Setting<SettingColor> backgroundColor = sgGeneral.add(new ColorSetting.Builder()
        .name("background-color")
        .description("Color of the background.")
        .defaultValue(new SettingColor(0, 0, 0, 0))
        .build()
    );

    private final Setting<Double> backgroundScale = sgGeneral.add(new DoubleSetting.Builder()
        .name("background-scale")
        .description("The size of the element.")
        .defaultValue(400.0)
        .min(0.1)
        .sliderRange(1, 1500)
        .build()
    );

    private final Setting<Double> chunkScale = sgGeneral.add(new DoubleSetting.Builder()
        .name("chunk-scale")
        .description("Pixels per chunk.")
        .defaultValue(5.0)
        .min(0.1)
        .sliderRange(1, 10)
        .build()
    );

    private final Setting<Double> dist = sgGeneral.add(new DoubleSetting.Builder()
        .name("render-distance")
        .description("Radius of chunk rendering, in chunks.")
        .defaultValue(320.173)
        .min(1)
        .sliderRange(10, 1500)
        .build()
    );

    private final Setting<Boolean> showTerrain = sgGeneral.add(new BoolSetting.Builder()
        .name("render-terrain-age")
        .description("Shows the terrain age: 1.19+, 1.12 or ancient, from the marker blocks the chunk holds.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderOldChunks = sgGeneral.add(new BoolSetting.Builder()
        .name("render-old-chunks")
        .description("Shows chunks that had been loaded before the account came by.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderNewChunks = sgGeneral.add(new BoolSetting.Builder()
        .name("render-new-chunks")
        .description("Shows chunks that were generated for the account.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderTrailGoals = sgGeneral.add(new BoolSetting.Builder()
        .name("render-trail-goals")
        .description("Shows the trail goals: where the recent, 1.12 and ancient trails reach the edge of what has been seen.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderHighways = sgGeneral.add(new BoolSetting.Builder()
        .name("render-highways")
        .description("Draws the nether highway network: the cardinals and the diagonals, the ring roads, the diamonds, the 100k grid and the two named roads (see NetherHighways). In the overworld they are drawn on the ground they answer to, eight blocks to the nether block.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderReturnArea = sgGeneral.add(new BoolSetting.Builder()
        .name("render-return-area")
        .description("Shows the hunt's return spot and the area ahead of it an investigated trail must not lead back into.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderGoal = sgGeneral.add(new BoolSetting.Builder()
        .name("render-goal")
        .description("Shows the hunt's current goal.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderTravelDir = sgGeneral.add(new BoolSetting.Builder()
        .name("render-travel-dir")
        .description("Draw a line from the account along the hunt's travel direction.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Double> travelDirLineLength = sgGeneral.add(new DoubleSetting.Builder()
        .name("travel-dir-line-length")
        .description("Length of that line, in pixels.")
        .defaultValue(40)
        .sliderRange(5, 200)
        .build()
    );

    private final Setting<Boolean> showRanges = sgGeneral.add(new BoolSetting.Builder()
        .name("show-ranges")
        .description("Draws the ranges the hunt picks goals by. While highway-scan is on, its HW-investigate-activation-range as a circle round the account and the two edges of the scan-highway-min-angle cone about the travel direction: a trail goal counts inside the circle and outside the cone, drawn beyond the element's square when it is wider than that. Otherwise trail-follower's, as the web map draws them: the follow range (green) and the backtrack range (blue, dashed) -- half discs, or keep-ahead-angle sectors, ahead of the travel direction with strict-travel-dir, else circles -- the band an investigation starts from (orange) and, while investigating, max-investigate-range round the return spot (cyan) -- or in Line mode the line it follows (magenta); these are cut off at the element's edge.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderPlayer = sgGeneral.add(new BoolSetting.Builder()
        .name("render-player")
        .description("Draws the account as an arrow in the middle.")
        .defaultValue(true)
        .build()
    );

    private final Setting<SettingColor> ancientTerrainColor = sgColors.add(new ColorSetting.Builder()
        .name("ancient-terrain-color")
        .description("Color of terrain older than 1.12.")
        .defaultValue(new SettingColor(118, 35, 2, 168))
        .build()
    );

    private final Setting<SettingColor> oldTerrainColor = sgColors.add(new ColorSetting.Builder()
        .name("old-terrain-color")
        .description("Color of 1.12 terrain.")
        .defaultValue(new SettingColor(0, 174, 255, 204))
        .build()
    );

    private final Setting<SettingColor> newTerrainColor = sgColors.add(new ColorSetting.Builder()
        .name("new-terrain-color")
        .description("Color of 1.19+ terrain.")
        .defaultValue(new SettingColor(0, 38, 204, 182))
        .build()
    );

    private final Setting<SettingColor> oldChunkColor = sgColors.add(new ColorSetting.Builder()
        .name("old-chunk-color")
        .description("Color of chunks that had been loaded before.")
        .defaultValue(new SettingColor(0, 0, 0, 122))
        .build()
    );

    private final Setting<SettingColor> newChunkColor = sgColors.add(new ColorSetting.Builder()
        .name("new-chunk-color")
        .description("Color of chunks generated for the account.")
        .defaultValue(new SettingColor(0, 22, 133, 225))
        .build()
    );

    private final Setting<SettingColor> recentGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("recent-goal-color")
        .description("Color of the recent trail's goals.")
        .defaultValue(new SettingColor(255, 240, 0, 255))
        .build()
    );

    private final Setting<SettingColor> oldGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("1-12-goal-color")
        .description("Color of the 1.12 trail's goals.")
        .defaultValue(new SettingColor(0, 255, 121, 255))
        .build()
    );

    private final Setting<SettingColor> ancientGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("ancient-goal-color")
        .description("Color of the ancient trail's goals.")
        .defaultValue(new SettingColor(255, 120, 40, 255))
        .build()
    );

    private final Setting<SettingColor> highwayColor = sgColors.add(new ColorSetting.Builder()
        .name("highway-color")
        .description("Color of the highway lines.")
        .defaultValue(new SettingColor(255, 255, 255, 70))
        .build()
    );

    private final Setting<SettingColor> returnAreaColor = sgColors.add(new ColorSetting.Builder()
        .name("return-area-color")
        .description("Color of the return area.")
        .defaultValue(new SettingColor(214, 150, 4, 23))
        .build()
    );

    private final Setting<SettingColor> returnGoalColor = sgColors.add(new ColorSetting.Builder()
        .name("return-goal-color")
        .description("Color of the return spot.")
        .defaultValue(new SettingColor(250, 124, 125, 255))
        .build()
    );

    private final Setting<SettingColor> goalColor = sgColors.add(new ColorSetting.Builder()
        .name("goal-color")
        .description("Color of the goal.")
        .defaultValue(new SettingColor(56, 212, 73, 255))
        .build()
    );

    private final Setting<SettingColor> travelDirColor = sgColors.add(new ColorSetting.Builder()
        .name("travel-dir-color")
        .description("Color of the travel direction line.")
        .defaultValue(new SettingColor(255, 190, 60, 220))
        .build()
    );

    private final Setting<SettingColor> playerColor = sgColors.add(new ColorSetting.Builder()
        .name("player-color")
        .description("Color of the account's arrow.")
        .defaultValue(new SettingColor(255, 255, 255))
        .build()
    );

    public ChunkRadar() {
        super(INFO);
    }

    private ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    private HighwayScan hunt() {
        return Modules.get().get(HighwayScan.class);
    }

    //--- the region as this radar draws it, for the web map --------------------------------------------

    /**
     * The radar the web map's pictures are drawn with: the one with main-chunk-radar on, else the
     * first chunk radar on the HUD; null when there is none. The web map is meant to look like the
     * map the player sees, settings and all.
     */
    public static ChunkRadar forWebMap() {
        ChunkRadar first = null;

        for (HudElement element : Hud.get()) {
            if (!(element instanceof ChunkRadar radar)) continue;
            if (radar.mainRadar.get()) return radar;
            if (first == null) first = radar;
        }

        return first;
    }

    /**
     * One region drawn the way render() draws its chunk layers -- terrain age, old and new chunks,
     * with this radar's colours and switches -- as one ARGB colour per chunk, indexed localZ*32 +
     * localX, 0 where nothing is drawn. The same layers run through a Pass whose "screen" is the
     * region's own chunk grid. Safe off the render thread: the maps are concurrent and nothing draws.
     */
    public int[] rasterizeRegion(ChunkDataRegion region) {
        int size = RegionPos.REGION_SIZE;
        double startX = region.regionPos.regX * size * 16.0;
        double startZ = region.regionPos.regZ * size * 16.0;

        //scale 1, origin 0, half 0, centred on the region's corner: quadAt() puts each chunk at its
        //own local coordinates
        Map<ScreenKey, PendingQuad> quads = new LinkedHashMap<>();
        emitRegionLayers(new Pass(quads, 0, 0, 1, startX, startZ, Double.MAX_VALUE, 0), region);

        int[] out = new int[size * size];
        for (PendingQuad q : quads.values()) {
            int localX = (int) Math.round(q.x);
            int localZ = (int) Math.round(q.y);
            if (localX < 0 || localX >= size || localZ < 0 || localZ >= size || q.color == null || q.color.a <= 0) continue;

            out[localZ * size + localX] = (clamp(q.color.a) << 24) | (clamp(q.color.r) << 16) | (clamp(q.color.g) << 8) | clamp(q.color.b);
        }

        return out;
    }

    private static int clamp(int channel) {
        return Math.max(0, Math.min(255, channel));
    }

    @Override
    public void render(HudRenderer renderer) {
        //the same square it has always been: 162 "background units" per 132 pixels of scale
        double size = 162 * 0.5 * backgroundScale.get() / 132;
        setSize(size, size);

        double x = this.x, y = this.y;
        renderer.quad(x, y, getWidth(), getHeight(), backgroundColor.get());

        if (mc.player == null || mc.world == null) return;

        ChunkDataManager chunkData = chunkData();
        HighwayScan hunt = hunt();
        if (chunkData == null) return;

        Dimension dim = PlayerUtils.getDimension();
        double scale = chunkScale.get();
        double range = dist.get() * scale;
        double playerX = mc.player.getX();
        double playerZ = mc.player.getZ();
        int half = getWidth() / 2;

        //one quad per screen position, the layers composited into it in order, so a chunk with
        //several layers is one blended quad rather than several overlapping ones
        Map<ScreenKey, PendingQuad> quads = new LinkedHashMap<>();
        Pass pass = new Pass(quads, x, y, scale, playerX, playerZ, range, half);

        for (ChunkDataRegion region : visibleRegions(chunkData, dim, playerX, playerZ, range)) {
            emitRegionLayers(pass, region);
        }

        if (hunt != null) emitHuntLayers(pass, hunt);

        for (PendingQuad q : quads.values()) renderer.quad(q.x, q.y, q.w, q.h, q.color);

        //lines on top of the chunks
        if (renderHighways.get()) {
            Color col = highwayColor.get();
            int toThisDimension = dim == Dimension.Overworld ? 8 : 1;

            for (NetherHighways.Highway highway : NetherHighways.all()) {
                int points = highway.xs.length;
                int segments = highway.closed ? points : points - 1;

                for (int i = 0; i < segments; i++) {
                    int from = i;
                    int to = (i + 1) % points;

                    lineBetweenWorldPoints(renderer,
                        highway.xs[from] * toThisDimension, highway.zs[from] * toThisDimension,
                        highway.xs[to] * toThisDimension, highway.zs[to] * toThisDimension,
                        x, y, half, scale, playerX, playerZ, col);
                }
            }
        }

        if (showRanges.get()) {
            if (hunt != null && hunt.isActive()) {
                drawInvestigateRange(renderer, hunt, x, y, half, scale, playerX, playerZ);
            } else {
                TrailFollower follower = TrailFollower.get();
                if (follower != null) drawFollowerRanges(renderer, follower, x, y, half, scale, playerX, playerZ);
            }
        }

        double centerX = x + getWidth() / 2.0;
        double centerY = y + getHeight() / 2.0;

        if (renderTravelDir.get() && hunt != null) {
            double yaw = hunt.travelDirYaw();
            double length = travelDirLineLength.get();

            renderer.line(centerX, centerY,
                centerX - Math.sin(Math.toRadians(yaw)) * length,
                centerY + Math.cos(Math.toRadians(yaw)) * length,
                travelDirColor.get());
        }

        if (renderPlayer.get()) {
            double yaw = mc.player.getYaw();

            double forwardX = centerX - Math.sin(Math.toRadians(yaw)) * 6.2;
            double forwardY = centerY + Math.cos(Math.toRadians(yaw)) * 6.2;
            double backLx = centerX - Math.sin(Math.toRadians(yaw + 135)) * 6.2;
            double backLy = centerY + Math.cos(Math.toRadians(yaw + 135)) * 6.2;
            double backRx = centerX - Math.sin(Math.toRadians(yaw - 135)) * 6.2;
            double backRy = centerY + Math.cos(Math.toRadians(yaw - 135)) * 6.2;

            //the HUD pipeline culls back faces, so both halves of the arrow are wound the same way
            //(the way Meteor's own quads are): centre, then round towards the tip
            renderer.triangle(centerX, centerY, backLx, backLy, forwardX, forwardY, playerColor.get());
            renderer.triangle(centerX, centerY, forwardX, forwardY, backRx, backRy, playerColor.get());
        }
    }

    //the zone a trail goal beside the road is turned for: the activation range as a circle round the
    //account, at that distance in the map's scale, and the two edges of the min-angle cone about the
    //heading as rays from the account -- a goal counts inside the circle and outside the cone. Drawn
    //as the chunks are, without regard to the element's square: a circle wider than it runs outside
    private static final Color INVESTIGATE_RANGE_COLOR = new Color(120, 200, 255, 210);
    private static final int INVESTIGATE_RANGE_SEGMENTS = 128;

    private void drawInvestigateRange(HudRenderer renderer, HighwayScan hunt, double originX, double originY, int half,
                                      double scale, double playerX, double playerZ) {
        double radius = hunt.hwInvestigateActivationRange.get();
        double heading = hunt.travelDirYaw();
        double minAngle = hunt.scanHighwayMinAngle.get();
        if (radius <= 0) return;

        double step = 360.0 / INVESTIGATE_RANGE_SEGMENTS;
        for (int i = 0; i < INVESTIGATE_RANGE_SEGMENTS; i++) {
            double a1 = i * step;
            double a2 = a1 + step;

            lineUnclipped(renderer,
                playerX + Math.cos(Math.toRadians(a1)) * radius, playerZ + Math.sin(Math.toRadians(a1)) * radius,
                playerX + Math.cos(Math.toRadians(a2)) * radius, playerZ + Math.sin(Math.toRadians(a2)) * radius,
                originX, originY, half, scale, playerX, playerZ, INVESTIGATE_RANGE_COLOR);
        }

        for (double edge : new double[]{heading - minAngle, heading + minAngle}) {
            lineUnclipped(renderer, playerX, playerZ,
                playerX - Math.sin(Math.toRadians(edge)) * radius, playerZ + Math.cos(Math.toRadians(edge)) * radius,
                originX, originY, half, scale, playerX, playerZ, INVESTIGATE_RANGE_COLOR);
        }
    }

    //trail-follower's ranges, in the web map's colours: the follow range, the backtrack range, the
    //investigate band and the max-investigate-range round the return spot. Cut off at the element's
    //edge: the backtrack range is thousands of blocks across
    private static final Color FOLLOW_RANGE_COLOR = new Color(61, 220, 132, 230);
    private static final Color BACKTRACK_RANGE_COLOR = new Color(79, 140, 255, 230);
    private static final Color FOLLOWER_INVESTIGATE_COLOR = new Color(255, 122, 26, 230);
    private static final Color MAX_INVESTIGATE_COLOR = new Color(30, 200, 200, 230);
    private static final double RANGE_ARC_STEP_DEG = 3;

    /**
     * What trail-follower picks goals by, round the account, as the web map's range overlay draws it.
     * The follow and backtrack ranges are circles, or with strict-travel-dir (and keep-ahead-angle
     * under 180) sectors keep-ahead-angle either side of the travel direction. With use-investigate,
     * the band an investigation starts from: further than investigate-min-angle off the heading (the
     * travel direction with strict-travel-dir, else the view), between min-investigate-range and
     * investigate-activation-range. While investigating, max-investigate-range round the return spot,
     * a circle as the follower measures it. Only for the modes that follow trail goals.
     */
    private void drawFollowerRanges(HudRenderer renderer, TrailFollower follower, double originX, double originY, int half,
                                    double scale, double playerX, double playerZ) {
        TrailFollower.FollowMode mode = follower.currentMode();

        if (mode == TrailFollower.FollowMode.Line) {
            drawFollowerLine(renderer, follower, originX, originY, half, scale, playerX, playerZ);
            return;
        }

        if (!TrailFollower.followsTrail(mode)) return;

        boolean nether = PlayerUtils.getDimension() == Dimension.Nether;
        double close = nether ? follower.maxFollowRange.get() : follower.maxFollowRangeOw.get();
        double backtrack = follower.maxBacktrackRange.get();
        double travelYaw = follower.travelYaw();
        boolean strict = follower.strictTravelDir.get();
        double keepAhead = follower.keepAheadAngle.get();
        boolean sectors = strict && keepAhead < 180;

        RangeDraw draw = new RangeDraw(renderer, originX, originY, half, scale, playerX, playerZ);

        for (int i = 0; i < 2; i++) {
            double radius = i == 0 ? close : backtrack;
            Color color = i == 0 ? FOLLOW_RANGE_COLOR : BACKTRACK_RANGE_COLOR;
            boolean dashed = i == 1;
            if (radius <= 0) continue;

            if (sectors) {
                draw.arc(playerX, playerZ, radius, travelYaw - keepAhead, travelYaw + keepAhead, color, dashed);
                draw.ray(playerX, playerZ, radius, travelYaw - keepAhead, 0, color);
                draw.ray(playerX, playerZ, radius, travelYaw + keepAhead, 0, color);
            } else {
                draw.arc(playerX, playerZ, radius, 0, 360, color, dashed);
            }
        }

        double minRange = Math.max(1, follower.minInvestigateRange.get());
        double activation = follower.investigateActivationRange.get();
        double minAngle = follower.investigateMinAngle.get();
        if (follower.useInvestigate.get() && mode != TrailFollower.FollowMode.Area && activation > minRange && minAngle < 180) {
            double heading = strict ? travelYaw : mc.player.getYaw();
            double halfBand = 180 - minAngle;
            double back = heading + 180;

            draw.arc(playerX, playerZ, activation, back - halfBand, back + halfBand, FOLLOWER_INVESTIGATE_COLOR, false);
            draw.arc(playerX, playerZ, minRange, back - halfBand, back + halfBand, FOLLOWER_INVESTIGATE_COLOR, false);
            draw.ray(playerX, playerZ, activation, back - halfBand, minRange, FOLLOWER_INVESTIGATE_COLOR);
            draw.ray(playerX, playerZ, activation, back + halfBand, minRange, FOLLOWER_INVESTIGATE_COLOR);
        }

        ChunkPos returnGoal = follower.returnGoal;
        double maxInvestigate = follower.maxInvestigateRange.get();
        if (follower.status == TrailFollower.Status.Investigating && returnGoal != null && maxInvestigate > 0) {
            draw.arc(returnGoal.getCenterX(), returnGoal.getCenterZ(), maxInvestigate, 0, 360, MAX_INVESTIGATE_COLOR, false);
        }
    }

    //Line mode's line, cut off at the element's edge like the highways
    private static final Color FOLLOW_LINE_COLOR = new Color(230, 80, 230, 230);
    private static final double LINE_WORLD_EDGE = 30_000_000;

    /**
     * The line Line mode follows, through the centres of the chunks it is defined by, as the follower
     * reads its settings: with line-to the one segment from line-from to line-to, else the eight rays
     * out of line-from along the axes and the diagonals, to the world's edge.
     */
    private void drawFollowerLine(HudRenderer renderer, TrailFollower follower, double originX, double originY, int half,
                                  double scale, double playerX, double playerZ) {
        double fromX = (follower.lineFromX.get() >> 4) * 16 + 8;
        double fromZ = (follower.lineFromZ.get() >> 4) * 16 + 8;

        if (follower.lineTo.get()) {
            double toX = (follower.lineToX.get() >> 4) * 16 + 8;
            double toZ = (follower.lineToZ.get() >> 4) * 16 + 8;
            lineBetweenWorldPoints(renderer, fromX, fromZ, toX, toZ, originX, originY, half, scale, playerX, playerZ, FOLLOW_LINE_COLOR);
            return;
        }

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                lineBetweenWorldPoints(renderer, fromX, fromZ, fromX + dx * LINE_WORLD_EDGE, fromZ + dz * LINE_WORLD_EDGE,
                    originX, originY, half, scale, playerX, playerZ, FOLLOW_LINE_COLOR);
            }
        }
    }

    /** Arcs and rays round a world point, in the player's yaw convention, cut off at the element's edge. */
    private final class RangeDraw {
        final HudRenderer renderer;
        final double originX, originY, scale, playerX, playerZ;
        final int half;

        RangeDraw(HudRenderer renderer, double originX, double originY, int half, double scale, double playerX, double playerZ) {
            this.renderer = renderer;
            this.originX = originX;
            this.originY = originY;
            this.half = half;
            this.scale = scale;
            this.playerX = playerX;
            this.playerZ = playerZ;
        }

        //the point `dist` blocks from (x, z) along a yaw: 0 is +Z, -90 is +X
        double px(double x, double yaw, double dist) {
            return x - Math.sin(Math.toRadians(yaw)) * dist;
        }

        double pz(double z, double yaw, double dist) {
            return z + Math.cos(Math.toRadians(yaw)) * dist;
        }

        /** The arc from yaw `from` to yaw `to`; dashed draws every other step. */
        void arc(double x, double z, double radius, double from, double to, Color color, boolean dashed) {
            int steps = Math.max(2, (int) Math.ceil(Math.abs(to - from) / RANGE_ARC_STEP_DEG));
            for (int i = 0; i < steps; i++) {
                if (dashed && i % 2 == 1) continue;
                double a1 = from + (to - from) * i / steps;
                double a2 = from + (to - from) * (i + 1) / steps;
                lineBetweenWorldPoints(renderer, px(x, a1, radius), pz(z, a1, radius), px(x, a2, radius), pz(z, a2, radius),
                    originX, originY, half, scale, playerX, playerZ, color);
            }
        }

        /** A ray along a yaw from `fromDist` to `toDist` blocks out. */
        void ray(double x, double z, double toDist, double yaw, double fromDist, Color color) {
            lineBetweenWorldPoints(renderer, px(x, yaw, fromDist), pz(z, yaw, fromDist), px(x, yaw, toDist), pz(z, yaw, toDist),
                originX, originY, half, scale, playerX, playerZ, color);
        }
    }

    /** A line between two world points in the map's scale, drawn whole wherever it falls, as the chunk quads are. */
    private void lineUnclipped(HudRenderer renderer, double worldX1, double worldZ1, double worldX2, double worldZ2,
                               double originX, double originY, int half, double scale,
                               double playerX, double playerZ, Color color) {
        double x1 = (worldX1 - playerX) / 16 * scale + half + originX;
        double y1 = (worldZ1 - playerZ) / 16 * scale + half + originY;
        double x2 = (worldX2 - playerX) / 16 * scale + half + originX;
        double y2 = (worldZ2 - playerZ) / 16 * scale + half + originY;
        renderer.line(x1, y1, x2, y2, color);
    }

    //only the regions the visible window touches, looked up rather than created
    private Collection<ChunkDataRegion> visibleRegions(ChunkDataManager chunkData, Dimension dimension, double playerX, double playerZ, double range) {
        ConcurrentHashMap<RegionPos, ChunkDataRegion> regionList = chunkData.getDimensionRegionList(dimension);

        int minRx = RegionPos.toRegionCoord((int) Math.floor((playerX - range) / 16.0));
        int maxRx = RegionPos.toRegionCoord((int) Math.ceil((playerX + range) / 16.0));
        int minRz = RegionPos.toRegionCoord((int) Math.floor((playerZ - range) / 16.0));
        int maxRz = RegionPos.toRegionCoord((int) Math.ceil((playerZ + range) / 16.0));

        long cells = (long) (maxRx - minRx + 1) * (long) (maxRz - minRz + 1);
        if (cells > regionList.size()) return regionList.values();

        ArrayList<ChunkDataRegion> visible = new ArrayList<>();
        for (int rx = minRx; rx <= maxRx; rx++) {
            for (int rz = minRz; rz <= maxRz; rz++) {
                ChunkDataRegion region = regionList.get(new RegionPos(rx, rz));
                if (region != null) visible.add(region);
            }
        }
        return visible;
    }

    //one frame's mapping from chunk coordinates to the widget
    private static final class Pass {
        final Map<ScreenKey, PendingQuad> acc;
        final double originX, originY, scale, playerX, playerZ, range;
        final int half;

        Pass(Map<ScreenKey, PendingQuad> acc, double originX, double originY, double scale, double playerX, double playerZ, double range, int half) {
            this.acc = acc;
            this.originX = originX;
            this.originY = originY;
            this.scale = scale;
            this.playerX = playerX;
            this.playerZ = playerZ;
            this.range = range;
            this.half = half;
        }

        boolean visible(int startX, int startZ) {
            return Math.abs(playerX - startX) < range && Math.abs(playerZ - startZ) < range;
        }

        void quadAt(double worldX, double worldZ, Color c) {
            if (c == null || c.a <= 0) return;

            double screenX = (worldX - playerX) / 16 * scale + half + originX;
            double screenY = (worldZ - playerZ) / 16 * scale + half + originY;

            ScreenKey key = new ScreenKey(screenX, screenY);
            PendingQuad existing = acc.get(key);

            if (existing == null) {
                acc.put(key, new PendingQuad(screenX, screenY, scale, scale, c));
            } else {
                existing.color = compositeOver(existing.color, c);
            }
        }

        void quad(ChunkPosSerializable chunkPos, Color c) {
            if (visible(chunkPos.getStartX(), chunkPos.getStartZ())) quadAt(chunkPos.getStartX(), chunkPos.getStartZ(), c);
        }

        void quad(ChunkPos chunkPos, Color c) {
            if (visible(chunkPos.getStartX(), chunkPos.getStartZ())) quadAt(chunkPos.getStartX(), chunkPos.getStartZ(), c);
        }
    }

    //the layer sequence, which is also the z-order
    private void emitRegionLayers(Pass p, ChunkDataRegion region) {
        if (showTerrain.get()) {
            Color newColor = newTerrainColor.get();
            Color oldColor = oldTerrainColor.get();
            Color ancientColor = ancientTerrainColor.get();

            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.terrainAge.entrySet()) {
                int v = entry.getValue();
                Color col = v == TERRAIN_AGE_1_19 ? newColor : v == TERRAIN_AGE_1_12 ? oldColor : ancientColor;
                p.quad(entry.getKey(), col);
            }
        }

        if (renderOldChunks.get()) {
            Color col = oldChunkColor.get();
            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.oldChunks.entrySet()) {
                if (entry.getValue() == OLD_CHUNK) p.quad(entry.getKey(), col);
            }
        }

        if (renderNewChunks.get()) {
            Color col = newChunkColor.get();
            for (Map.Entry<ChunkPosSerializable, Integer> entry : region.oldChunks.entrySet()) {
                if (entry.getValue() == NEW_CHUNK) p.quad(entry.getKey(), col);
            }
        }
    }

    private void emitHuntLayers(Pass p, HighwayScan hunt) {
        if (renderTrailGoals.get()) {
            TrailGoals trails = hunt.trails();

            Color recent = recentGoalColor.get();
            Color old = oldGoalColor.get();
            Color ancient = ancientGoalColor.get();

            for (ChunkPos goal : trails.goals(TrailGoals.Source.Ancient).keySet()) p.quad(goal, ancient);
            for (ChunkPos goal : trails.goals(TrailGoals.Source.Old).keySet()) p.quad(goal, old);
            for (ChunkPos goal : trails.goals(TrailGoals.Source.Recent).keySet()) p.quad(goal, recent);
        }

        if (renderReturnArea.get()) {
            Color col = returnAreaColor.get();
            for (ChunkPos chunkPos : hunt.returnArea) p.quad(chunkPos, col);

            if (hunt.returnGoal != null) p.quad(hunt.returnGoal, returnGoalColor.get());
        }

        if (renderGoal.get() && hunt.goal != null) p.quad(hunt.goal, goalColor.get());
    }

    /**
     * One line between two world positions, clipped to the element's own box: a highway is thirty
     * million blocks long, and unclipped it is a line across the whole screen. Liang-Barsky against
     * the four edges, which also throws away the lines that miss the box altogether.
     */
    private void lineBetweenWorldPoints(HudRenderer renderer, double worldX1, double worldZ1, double worldX2, double worldZ2,
                                        double originX, double originY, int half, double scale,
                                        double playerX, double playerZ, Color color) {
        double x1 = (worldX1 - playerX) / 16 * scale + half + originX;
        double y1 = (worldZ1 - playerZ) / 16 * scale + half + originY;
        double x2 = (worldX2 - playerX) / 16 * scale + half + originX;
        double y2 = (worldZ2 - playerZ) / 16 * scale + half + originY;

        double dx = x2 - x1;
        double dy = y2 - y1;

        double left = originX;
        double right = originX + getWidth();
        double top = originY;
        double bottom = originY + getHeight();

        double[] edge = {-dx, dx, -dy, dy};
        double[] room = {x1 - left, right - x1, y1 - top, bottom - y1};

        double from = 0;
        double to = 1;

        for (int i = 0; i < 4; i++) {
            if (edge[i] == 0) {
                if (room[i] < 0) return;
                continue;
            }

            double at = room[i] / edge[i];

            if (edge[i] < 0) {
                if (at > to) return;
                if (at > from) from = at;
            } else {
                if (at < from) return;
                if (at < to) to = at;
            }
        }

        renderer.line(x1 + from * dx, y1 + from * dy, x1 + to * dx, y1 + to * dy, color);
    }

    private record ScreenKey(long bitsX, long bitsY) {
        ScreenKey(double x, double y) {
            this(Double.doubleToLongBits(x), Double.doubleToLongBits(y));
        }
    }

    private static final class PendingQuad {
        final double x, y, w, h;
        Color color;

        PendingQuad(double x, double y, double w, double h, Color color) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.color = color;
        }
    }

    //Porter-Duff "src over dst", computed once rather than drawn and blended twice
    private static Color compositeOver(Color dst, Color src) {
        if (src == null || src.a <= 0) return dst;
        if (dst == null || dst.a <= 0) return src;

        double srcA = src.a / 255.0;
        double dstA = dst.a / 255.0;
        double outA = srcA + dstA * (1.0 - srcA);

        if (outA <= 0.0) return new Color(0, 0, 0, 0);

        int outR = (int) Math.round((src.r * srcA + dst.r * dstA * (1.0 - srcA)) / outA);
        int outG = (int) Math.round((src.g * srcA + dst.g * dstA * (1.0 - srcA)) / outA);
        int outB = (int) Math.round((src.b * srcA + dst.b * dstA * (1.0 - srcA)) / outA);

        return new Color(outR, outG, outB, (int) Math.round(outA * 255.0));
    }
}
