package com.highwayscan.modules;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.ChunkDataRegion;
import com.highwayscan.data.ChunkPosSerializable;
import com.highwayscan.data.RegionPos;
import com.highwayscan.pathing.Pathing;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.Settings;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.Vec3i;
import net.minecraft.world.chunk.WorldChunk;

import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

/**
 * Writes the black-box dump: everything that went into the account's situation at one moment, as
 * one gzipped JSON file in the instance's debug folder.
 *
 * The sections, each guarded on its own so one that fails leaves the rest intact:
 *  - player: position, motion, health, inventory, armour, offhand, effects.
 *  - modules: every addon module and every active Meteor module, with its settings as strings.
 *  - state: the addon modules' own fields, read by reflection -- the goal in hand, the status, the
 *    counters and stamps, everything the decisions are made from and nothing that is a setting.
 *  - baritone: which process has control, its goal and path (through {@link Pathing}).
 *  - chunkData: what the chunk data holds for the chunks around the account, every region map.
 *  - entities: everything in the loaded world near the account.
 *  - blocks: the blocks around the account, radius chunks either way and y-range up and down,
 *    palette-indexed and run-length encoded chunk by chunk, with the block entities.
 *  - trace: the recent decision trace, as {@link BlackBoxTrace} holds it.
 *
 * It runs on the render thread, since the world may only be read there, and takes a fraction of a
 * second for the default seven by seven chunks. It is only written when something has already
 * happened, so that is cheap enough.
 */
final class BlackBoxDump {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private static final int MAX_STRING = 300;
    private static final int MAX_ITEMS = 25;
    private static final int MAX_ENTITIES = 600;

    private BlackBoxDump() {
    }

    /**
     * Writes the dump and returns its path, or null when the file could not be written. extra is
     * anything the caller wants kept with it (the test that failed, the logoff's reason).
     */
    static Path write(BlackBox box, String reason, String summary, JsonObject extra) {
        MinecraftClient mc = MinecraftClient.getInstance();
        LocalDateTime now = LocalDateTime.now();

        JsonObject root = new JsonObject();
        root.addProperty("version", 1);
        root.addProperty("time", now.toString());
        root.addProperty("epochMs", System.currentTimeMillis());
        root.addProperty("reason", reason);
        root.addProperty("summary", summary);
        if (extra != null) root.add("extra", extra);

        root.addProperty("instance", mc.runDirectory.getAbsolutePath());
        root.addProperty("latestLog", new File(mc.runDirectory, "logs/latest.log").getAbsolutePath());

        ServerInfo server = mc.getCurrentServerEntry();
        root.addProperty("server", server == null ? null : server.address);
        root.addProperty("username", mc.getSession().getUsername());
        root.addProperty("inWorld", mc.world != null && mc.player != null);

        int radius = box.dumpRadiusChunks();
        int yRange = box.dumpYRange();

        section(root, "player", () -> player(mc));
        section(root, "modules", BlackBoxDump::modules);
        section(root, "state", BlackBoxDump::states);
        section(root, "baritone", Pathing::state);
        section(root, "chunkData", () -> chunkData(mc, box.chunkDataRadiusChunks()));
        section(root, "entities", () -> entities(mc, radius));
        section(root, "blocks", () -> blocks(mc, radius, yRange));
        section(root, "trace", () -> traceLines(box));

        Path file = box.debugDir().resolve("stuck-" + FILE_TIME.format(now) + ".json.gz");

        try {
            Files.createDirectories(file.getParent());

            try (Writer w = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8)) {
                GSON.toJson(root, w);
            }
        } catch (IOException e) {
            HighwayScanAddon.LOG.error("BlackBox: dump could not be written to {}", file, e);
            return null;
        }

