package com.highwayscan.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.modules.HighwayScan;
import com.highwayscan.modules.RemoteFoundation;
import meteordevelopment.meteorclient.utils.network.MeteorExecutor;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.SignBlockEntity;
import net.minecraft.block.entity.SignText;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.WorldChunk;

import java.net.http.HttpResponse;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The signs in each chunk, sent to the website as the chunk arrives (/postSigns). The server makes
 * a chunk's signs into one waypoint in its "Signs" group, or adds them to a signs waypoint close by.
 *
 * Two signs generate with the world and no others: the pair of arrows in an igloo's basement and
 * the blank one in a taiga village's small house. Both are left out -- the blank one along with
 * every other sign nobody has written on -- so what is left was put up by a player, and a chunk
 * with nothing left isn't sent at all. Hanging signs are signs too. The text is there as soon as
 * the chunk is: the chunk packet carries it.
 *
 * Each chunk is sent once a session. The server keeps its own record of every chunk it has had
 * signs for and never makes a second waypoint for one, whichever account comes by, so this only
 * saves asking it again.
 */
public final class SignWaypoints {
    //The sign in an igloo's basement: an arrow left over an arrow right, and nothing on the back.
    //Nothing else is filtered, arrows or not -- a player who writes these two lines and nothing
    //else is a false positive worth having.
    private static final String IGLOO_ARROWS = "<----\n---->";

    private final RemoteFoundation remote;

    //chunks sent this session, or on their way, as "dim x z"
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    public SignWaypoints(RemoteFoundation remote) {
        this.remote = remote;
    }

    /** Called for every chunk that arrives while the remote foundation is on, has a server and upload-signs is on. */
    public void onChunkLoaded(WorldChunk chunk) {
        //the login queue's world isn't the account's, and neither are its signs
        if (HighwayScan.inEndLoginLimbo()) return;

        JsonArray signs = new JsonArray();

        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
            if (!(blockEntity instanceof SignBlockEntity sign)) continue;

            String text = text(sign);
            if (text.isEmpty() || text.equals(IGLOO_ARROWS)) continue;

            BlockPos pos = sign.getPos();
            JsonObject entry = new JsonObject();
            entry.addProperty("x", pos.getX());
            entry.addProperty("y", pos.getY());
            entry.addProperty("z", pos.getZ());
            entry.addProperty("text", text);
            signs.add(entry);
        }

        if (signs.isEmpty()) return;

        String dim = PlayerUtils.getDimension().toString();
        ChunkPos chunkPos = chunk.getPos();
        String key = dim + " " + chunkPos.x + " " + chunkPos.z;
        if (!reported.add(key)) return;

        //built with Gson: sign text is whatever a player typed, quotes and backslashes included
        JsonObject body = RemoteFoundation.body();
        body.addProperty("dim", dim);
        body.addProperty("chunkX", chunkPos.x);
        body.addProperty("chunkZ", chunkPos.z);
        body.add("signs", signs);

        String json = body.toString();
        int count = signs.size();

        MeteorExecutor.execute(() -> {
            try {
                HttpResponse<String> response = remote.client().send(remote.jsonPost("/postSigns", json).build(), HttpResponse.BodyHandlers.ofString());

                //the server had trouble: asked again the next time the chunk loads. A 4xx is about
                //the request itself, and asking again would get the same answer.
                if (response.statusCode() >= 500) reported.remove(key);

                HighwayScanAddon.LOG.debug("SignWaypoints: {} sign(s) in {} chunk {},{} -- server answered {} {}",
                    count, dim, chunkPos.x, chunkPos.z, response.statusCode(), response.body());
            } catch (Exception e) {
                reported.remove(key);
                HighwayScanAddon.LOG.debug("SignWaypoints: /postSigns failed: {}", e.toString());
            }
        });
    }

    //both sides of the sign, one line of text per line of sign, the empty ones left out
    private static String text(SignBlockEntity sign) {
        String front = text(sign.getFrontText());
        String back = text(sign.getBackText());

        if (back.isEmpty()) return front;
        if (front.isEmpty()) return back;
        return front + "\n---\n" + back;
    }

    private static String text(SignText side) {
        StringJoiner lines = new StringJoiner("\n");
        for (Text line : side.getMessages(false)) {
            String string = line.getString().trim();
            if (!string.isEmpty()) lines.add(string);
        }
        return lines.toString();
    }
}
