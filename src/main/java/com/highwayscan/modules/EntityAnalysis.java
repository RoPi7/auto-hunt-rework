package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.utils.ChatLog;
import meteordevelopment.meteorclient.events.world.ParticleEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EntityTypeListSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.SpawnGroup;
import net.minecraft.fluid.Fluids;
import net.minecraft.item.Item;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.Chunk;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/**
 * Reads the entities around the account for portal-skip-detector and indicators.
 *
 * Every mob is weighed (by kind, and by how far its height is from the middle of the nether) and
 * counted to the chunk it stands in, as long as that chunk was not yet within SEEN_MAX_DIST of the
 * account -- what is counted is what was there before the account came, not what spawned for it.
 * Once a chunk comes within that distance its count is spread over the chunks around it, which is
 * what area-analysis's suspicion level and the mob-count indicators read. On the way it marks items
 * on the floor, positions of the position-relevant mobs, mobs in lava, high striders, odd entities
 * in the nether and other players' rockets, and passes the items, particles, mobs deep down and
 * suspicious entities to the indicators module.
 */
public class EntityAnalysis extends Module {
    //--- scoring: the model every chunk's mob score is made by, so they compare with each other -------

    /** Distance in blocks at which a chunk counts as fully seen, i.e. with all of its mobs. */
    private static final int SEEN_MAX_DIST = 60;

    /** Minimum distance, divided by the sampled player speed, for a mob to be counted at all. */
    private static final double MOB_DISTANCE_THRESHOLD = 64.0;

    private static final int ENDERMAN_WEIGHT = 7;
    private static final int WITHER_SKELETON_WEIGHT = 3;
    private static final int BLAZE_WEIGHT = 3;
    private static final int GHAST_WEIGHT = 4;
    private static final int MAGMA_SLIME_WEIGHT = 3;
    private static final int PIGLIN_WEIGHT = 2;
    private static final int ZOMBIFIED_PIGLIN_WEIGHT = 2;
    private static final int HOGLIN_WEIGHT = 2;

    /** Weight multiplier for a mob in or on top of lava. */
    private static final int IN_LAVA_MULTIPLIER = 1;

    /** Height term: how much a mob far from CENTER counts for, and which y counts as the centre. */
    private static final double HEIGHT_FACTOR = 154.0;
    private static final double CENTER = 75;

    /** Scales the per-tick player speed that MOB_DISTANCE_THRESHOLD is divided by. */
    private static final double SPEED_MULT = 0.6181818181818178;

    /** Suspicious items nearer than this are ignored -- at that range they are the player's own. */
    private static final double SUS_ITEM_MIN_DIST = 3.0;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgMobWeights = settings.createGroup("Mob Weights");

    private final Setting<Integer> skeletonWeight = sgMobWeights.add(new IntSetting.Builder()
        .name("skeleton-weigth")
        .description("Spawn weight of a skeleton.")
        .defaultValue(3)
        .min(1)
        .sliderMax(20)
        .build()
    );

    private final Setting<Boolean> inLavaMsg = sgMobWeights.add(new BoolSetting.Builder()
        .name("in-lava-msg")
        .description("Say it in chat when a mob is in or on top of lava, and count it for high-amount-of-on-lava-entities.")
        .defaultValue(true)
        .build()
    );

    //12, the old profile's value: at 1 a single enderman at y 32 weighs over 600 and every mob
    //count is far past the mob-count thresholds
    private final Setting<Double> heightPow = sgMobWeights.add(new DoubleSetting.Builder()
        .name("height-pow")
        .description("Power of the height slope: how steeply a mob's weight rises with its distance from the nether's middle height (y 75). The higher, the more only mobs far from it are weighed up -- at 1 a mob at y 32 counts nearly 90 times over.")
        .defaultValue(12)
        .min(0)
        .sliderMax(10)
        .build()
    );

