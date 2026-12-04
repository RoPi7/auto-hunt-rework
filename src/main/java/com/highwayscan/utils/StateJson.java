package com.highwayscan.utils;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * What the modules' saved states are written and read with. A null is left out when writing, and
 * whatever is missing or not what it should be reads as null or the given default: a state file
 * from another version, or one somebody edited, loses that value and nothing else.
 */
public final class StateJson {
    private StateJson() {
    }

    public static void put(JsonObject o, String key, BlockPos pos) {
        if (pos == null) return;
        o.add(key, numbers(pos.getX(), pos.getY(), pos.getZ()));
    }

    public static void put(JsonObject o, String key, ChunkPos chunk) {
        if (chunk == null) return;
        o.add(key, numbers(chunk.x, chunk.z));
    }

    /** Chunks as one flat array, x and z in turn, at most limit of them. */
    public static void put(JsonObject o, String key, Collection<ChunkPos> chunks, int limit) {
        JsonArray array = new JsonArray();
        for (ChunkPos chunk : chunks) {
            if (array.size() >= limit * 2) break;
            array.add(chunk.x);
            array.add(chunk.z);
        }
        o.add(key, array);
    }

    private static JsonArray numbers(int... values) {
        JsonArray array = new JsonArray();
        for (int value : values) array.add(value);
        return array;
    }

    public static BlockPos blockPos(JsonObject o, String key) {
        int[] v = ints(o, key);
        return v.length == 3 ? new BlockPos(v[0], v[1], v[2]) : null;
    }

    public static ChunkPos chunkPos(JsonObject o, String key) {
        int[] v = ints(o, key);
        return v.length == 2 ? new ChunkPos(v[0], v[1]) : null;
    }

    public static List<ChunkPos> chunks(JsonObject o, String key) {
        int[] v = ints(o, key);
        List<ChunkPos> chunks = new ArrayList<>();
        for (int i = 0; i + 1 < v.length; i += 2) chunks.add(new ChunkPos(v[i], v[i + 1]));
        return chunks;
    }

    private static int[] ints(JsonObject o, String key) {
        if (!(o.get(key) instanceof JsonArray array)) return new int[0];
        try {
            int[] values = new int[array.size()];
            for (int i = 0; i < values.length; i++) values[i] = array.get(i).getAsInt();
            return values;
        } catch (RuntimeException e) {
            return new int[0];
        }
    }

    public static List<String> strings(JsonObject o, String key) {
        List<String> values = new ArrayList<>();
        if (!(o.get(key) instanceof JsonArray array)) return values;
        for (JsonElement e : array) if (e.isJsonPrimitive()) values.add(e.getAsString());
        return values;
    }

    public static JsonArray array(Collection<String> values) {
        JsonArray array = new JsonArray();
        for (String value : values) array.add(value);
        return array;
    }

    public static JsonObject object(JsonObject o, String key) {
        return o.get(key) instanceof JsonObject inner ? inner : null;
    }

    public static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    public static boolean bool(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }

    public static double number(JsonObject o, String key, double otherwise) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsDouble() : otherwise;
    }

    public static int integer(JsonObject o, String key, int otherwise) {
        return (int) number(o, key, otherwise);
    }

    public static <E extends Enum<E>> E constant(JsonObject o, String key, Class<E> type, E otherwise) {
        String name = string(o, key);
        for (E value : type.getEnumConstants()) if (value.name().equals(name)) return value;
        return otherwise;
    }
}