        return file;
    }

    private interface Section {
        JsonElement build() throws Exception;
    }

    private static void section(JsonObject root, String name, Section section) {
        try {
            root.add(name, section.build());
        } catch (Throwable t) {
            HighwayScanAddon.LOG.warn("BlackBox: dump section {} failed", name, t);
            root.addProperty(name + "Error", t.toString());
        }
    }

    //--- player ---------------------------------------------------------------------------------------

    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    private static JsonElement player(MinecraftClient mc) {
        JsonObject o = new JsonObject();
        ClientPlayerEntity p = mc.player;

        if (p == null || mc.world == null) {
            o.addProperty("present", false);
            return o;
        }

        o.addProperty("present", true);
        o.addProperty("dimension", PlayerUtils.getDimension().name());
        o.add("pos", vec(p.getX(), p.getY(), p.getZ()));
        o.add("blockPos", vec(p.getBlockPos()));
        o.add("chunk", chunk(p.getChunkPos()));
        o.addProperty("yaw", round(p.getYaw()));
        o.addProperty("pitch", round(p.getPitch()));
        o.add("velocity", vec(p.getVelocity()));
        o.addProperty("onGround", p.isOnGround());
        o.addProperty("gliding", p.isGliding());
        o.addProperty("inLava", p.isInLava());
        o.addProperty("touchingWater", p.isTouchingWater());
        o.addProperty("submerged", p.isSubmergedInWater());
        o.addProperty("sneaking", p.isSneaking());
        o.addProperty("sprinting", p.isSprinting());
        o.addProperty("alive", p.isAlive());
        o.addProperty("health", round(p.getHealth()));
        o.addProperty("absorption", round(p.getAbsorptionAmount()));
        o.addProperty("food", p.getHungerManager().getFoodLevel());
        o.addProperty("saturation", round(p.getHungerManager().getSaturationLevel()));
        o.addProperty("air", p.getAir());
        o.addProperty("fireTicks", p.getFireTicks());
        o.addProperty("vehicle", p.getVehicle() == null ? null : typeId(p.getVehicle()));
        o.addProperty("gameMode", mc.interactionManager == null ? null : String.valueOf(mc.interactionManager.getCurrentGameMode()));
        o.addProperty("selectedSlot", p.getInventory().getSelectedSlot());

        JsonArray main = new JsonArray();
        List<ItemStack> stacks = p.getInventory().getMainStacks();
        for (int i = 0; i < stacks.size(); i++) {
            JsonObject s = stack(stacks.get(i));
            if (s == null) continue;
            s.addProperty("slot", i);
            main.add(s);
        }
        o.add("inventory", main);

        JsonArray armor = new JsonArray();
        for (EquipmentSlot slot : ARMOR) {
            JsonObject s = stack(p.getEquippedStack(slot));
            if (s == null) continue;
            s.addProperty("slot", slot.getName());
            armor.add(s);
        }
        o.add("armor", armor);

        JsonArray offhand = new JsonArray();
        JsonObject off = stack(p.getOffHandStack());
        if (off != null) offhand.add(off);
        o.add("offhand", offhand);

        JsonArray effects = new JsonArray();
        for (StatusEffectInstance e : p.getStatusEffects()) {
            JsonObject s = new JsonObject();
            s.addProperty("effect", e.getTranslationKey());
            s.addProperty("amplifier", e.getAmplifier());
            s.addProperty("duration", e.getDuration());
            effects.add(s);
        }
        o.add("effects", effects);

        return o;
    }

    private static JsonObject stack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;

        JsonObject s = new JsonObject();
        s.addProperty("item", Registries.ITEM.getId(stack.getItem()).toString());
        s.addProperty("count", stack.getCount());

        if (stack.isDamageable()) {
            s.addProperty("damage", stack.getDamage());
            s.addProperty("maxDamage", stack.getMaxDamage());
        }

        return s;
    }

    //--- modules and their state ----------------------------------------------------------------------

    private static JsonElement modules() {
        JsonObject o = new JsonObject();

        for (Module module : Modules.get().getAll()) {
            boolean ours = module.category == HighwayScanAddon.CATEGORY;
            if (!ours && !module.isActive()) continue;

            JsonObject m = new JsonObject();
            m.addProperty("active", module.isActive());
            m.addProperty("addon", ours);
            m.add("settings", settings(module.settings));
            o.add(module.name, m);
        }

        return o;
    }

    private static JsonObject settings(Settings settings) {
        JsonObject groups = new JsonObject();

        for (SettingGroup group : settings) {
            JsonObject g = new JsonObject();

            for (Setting<?> setting : group) {
                Object v;
                try {
                    v = setting.get();
                } catch (Throwable t) {
                    v = "<" + t + ">";
                }
                g.addProperty(setting.name, truncate(String.valueOf(v)));
            }

            groups.add(group.name, g);
        }

        return groups;
    }

    private static JsonElement states() {
        JsonObject o = new JsonObject();

        for (Module module : Modules.get().getGroup(HighwayScanAddon.CATEGORY)) {
            o.add(module.name, reflectState(module));
        }

        return o;
    }

    /**
     * The object's own fields -- declared on its class and the classes between it and Module -- as
     * JSON, leaving out settings, references to other modules and the client, which are covered
     * elsewhere or not state at all.
     */
    private static JsonObject reflectState(Object target) {
        JsonObject o = new JsonObject();
        Class<?> cls = target.getClass();

        while (cls != null && cls != Object.class && cls != Module.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) continue;

                Class<?> t = f.getType();
                if (Setting.class.isAssignableFrom(t) || SettingGroup.class.isAssignableFrom(t) || Settings.class.isAssignableFrom(t)) continue;
                if (Module.class.isAssignableFrom(t) || MinecraftClient.class.isAssignableFrom(t)) continue;

                try {
                    f.setAccessible(true);
                    o.add(f.getName(), value(f.get(target), 0));
                } catch (Throwable e) {
                    o.addProperty(f.getName(), "<" + e.getClass().getSimpleName() + ">");
                }
            }

            cls = cls.getSuperclass();
        }

        return o;
    }

    /** A field value as JSON: scalars as themselves, positions as arrays, containers summarised. */
    private static JsonElement value(Object v, int depth) {
        if (v == null) return JsonNull.INSTANCE;

        if (v instanceof Boolean b) return new JsonPrimitive(b);
        if (v instanceof Number n) {
            if (n instanceof Double || n instanceof Float) {
                double d = n.doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) return new JsonPrimitive(String.valueOf(d));
            }
            return new JsonPrimitive(n);
        }
        if (v instanceof String s) return new JsonPrimitive(truncate(s));
        if (v instanceof Character c) return new JsonPrimitive(String.valueOf(c));
        if (v instanceof Enum<?> e) return new JsonPrimitive(e.name());

        if (v instanceof ChunkPos cp) return chunk(cp);
        if (v instanceof Vec3i vi) return vec(vi);
        if (v instanceof Vec3d vd) return vec(vd);
        if (v instanceof ChunkPosSerializable cps) return chunk(new ChunkPos(cps.x, cps.z));

        if (v instanceof AtomicReference<?> ar) return value(ar.get(), depth);
        if (v instanceof AtomicInteger ai) return new JsonPrimitive(ai.get());
        if (v instanceof AtomicLong al) return new JsonPrimitive(al.get());
        if (v instanceof AtomicBoolean ab) return new JsonPrimitive(ab.get());
        if (v instanceof Optional<?> op) return op.isPresent() ? value(op.get(), depth) : JsonNull.INSTANCE;

        if (v instanceof Module m) return new JsonPrimitive("module " + m.name);

        if (depth > 1) return new JsonPrimitive(truncate(String.valueOf(v)));

        if (v instanceof Map<?, ?> map) {
            JsonObject o = new JsonObject();
            o.addProperty("size", map.size());
            JsonObject entries = new JsonObject();
            int i = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (i++ >= MAX_ITEMS) break;
                entries.add(truncate(String.valueOf(e.getKey())), value(e.getValue(), depth + 1));
            }
            o.add("entries", entries);
            return o;
        }

        if (v instanceof Collection<?> col) {
            JsonObject o = new JsonObject();
            o.addProperty("size", col.size());
            JsonArray items = new JsonArray();
            int i = 0;
            for (Object e : col) {
                if (i++ >= MAX_ITEMS) break;
                items.add(value(e, depth + 1));
            }
            o.add("items", items);
            return o;
        }

        if (v.getClass().isArray()) {
            JsonObject o = new JsonObject();
            int n = java.lang.reflect.Array.getLength(v);
            o.addProperty("size", n);
            JsonArray items = new JsonArray();
            for (int i = 0; i < Math.min(n, MAX_ITEMS); i++) items.add(value(java.lang.reflect.Array.get(v, i), depth + 1));
            o.add("items", items);
            return o;
        }

        return new JsonPrimitive(truncate(String.valueOf(v)));
    }

    //--- the addon's own picture of the chunks around --------------------------------------------------

    /** Every region map's value for each chunk around, from the regions already in memory: none is loaded for it. */
    private static JsonElement chunkData(MinecraftClient mc, int radius) {
        JsonObject o = new JsonObject();
        if (mc.player == null || mc.world == null) return o;

        ChunkDataManager chunkData = Modules.get().get(ChunkDataManager.class);
        if (chunkData == null) return o;

        ChunkPos remote = RemoteFoundation.get().remoteGoal();
        o.add("remoteGoal", remote == null ? JsonNull.INSTANCE : chunk(remote));

        List<Field> mapFields = new ArrayList<>();
        for (Field f : ChunkDataRegion.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (!ConcurrentHashMap.class.isAssignableFrom(f.getType())) continue;
            f.setAccessible(true);
            mapFields.add(f);
        }

        var regions = chunkData.getDimensionRegionList(PlayerUtils.getDimension());
        ChunkPos center = mc.player.getChunkPos();
        JsonObject chunks = new JsonObject();

        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                ChunkPos cp = new ChunkPos(center.x + dx, center.z + dz);
                ChunkDataRegion region = regions.get(new RegionPos(cp));
                if (region == null) continue;

                ChunkPosSerializable key = new ChunkPosSerializable(cp.x, cp.z);
                JsonObject data = new JsonObject();

                for (Field f : mapFields) {
                    try {
                        Map<?, ?> map = (Map<?, ?>) f.get(region);
                        if (map == null) continue;
                        Object v = map.get(key);
                        if (v != null) data.add(f.getName(), value(v, 1));
                    } catch (Throwable ignored) {
                    }
                }

                if (!data.isEmpty()) chunks.add(cp.x + "," + cp.z, data);
            }
        }

        o.add("chunks", chunks);
        return o;
    }

    //--- entities -------------------------------------------------------------------------------------

    private static JsonElement entities(MinecraftClient mc, int radius) {
        JsonArray arr = new JsonArray();
        if (mc.player == null || mc.world == null) return arr;

        double reach = (radius + 1) * 16.0;
        int n = 0;

        for (Entity e : mc.world.getEntities()) {
            if (Math.abs(e.getX() - mc.player.getX()) > reach || Math.abs(e.getZ() - mc.player.getZ()) > reach) continue;
            if (n++ >= MAX_ENTITIES) break;

            JsonObject o = new JsonObject();
            o.addProperty("type", typeId(e));
            o.addProperty("name", e.getName().getString());
            if (e.hasCustomName() && e.getCustomName() != null) o.addProperty("customName", e.getCustomName().getString());
            o.add("pos", vec(e.getX(), e.getY(), e.getZ()));
            o.addProperty("self", e == mc.player);

            if (e instanceof PlayerEntity) o.addProperty("player", true);
            if (e instanceof LivingEntity le) o.addProperty("health", round(le.getHealth()));
            if (e instanceof ItemEntity ie) {
                JsonObject s = stack(ie.getStack());
                if (s != null) o.add("item", s);
            }
            if (e.hasVehicle() && e.getVehicle() != null) o.addProperty("vehicle", typeId(e.getVehicle()));
            if (!e.getPassengerList().isEmpty()) o.addProperty("passengers", e.getPassengerList().size());

            arr.add(o);
        }

        return arr;
    }

    //--- blocks ---------------------------------------------------------------------------------------

    private static JsonElement blocks(MinecraftClient mc, int radius, int yRange) {
        JsonObject o = new JsonObject();
        if (mc.player == null || mc.world == null) return o;

        ChunkPos center = mc.player.getChunkPos();
        int py = mc.player.getBlockY();
        int minY = Math.max(mc.world.getBottomY(), py - yRange);
        int maxY = Math.min(mc.world.getTopYInclusive(), py + yRange);

        o.addProperty("radiusChunks", radius);
        o.add("centerChunk", chunk(center));
        o.addProperty("minY", minY);
        o.addProperty("maxY", maxY);
        o.addProperty("order", "per chunk: for y in minY..maxY, for z in 0..15, for x in 0..15 (block = chunk*16 + x/z); rle token = paletteIndex or paletteIndex*runLength, space separated");

        Map<BlockState, Integer> paletteIndex = new HashMap<>();
        JsonArray palette = new JsonArray();
        JsonArray chunks = new JsonArray();
        BlockPos.Mutable m = new BlockPos.Mutable();

        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int cx = center.x + dx;
                int cz = center.z + dz;

                JsonObject c = new JsonObject();
                c.addProperty("cx", cx);
                c.addProperty("cz", cz);

                if (!mc.world.getChunkManager().isChunkLoaded(cx, cz)) {
                    c.addProperty("loaded", false);
                    chunks.add(c);
                    continue;
                }

                WorldChunk chunk = mc.world.getChunk(cx, cz);
                c.addProperty("loaded", true);

                StringBuilder rle = new StringBuilder();
                int runIndex = -1;
                int runLength = 0;

                for (int y = minY; y <= maxY; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState state = chunk.getBlockState(m.set(cx * 16 + x, y, cz * 16 + z));
                            Integer idx = paletteIndex.get(state);

                            if (idx == null) {
                                idx = palette.size();
                                paletteIndex.put(state, idx);
                                palette.add(state.toString());
                            }

                            if (idx == runIndex) {
                                runLength++;
                            } else {
                                appendRun(rle, runIndex, runLength);
                                runIndex = idx;
                                runLength = 1;
                            }
                        }
                    }
                }

                appendRun(rle, runIndex, runLength);
                c.addProperty("rle", rle.toString());

                JsonArray blockEntities = new JsonArray();
                for (Map.Entry<BlockPos, BlockEntity> e : chunk.getBlockEntities().entrySet()) {
                    BlockPos pos = e.getKey();
                    if (pos.getY() < minY || pos.getY() > maxY) continue;

                    JsonObject be = new JsonObject();
                    be.addProperty("type", String.valueOf(Registries.BLOCK_ENTITY_TYPE.getId(e.getValue().getType())));
                    be.add("pos", vec(pos));
                    blockEntities.add(be);
                }
                c.add("blockEntities", blockEntities);

                chunks.add(c);
            }
        }

        o.add("palette", palette);
        o.add("chunks", chunks);
        return o;
    }

    private static void appendRun(StringBuilder sb, int index, int length) {
        if (length <= 0) return;
        if (!sb.isEmpty()) sb.append(' ');
        sb.append(index);
        if (length > 1) sb.append('*').append(length);
    }

    //--- trace ----------------------------------------------------------------------------------------

    private static JsonElement traceLines(BlackBox box) {
        JsonArray arr = new JsonArray();
        for (String line : box.traceRecent(BlackBoxTrace.RING_LINES)) arr.add(line);
        return arr;
    }

    //--- odds and ends --------------------------------------------------------------------------------

    static String typeId(Entity e) {
        return String.valueOf(Registries.ENTITY_TYPE.getId(e.getType()));
    }

    static JsonArray vec(double x, double y, double z) {
        JsonArray a = new JsonArray();
        a.add(round(x));
        a.add(round(y));
        a.add(round(z));
        return a;
    }

    static JsonArray vec(Vec3d v) {
        return vec(v.x, v.y, v.z);
    }

    static JsonArray vec(Vec3i v) {
        JsonArray a = new JsonArray();
        a.add(v.getX());
        a.add(v.getY());
        a.add(v.getZ());
        return a;
    }

    static JsonArray chunk(ChunkPos cp) {
        JsonArray a = new JsonArray();
        a.add(cp.x);
        a.add(cp.z);
        return a;
    }

    static double round(double d) {
        return Math.round(d * 100.0) / 100.0;
    }

    static String truncate(String s) {
        if (s == null) return null;
        return s.length() <= MAX_STRING ? s : s.substring(0, MAX_STRING) + "...(" + s.length() + ")";
    }
}