    private final Setting<Boolean> logPositions = sgMobWeights.add(new BoolSetting.Builder()
        .name("log-positions")
        .description("Say in chat how far off the block grid each position-relevant mob stands.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Double> mobConsRadius = sgGeneral.add(new DoubleSetting.Builder()
        .name("mob-cons-radius")
        .description("How far, in chunks, a chunk's mob count is spread over the chunks around it.")
        .defaultValue(3.5)
        .min(0)
        .sliderMax(1000)
        .build()
    );

    private final Setting<Boolean> markRockets = sgGeneral.add(new BoolSetting.Builder()
        .name("mark-rockets")
        .description("Mark the chunks other players' rockets fly through.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Set<EntityType<?>>> positionRelevantMobs = sgGeneral.add(new EntityTypeListSetting.Builder()
        .name("position-relevant-entities")
        .description("The entities whose positions are kept, for area-analysis's mob density.")
        .defaultValue(EntityType.PLAYER)
        .build()
    );

    private final Setting<Double> mobPosModulo = sgGeneral.add(new DoubleSetting.Builder()
        .name("mob-pos-modulo")
        .description("The grid the positions are measured against, in blocks.")
        .defaultValue(0.5)
        .min(Double.MIN_VALUE)
        .sliderMax(2)
        .build()
    );

    //chat only for the readings worth hearing about; the per-mob grid offsets are log-positions'
    private final ChatLog chat = ChatLog.importantOnly(this);

    public EntityAnalysis() {
        super(HighwayScanAddon.CATEGORY, "entity-analysis", "Counts and weighs the mobs around the account, for portal-skip-detector and indicators.");
    }

    private ChunkDataManager chunkData() {
        return Modules.get().get(ChunkDataManager.class);
    }

    private final Set<Integer> hasScannedMobId = new HashSet<>();
    //the chunks the two mob-count indicators have fired for, this session
    private final Set<ChunkPos> firedHigh = new HashSet<>();
    private final Set<ChunkPos> firedVeryHigh = new HashSet<>();
    private Dimension lastDimension = null;

    private double playerLastX = Double.NaN;
    private double playerLastZ = Double.NaN;
    private double playerSpeedXZ = 0;

    private int intervalCounter = 0;

    @Override
    public void onActivate() {
        hasScannedMobId.clear();
        lastDimension = null;
        intervalCounter = 0;

        if (mc.player != null) {
            playerLastX = mc.player.getX();
            playerLastZ = mc.player.getZ();
        } else {
            playerLastX = Double.NaN;
            playerLastZ = Double.NaN;
        }
    }

    private void scanEntities() {
        ChunkDataManager chunkData = chunkData();
        PortalSkipDetector detector = PortalSkipDetector.get();
        Indicators indicators = Indicators.get();
        Dimension dimension = PlayerUtils.getDimension();

        for (Entity entity : mc.world.getEntities()) {
            if (!hasScannedMobId.add(entity.getId())) continue;

            EntityType<?> type = entity.getType();
            ChunkPos chunkPos = entity.getChunkPos();
            BlockPos blockPos = entity.getBlockPos();

            if (type.getSpawnGroup() == SpawnGroup.MONSTER && indicators.enabled(Indicators.Indicator.MobsBelow)
                && entity.getY() < indicators.mobsBelowThreshold.get()) {
                indicators.pingOrDc(Indicators.Indicator.MobsBelow, "Monster below " + indicators.mobsBelowThreshold.get() + ": " + type.getName().getString() + " at y " + (int) entity.getY(), chunkPos);
            }

            if (type == EntityType.ITEM) {
                chunkData.putFloorItem(chunkPos, 1);

                if (indicators.enabled(Indicators.Indicator.SuspiciousItem)
                    && entity.getEntityPos().distanceTo(mc.player.getEntityPos()) > SUS_ITEM_MIN_DIST) {
                    Item item = ((ItemEntity) entity).getStack().getItem();
                    var wanted = dimension == Dimension.Nether ? indicators.suspiciousItemsNether.get() : indicators.suspiciousItemsOverworld.get();
                    if (wanted.contains(item)) {
                        indicators.pingOrDc(Indicators.Indicator.SuspiciousItem, "Found suspicious item: " + item.getName().getString(), chunkPos);
                    }
                }
            }

            int weight;
            boolean netherMonster = true;
            boolean entityInLava = false;

            if (type == EntityType.ZOMBIFIED_PIGLIN) {
                entityInLava = blockPos.getY() < 34 && mc.world.getBlockState(blockPos).getFluidState().getFluid() == Fluids.LAVA;
                weight = ZOMBIFIED_PIGLIN_WEIGHT;
            } else if (type == EntityType.PIGLIN) {
                weight = PIGLIN_WEIGHT;
            } else if (type == EntityType.ENDERMAN) {
                weight = ENDERMAN_WEIGHT;
            } else if (type == EntityType.SKELETON) {
                weight = skeletonWeight.get();
            } else if (type == EntityType.WITHER_SKELETON) {
                weight = WITHER_SKELETON_WEIGHT;
            } else if (type == EntityType.BLAZE) {
                weight = BLAZE_WEIGHT;
            } else if (type == EntityType.GHAST) {
                weight = GHAST_WEIGHT;
            } else if (type == EntityType.MAGMA_CUBE) {
                weight = MAGMA_SLIME_WEIGHT;
                entityInLava = blockPos.getY() < 34 && mc.world.getBlockState(blockPos.down()).getFluidState().getFluid() == Fluids.LAVA;
            } else if (type == EntityType.HOGLIN) {
                weight = HOGLIN_WEIGHT;
            } else if (type == EntityType.PIGLIN_BRUTE || type == EntityType.STRIDER) {
                weight = 0;
            } else {
                netherMonster = false;
                weight = 0;
            }

            //only mobs far enough off for the account not to have caused them, in chunks not yet seen
            if (Math.hypot(entity.getX() - mc.player.getX(), entity.getZ() - mc.player.getZ()) <= MOB_DISTANCE_THRESHOLD / playerSpeedXZ) continue;
            if (chunkData.getMobRadiusChunk(chunkPos)) continue;

            if (entityInLava) {
                weight = weight * IN_LAVA_MULTIPLIER;
                if (inLavaMsg.get()) {
                    chat.important("[EntityAnalysis] entity in or above lava at " + blockPos.toShortString());
                    chunkData.addOnLavaEntity(chunkPos, 1);
                }
            }

            int floor = dimension == Dimension.Nether ? 32 : -320;
            double definiteFactor = Math.abs(Math.max(entity.getY(), floor) - CENTER) / CENTER;
            double heightMultiplier = 1 + Math.pow(definiteFactor, heightPow.get()) * HEIGHT_FACTOR;

            chunkData.addMob(chunkPos, (int) (weight * heightMultiplier));

            if (positionRelevantMobs.get().contains(type)) {
                ArrayList<Vec3d> positions = new ArrayList<>(chunkData.getMobPositions(chunkPos));
                Vec3d pos = entity.getEntityPos();
                positions.add(pos);
                chunkData.putMobPositions(chunkPos, positions);

                if (logPositions.get()) {
                    double m = mobPosModulo.get();
                    chat.important(new Vec3d(gridOffset(pos.x, m), gridOffset(pos.y, m), gridOffset(pos.z, m)).toString());
                }
            }

            if (type == EntityType.STRIDER && detector.enabled(PortalSkipDetector.Indicator.HighUpStrider)
                && mc.world.getBlockState(blockPos.down(2)).getFluidState().getFluid() == Fluids.FLOWING_LAVA
                && mc.world.getBlockState(blockPos.down(3)).getFluidState().getFluid() == Fluids.FLOWING_LAVA) {
                chunkData.addMark(ChunkDataManager.Mark.HighStrider, chunkPos);
                detector.pingOrDc(PortalSkipDetector.Indicator.HighUpStrider, "Strider in a lava column", chunkPos);
            }

            if (dimension == Dimension.Nether && !netherMonster && !ordinaryInNether(type)) {
                chat.important("[EntityAnalysis] unusual entity in the nether: " + type.getName().getString() + ", age " + entity.age);
                chunkData.addMark(ChunkDataManager.Mark.UnusualEntity, chunkPos);
            }

            if (markRockets.get() && type == EntityType.FIREWORK_ROCKET) {
                chat.important("[EntityAnalysis] rocket at " + blockPos.toShortString());
                chunkData.addMark(ChunkDataManager.Mark.Rocket, chunkPos);
            }

            if (dimension == Dimension.Nether && indicators.enabled(Indicators.Indicator.SusEntity) && indicators.susEntities.get().contains(type)) {
                indicators.pingOrDc(Indicators.Indicator.SusEntity, "Found entity: " + type.getName().getString(), chunkPos);
            }
        }
    }

    //how far a coordinate is off the grid of the given size, in the old analysis's convention
    private static double gridOffset(double v, double m) {
        double offset = v % m;
        return v < 0 ? offset + m / 2 : offset - m / 2;
    }

    //the entities the nether has anyway: dropped things, projectiles, players and the like
    private static boolean ordinaryInNether(EntityType<?> type) {
        return type == EntityType.ITEM || type == EntityType.FALLING_BLOCK || type == EntityType.FIREWORK_ROCKET
            || type == EntityType.FIREBALL || type == EntityType.EXPERIENCE_ORB || type == EntityType.STRIDER
            || type == EntityType.ARROW || type == EntityType.EXPERIENCE_BOTTLE || type == EntityType.END_CRYSTAL
            || type == EntityType.SMALL_FIREBALL || type == EntityType.SPLASH_POTION || type == EntityType.LINGERING_POTION
            || type == EntityType.CHICKEN || type == EntityType.PLAYER;
    }

    /** A chunk's mob count spread over the chunks within mob-cons-radius, as a half circle round it. */
    private void addConsChunks(ChunkPos chunkPos) {
        ChunkDataManager chunkData = chunkData();
        PortalSkipDetector detector = PortalSkipDetector.get();

        int mobCount = Math.max(chunkData.getPreExistingMobs(chunkPos), 0);
        if (mobCount == 0) return;

        double radius = mobConsRadius.get();
        int ceilRad = (int) Math.ceil(radius);

        for (int x = -ceilRad; x <= ceilRad; x++) {
            for (int z = -ceilRad; z <= ceilRad; z++) {
                double distance = Math.hypot(x, z);
                if (distance > radius) continue;

                ChunkPos pos = new ChunkPos(chunkPos.x + x, chunkPos.z + z);
                double value = mobCount * Math.sqrt(4 - Math.pow(2 * distance / radius, 2));
                double total = chunkData.getPreExistingMobsCons(pos) + value;

                //the mob-count indicators, for an old chunk -- once each per chunk: the count only
                //grows as more chunks around it are spread, and each addition would fire again
                if (chunkData.getOldChunk(pos) == 1) {
                    if (total > detector.highAmountOfEntitiesThreshold.get() && detector.enabled(PortalSkipDetector.Indicator.HighAmountOfEntities)
                        && firedHigh.add(pos)) {
                        detector.pingOrDc(PortalSkipDetector.Indicator.HighAmountOfEntities, "High amount of entities: " + (int) total, pos);
                    }
                    if (total > detector.veryHighAmountOfEntitiesThreshold.get() && detector.enabled(PortalSkipDetector.Indicator.VeryHighAmountOfEntities)
                        && firedVeryHigh.add(pos)) {
                        detector.pingOrDc(PortalSkipDetector.Indicator.VeryHighAmountOfEntities, "Very high amount of entities: " + (int) total, pos);
                    }
                }

                chunkData.addPreExistingMobsCons(pos, value);
            }
        }
    }

    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null) return;

        //entity ids restart low in a new dimension: a leftover id would skip a brand new mob
        Dimension dimension = PlayerUtils.getDimension();
        if (dimension != lastDimension) {
            lastDimension = dimension;
            hasScannedMobId.clear();
        }

        //the speed first: the scan divides by it. NaN means no position sampled yet
        if (Double.isNaN(playerLastX)) {
            playerLastX = mc.player.getX();
            playerLastZ = mc.player.getZ();
        }

        playerSpeedXZ = Math.max(1, Math.hypot(playerLastX - mc.player.getX(), playerLastZ - mc.player.getZ()) * SPEED_MULT);
        playerLastX = mc.player.getX();
        playerLastZ = mc.player.getZ();

        scanEntities();

        if (++intervalCounter <= 4) return;
        intervalCounter = 0;

        ChunkDataManager chunkData = chunkData();
        PortalSkipDetector detector = PortalSkipDetector.get();
        int onLavaEntities = 0;

        for (Chunk chunk : Utils.chunks()) {
            ChunkPos chunkPos = chunk.getPos();
            if (Math.hypot(mc.player.getX() - (chunkPos.getStartX() + 8), mc.player.getZ() - (chunkPos.getStartZ() + 8)) >= SEEN_MAX_DIST) continue;

            if (!chunkData.getMobRadiusChunk(chunkPos)) {
                addConsChunks(chunkPos);
                chunkData.putMobRadiusChunk(chunkPos, true);
            }

            onLavaEntities += chunkData.getOnLavaEntities(chunkPos);
        }

        if (detector.enabled(PortalSkipDetector.Indicator.HighAmountOfOnLavaEntities) && onLavaEntities > detector.lavaEntityThreshold.get()) {
            detector.pingOrDc(PortalSkipDetector.Indicator.HighAmountOfOnLavaEntities, "Lava entities exceeded the threshold: " + onLavaEntities);
        }
    }

    @EventHandler
    private void onAddParticle(ParticleEvent event) {
        Indicators indicators = Indicators.get();
        if (indicators.enabled(Indicators.Indicator.SusParticle) && indicators.susParticles.get().contains(event.particle.getType())) {
            indicators.pingOrDc(Indicators.Indicator.SusParticle, "Suspicious particles found");
        }
    }
}
