package com.highwayscan.modules;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.Reactions;
import com.highwayscan.utils.Reactions.Alert;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.ChunkDataEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BlockListSetting;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EntityTypeListSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StorageBlockListSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.render.MeteorToast;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.block.entity.DispenserBlockEntity;
import net.minecraft.block.entity.EnderChestBlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.fluid.Fluids;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ChunkDeltaUpdateS2CPacket;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Alerts on stashes: a chunk with enough chests, barrels or other storage in it as it arrives (not in
 * a mansion), a group of entities that carry chests, chest minecarts -- one in the nether, two or more
 * stacked within a block of each other, one standing off the middle of its block where somebody pushed
 * it -- and block updates of the alert blocks. All of it is this module's own reading: it works
 * whenever the module is on, whatever chunk-analysis does.
 */
public class StashAlert extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgMinecarts = settings.createGroup("Minecarts");

    private final ChatLog chat = ChatLog.importantOnly(this);

    //chest minecarts within STACK_RADIUS blocks of a minecart, that one included, before they are a stack
    private static final int STACK_MINIMUM = 2;
    private static final double STACK_RADIUS = 1.0;

    private static final Direction[] SEARCH_DIRS = {Direction.EAST, Direction.NORTH, Direction.WEST, Direction.SOUTH, Direction.UP};

    private final Setting<List<BlockEntityType<?>>> storageBlocks = sgGeneral.add(new StorageBlockListSetting.Builder()
        .name("storage-blocks")
        .description("Select the storage blocks to search for.")
        .defaultValue(StorageBlockListSetting.STORAGE_BLOCKS)
        .build()
    );

    private final Setting<Integer> minimumStorageCountChests = sgGeneral.add(new IntSetting.Builder()
        .name("minimum-storage-count-chests")
        .description("The minimum amount of chests in a chunk to call it a stash.")
        .defaultValue(8)
        .min(1)
        .sliderMin(1)
        .build()
    );

    private final Setting<Integer> minimumStorageCountBarrels = sgGeneral.add(new IntSetting.Builder()
        .name("minimum-storage-count-barrels")
        .description("The minimum amount of barrels in a chunk to call it a stash.")
        .defaultValue(10)
        .min(1)
        .sliderMin(1)
        .build()
    );

    private final Setting<Integer> minimumStorageCountEntityChests = sgGeneral.add(new IntSetting.Builder()
        .name("minimum-storage-count-entity")
        .description("The minimum amount of entityChestEntities in a chunk to call it a stash.")
        .defaultValue(7)
        .min(1)
        .sliderMin(1)
        .build()
    );

    private final Setting<Integer> minimumStorageCountOther = sgGeneral.add(new IntSetting.Builder()
        .name("minimum-storage-count-other")
        .description("The minimum amount of ender chests, furnaces, dispensers, droppers and hoppers together in a chunk to call it a stash.")
        .defaultValue(50)
        .min(1)
        .sliderMin(1)
        .build()
    );

    private final Setting<Integer> minimumDistance = sgGeneral.add(new IntSetting.Builder()
        .name("minimum-distance")
        .description("The minimum distance you must be from spawn to record a certain chunk.")
        .defaultValue(0)
        .min(0)
        .sliderMax(10000)
        .build()
    );

    private final Setting<Boolean> sendNotifications = sgGeneral.add(new BoolSetting.Builder()
        .name("notifications")
        .description("Sends Minecraft notifications when new stashes are found.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Mode> notificationMode = sgGeneral.add(new EnumSetting.Builder<Mode>()
        .name("notification-mode")
        .description("The mode to use for notifications.")
        .defaultValue(Mode.Both)
        .visible(sendNotifications::get)
        .build()
    );

    public final Setting<Boolean> logOnStash = sgGeneral.add(new BoolSetting.Builder()
        .name("log-on-stash")
        .description("Logs off if a stash is found.")
        .defaultValue(false)
        .build()
    );

    private final Setting<List<Block>> mansionBlocks = sgGeneral.add(new BlockListSetting.Builder()
        .name("mansionBlocks")
        .description("Blocks which together indicate a mansion: a chunk with enough storage and all of these in it is passed over. Empty: no chunk is passed over.")
        .defaultValue(Blocks.DARK_OAK_LOG, Blocks.OAK_PLANKS, Blocks.BIRCH_PLANKS, Blocks.DARK_OAK_PLANKS)
        .build()
    );

    private final Setting<List<Block>> alertBlocks = sgGeneral.add(new BlockListSetting.Builder()
        .name("alert-blocks")
        .description("Updates of these blocks arriving signal stash activity: said in chat, and the chunk marked as still flowing.")
        .build()
    );

    private final Setting<Set<EntityType<?>>> entityChestEntities = sgGeneral.add(new EntityTypeListSetting.Builder()
        .name("entityChestEntities")
        .description("Specific entities with chests.")
        .defaultValue(EntityType.PLAYER)
        .build()
    );

    public final Setting<Alert> stackedMinecarts = sgMinecarts.add(new EnumSetting.Builder<Alert>()
        .name("stacked-minecarts")
        .description(STACK_MINIMUM + " or more chest minecarts within a block of a chest minecart, that one included." + Reactions.ALERT_HELP)
        .defaultValue(Alert.LogOff)
        .build()
    );

    public final Setting<Alert> minecartInNether = sgMinecarts.add(new EnumSetting.Builder<Alert>()
        .name("minecart-in-nether")
        .description("A chest minecart in the nether." + Reactions.ALERT_HELP)
        .defaultValue(Alert.LogOff)
        .build()
    );

    private final Setting<Boolean> pingSusMinecarts = sgMinecarts.add(new BoolSetting.Builder()
        .name("ping-sus-minecarts")
        .description("A toast for a chest minecart standing off the middle of its block -- pushed there -- unless flowing water around it explains it.")
        .defaultValue(true)
        .build()
    );

    public enum Mode {
        Chat,
        Toast,
        Both
    }

    public StashAlert() {
        super(HighwayScanAddon.CATEGORY, "stash-alert", "Searches loaded chunks for storage blocks, chest-carrying entities and chest minecarts.");
    }

    //the stashes Meteor's stash finder has recorded for this world, for the count on the module
    private List<StashChunk> chunks = new ArrayList<>();

    private final Set<ChunkPos> scannedChunks = new HashSet<>();
    private ChunkPos stashFoundPos = null;
    private boolean stashFound = false;

    //chunks the entity-chest check has already alerted for: that count is rebuilt every tick
    private final Set<ChunkPos> alertedEntityChunks = new HashSet<>();

    //chest minecarts already looked at, and the ones already counted in a stack, by entity id
    private final Set<Integer> seenMinecarts = new HashSet<>();
    private final Set<Integer> stackedIds = new HashSet<>();
    private Dimension lastDimension = null;

    @Override
    public void onActivate() {
        load();
        alertedEntityChunks.clear();
        seenMinecarts.clear();
        stackedIds.clear();
        lastDimension = null;
    }

    @EventHandler
    private void onChunkData(ChunkDataEvent event) {
        ChunkPos pos = event.chunk().getPos();

        //entity ids restart in a new dimension
        Dimension dimension = PlayerUtils.getDimension();
        if (dimension != lastDimension) {
            lastDimension = dimension;
            seenMinecarts.clear();
            stackedIds.clear();
        }

        if (stashFound) return;

        double chunkXAbs = Math.abs(pos.x * 16);
        double chunkZAbs = Math.abs(pos.z * 16);
        if (Math.sqrt(chunkXAbs * chunkXAbs + chunkZAbs * chunkZAbs) < minimumDistance.get()) return;

        if (!scannedChunks.add(pos)) return;

        StashChunk chunk = new StashChunk(pos);
        for (BlockEntity blockEntity : event.chunk().getBlockEntities().values()) {
            if (!storageBlocks.get().contains(blockEntity.getType())) continue;

            if (blockEntity instanceof ChestBlockEntity) chunk.chests++;
            else if (blockEntity instanceof BarrelBlockEntity) chunk.barrels++;
            else if (blockEntity instanceof ShulkerBoxBlockEntity) chunk.shulkers++;
            else if (blockEntity instanceof EnderChestBlockEntity) chunk.enderChests++;
            else if (blockEntity instanceof AbstractFurnaceBlockEntity) chunk.furnaces++;
            else if (blockEntity instanceof DispenserBlockEntity) chunk.dispensersDroppers++;
            else if (blockEntity instanceof HopperBlockEntity) chunk.hoppers++;
        }

        boolean chunkHasStash = chunk.chests >= minimumStorageCountChests.get()
            || chunk.barrels >= minimumStorageCountBarrels.get()
            || chunk.enderChests + chunk.furnaces + chunk.dispensersDroppers + chunk.hoppers >= minimumStorageCountOther.get();

        if (!chunkHasStash) return;

        if (inMansion(event.chunk())) {
            HighwayScanAddon.LOG.info("StashAlert: storage at {} is in a mansion -- passed over", pos);
            return;
        }

        stashFoundPos = pos;
        stashFound = true;
    }

    /** Whether every one of mansionBlocks is somewhere in the chunk; never with the list empty. Only asked of a chunk with a stash's worth of storage. */
    private boolean inMansion(WorldChunk chunk) {
        Set<Block> left = new HashSet<>(mansionBlocks.get());
        if (left.isEmpty()) return false;

        for (ChunkSection section : chunk.getSectionArray()) {
            if (section.isEmpty()) continue;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (left.remove(section.getBlockState(x, y, z).getBlock()) && left.isEmpty()) return true;
                    }
                }
            }
        }
        return false;
    }

    //--- block updates of the alert blocks ----------------------------------------------------------------------

    @EventHandler
    private void onReadPacket(PacketEvent.Receive event) {
        if (mc.world == null || alertBlocks.get().isEmpty()) return;

        if (event.packet instanceof ChunkDeltaUpdateS2CPacket packet) {
            packet.visitUpdates((pos, state) -> blockUpdate(pos, state.getBlock()));
        } else if (event.packet instanceof BlockUpdateS2CPacket packet) {
            blockUpdate(packet.getPos(), packet.getState().getBlock());
        }
    }

    private void blockUpdate(BlockPos pos, Block block) {
        if (!alertBlocks.get().contains(block)) return;
        Modules.get().get(ChunkDataManager.class).putUnfinishedChunk(new ChunkPos(pos), 1);
        chat.important("[StashAlert] block update received: " + block.getName().getString() + " at " + pos.toShortString());
    }

    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null) return;

        if (stashFound) {
            stashFound = false;
            if (stashFoundPos != null) {
                ChunkPos at = stashFoundPos;
                stashFoundPos = null;
                alertStash("storage at " + at);
            }
        }

        Map<ChunkPos, Integer> entityChestsPerChunk = new HashMap<>();

        for (Entity entity : mc.world.getEntities()) {
            EntityType<?> type = entity.getType();

            if (entityChestEntities.get().contains(type)) {
                ChunkPos pos = entity.getChunkPos();
                int n = entityChestsPerChunk.merge(pos, 1, Integer::sum);
                if (n >= minimumStorageCountEntityChests.get() && alertedEntityChunks.add(pos)) alertStash(n + " chest-carrying entities at " + pos);
            }

            if (type == EntityType.CHEST_MINECART && seenMinecarts.add(entity.getId())) checkMinecart(entity);
        }
    }

    /** A chest minecart seen for the first time. */
    private void checkMinecart(Entity entity) {
        ChunkPos chunk = entity.getChunkPos();
        BlockPos block = entity.getBlockPos();

        if (PlayerUtils.getDimension() == Dimension.Nether) react(minecartInNether.get(), "Chest minecart in the nether", chunk);

        //off the middle of its block: pushed there, unless flowing water did it
        double offsetX = entity.getX() % 1;
        double offsetZ = entity.getZ() % 1;
        if (Math.abs(offsetX) != 0.5 || Math.abs(offsetZ) != 0.5) {
            boolean inWater = mc.world.getBlockState(block).getFluidState().getFluid() == Fluids.FLOWING_WATER;
            for (Direction dir : SEARCH_DIRS) {
                if (mc.world.getBlockState(block.offset(dir)).getFluidState().getFluid() == Fluids.FLOWING_WATER) inWater = true;
            }

            if (!inWater) {
                chat.important("[StashAlert] suspicious minecart: shifted off its block at " + block.toShortString());
                Modules.get().get(ChunkDataManager.class).addMark(ChunkDataManager.Mark.ShiftedMinecart, chunk);
                if (pingSusMinecarts.get()) toast(Items.MINECART, "Minecart: SHIFT");
            }
        }

        //the chest minecarts within a block of this one, it included; a stack is alerted once, by
        //whichever of its minecarts is seen first
        if (stackedIds.contains(entity.getId())) return;

        List<Entity> stack = new ArrayList<>();
        for (Entity other : mc.world.getEntities()) {
            if (other.getType() == EntityType.CHEST_MINECART && other.squaredDistanceTo(entity) <= STACK_RADIUS * STACK_RADIUS) stack.add(other);
        }

        if (stack.size() >= STACK_MINIMUM) {
            for (Entity member : stack) stackedIds.add(member.getId());
            chat.important("[StashAlert] suspicious stacked minecarts: " + stack.size() + " at " + block.toShortString());
            Modules.get().get(ChunkDataManager.class).putMark(ChunkDataManager.Mark.StackedMinecarts, chunk, stack.size());
            react(stackedMinecarts.get(), "Stacked minecarts found", chunk);
        }
    }

    private void react(Alert reaction, String status, ChunkPos where) {
        switch (reaction) {
            case Ping -> {
                chat.important("[StashAlert] " + status + " at " + where);
                Reactions.chime();
            }
            case LogOff -> {
                chat.important("[StashAlert] LOGOUT: " + status + " at " + where);
                Reactions.logOff(null, "StashAlert", status);
            }
            default -> {
            }
        }
    }

    private void alertStash(String what) {
        if (sendNotifications.get()) {
            switch (notificationMode.get()) {
                case Chat -> info("Found stash.");
                case Toast -> toast(Items.CHEST, "Found Stash!");
                case Both -> {
                    info("Found stash.");
                    toast(Items.CHEST, "Found Stash!");
                }
            }
        }

        //logging off does not depend on the notifications
        if (logOnStash.get()) {
            chat.important("[StashAlert] LOGOUT: " + what);
            Reactions.logOff(null, "StashAlert", "Storage found");
        }
    }

    private void toast(Item icon, String text) {
        mc.getToastManager().add(new MeteorToast.Builder(title).text(text).icon(icon).build());
    }

    private void load() {
        File file = new File(new File(new File(MeteorClient.FOLDER, "stashes"), Utils.getFileWorldName()), "stashes.json");
        if (!file.exists()) return;

        try (FileReader reader = new FileReader(file)) {
            List<StashChunk> loaded = new Gson().fromJson(reader, new TypeToken<List<StashChunk>>() {}.getType());
            chunks = loaded != null ? loaded : new ArrayList<>();
        } catch (Exception e) {
            if (chunks == null) chunks = new ArrayList<>();
        }
    }

    @Override
    public String getInfoString() {
        return String.valueOf(chunks.size());
    }

    public static class StashChunk {
        public ChunkPos chunkPos;
        public int chests, barrels, shulkers, enderChests, furnaces, dispensersDroppers, hoppers;

        public StashChunk(ChunkPos chunkPos) {
            this.chunkPos = chunkPos;
        }
    }
}
