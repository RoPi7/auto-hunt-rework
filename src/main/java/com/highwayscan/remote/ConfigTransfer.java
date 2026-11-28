package com.highwayscan.remote;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.modules.RemoteFoundation;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.systems.Systems;
import meteordevelopment.meteorclient.utils.network.MeteorExecutor;
import net.minecraft.client.MinecraftClient;

import java.io.File;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The settings transfer: the whole meteor-client folder uploaded to the web map server and
 * downloaded back from it -- the old ConfigDeposit, driven by the remote foundation's buttons and by
 * the website's jobs (/getConfigJob).
 *
 * What travels is everything Meteor keeps in its folder but the accounts: the systems' top-level
 * *.nbt files (modules, hud, macros, friends, config, ...) and the gui, profiles, waypoints and
 * search-area folders. accounts.nbt never leaves the machine and a download never writes it,
 * whatever the bundle holds.
 *
 * A download writes the files over the folder (after copying the current ones to
 * meteor-client-backups/<time> beside it, with backup-before-load) and reloads every system, the way
 * loading a profile does: Meteor switches every module as the downloaded modules.nbt says. That
 * includes the remote foundation's own settings, its server address among them.
 */
public final class ConfigTransfer {
    private static final Set<String> FOLDERS = Set.of("gui", "profiles", "waypoints", "search-area");
    private static final String ACCOUNTS_FILE = "accounts.nbt";
    private static final long MAX_BUNDLE_BYTES = 40L * 1024 * 1024;
    private static final int MAX_BUNDLE_FILES = 4000;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private final RemoteFoundation remote;

    //one upload or download at a time; the buttons and the website's jobs share it
    private final AtomicBoolean busy = new AtomicBoolean(false);

    public ConfigTransfer(RemoteFoundation remote) {
        this.remote = remote;
    }

    public boolean busy() {
        return busy.get();
    }

    //--- the website's jobs -------------------------------------------------------------------------

    /** Asks the server for an upload or download the website queued for this account, and does it. */
    public void pollJob() {
        if (busy.get()) return;

        remote.post("/getConfigJob", RemoteFoundation.body(), answer -> {
            JsonObject message = RemoteFoundation.message(answer);
            if (message == null) return;

            if (message.get("save") instanceof JsonObject save) upload(RemoteRoutine.string(save, "id"), RemoteRoutine.string(save, "name"), "website");
            if (message.get("load") instanceof JsonObject load) download(RemoteRoutine.string(load, "id"), RemoteRoutine.string(load, "name"));
        });
    }

    //--- upload --------------------------------------------------------------------------------------

    /**
     * Writes every system to disk, collects the folder and uploads it as one bundle. id is the
     * website's job id (null from the button), name the name to store under (empty: the server picks
     * the account and the time).
     */
    public void upload(String id, String name, String source) {
        if (!busy.compareAndSet(false, true)) {
            remote.say("a settings upload or download is still running");
            return;
        }

        MinecraftClient.getInstance().execute(() -> {
            //the files hold what the modules hold now, not what they held at the last save
            try {
                Systems.save();
            } catch (Exception e) {
                HighwayScanAddon.LOG.warn("RemoteFoundation: saving the systems before the upload failed", e);
            }

            MeteorExecutor.execute(() -> {
                try {
                    Map<String, byte[]> files = collect();
                    if (files.isEmpty()) throw new IOException("nothing to upload in " + MeteorClient.FOLDER);

                    JsonObject body = RemoteFoundation.body();
                    if (id != null && !id.isEmpty()) body.addProperty("id", id);
                    body.addProperty("name", name == null ? "" : name);
                    body.addProperty("source", source);

                    JsonObject encoded = new JsonObject();
                    for (Map.Entry<String, byte[]> entry : files.entrySet()) encoded.addProperty(entry.getKey(), Base64.getEncoder().encodeToString(entry.getValue()));
                    body.add("files", encoded);

                    HttpResponse<String> response = remote.client().send(
                        remote.jsonPost("/uploadConfig", body.toString()).timeout(remote.uploadTimeout()).build(),
                        HttpResponse.BodyHandlers.ofString());

                    long bytes = files.values().stream().mapToLong(b -> b.length).sum();
                    if (response.statusCode() == 200) {
                        remote.say("settings uploaded: " + files.size() + " files, " + (bytes / 1024) + " KB" + (name == null || name.isEmpty() ? "" : " as '" + name + "'"));
                        HighwayScanAddon.LOG.info("RemoteFoundation: uploaded {} files ({} bytes) as '{}' for the {}", files.size(), bytes, name, source);
                    } else {
                        fail("save", id, name, "the server answered " + response.statusCode() + ": " + response.body());
                    }
                } catch (Exception e) {
                    fail("save", id, name, e.toString());
                } finally {
                    busy.set(false);
                }
            });
        });
    }

    /** Every file of the folder that belongs in a bundle, keyed by its path relative to the folder. */
    private static Map<String, byte[]> collect() throws IOException {
        File folder = MeteorClient.FOLDER;
        Map<String, byte[]> files = new LinkedHashMap<>();

        File[] top = folder.listFiles();
        if (top == null) return files;

        List<File> queue = new ArrayList<>();
        for (File f : top) {
            String n = f.getName();
            if (n.startsWith(".")) continue;
            if (f.isFile() && topLevelFile(n)) queue.add(f);
            else if (f.isDirectory() && FOLDERS.contains(n)) collectInto(f, queue);
        }

        long total = 0;
        for (File f : queue) {
            if (files.size() >= MAX_BUNDLE_FILES) throw new IOException("more than " + MAX_BUNDLE_FILES + " files in the folder");
            byte[] data = Files.readAllBytes(f.toPath());
            total += data.length;
            if (total > MAX_BUNDLE_BYTES) throw new IOException("the folder is over " + (MAX_BUNDLE_BYTES / 1024 / 1024) + " MB");
            files.put(folder.toPath().relativize(f.toPath()).toString().replace(File.separatorChar, '/'), data);
        }

        return files;
    }

    private static void collectInto(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.getName().startsWith(".")) continue;
            if (c.isDirectory()) collectInto(c, out);
            else if (c.isFile()) out.add(c);
        }
    }

    //a system's file at the top of the folder: *.nbt, never the accounts, never a .bak/.backup copy
    private static boolean topLevelFile(String name) {
        if (name.equals(ACCOUNTS_FILE) || !name.endsWith(".nbt")) return false;
        return !name.contains(".bak") && !name.contains(".backup");
    }

    //--- download ------------------------------------------------------------------------------------

    /**
     * Fetches a stored config -- by id when the website asked, else the newest with name, else the
     * newest of this account -- writes its files over the folder and reloads every system.
     */
    public void download(String id, String name) {
        if (!busy.compareAndSet(false, true)) {
            remote.say("a settings upload or download is still running");
            return;
        }

        MeteorExecutor.execute(() -> {
            boolean handedOver = false;
            try {
                JsonObject request = RemoteFoundation.body();
                if (id != null && !id.isEmpty()) request.addProperty("id", id);
                if (name != null && !name.isEmpty()) request.addProperty("name", name);

                HttpResponse<String> response = remote.client().send(
                    remote.jsonPost("/getConfigBundle", request.toString()).timeout(remote.uploadTimeout()).build(),
                    HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    fail("load", id, name, "the server answered " + response.statusCode() + ": " + response.body());
                    return;
                }

                JsonObject message = RemoteFoundation.message(response.body());
                if (message == null || !(message.get("files") instanceof JsonObject bundle)) {
                    fail("load", id, name, "the server sent no files");
                    return;
                }

                JsonObject config = message.get("config") instanceof JsonObject c ? c : new JsonObject();
                String loadedId = RemoteRoutine.string(config, "id");
                String loadedName = RemoteRoutine.string(config, "name");

                Map<String, byte[]> files = new LinkedHashMap<>();
                int refused = 0;
                for (Map.Entry<String, JsonElement> entry : bundle.entrySet()) {
                    if (!acceptable(entry.getKey()) || !entry.getValue().isJsonPrimitive()) {
                        refused++;
                        continue;
                    }
                    files.put(entry.getKey(), Base64.getDecoder().decode(entry.getValue().getAsString()));
                }
                if (files.isEmpty()) {
                    fail("load", loadedId, loadedName, "nothing usable in the bundle (" + refused + " entries refused)");
                    return;
                }

                File folder = MeteorClient.FOLDER;
                if (remote.backupBeforeLoad.get()) backup(folder);

                Path root = folder.toPath().toAbsolutePath().normalize();
                int written = 0;
                for (Map.Entry<String, byte[]> entry : files.entrySet()) {
                    Path target = root.resolve(entry.getKey()).normalize();
                    if (!target.startsWith(root)) {
                        refused++;
                        continue;
                    }
                    Files.createDirectories(target.getParent());
                    Files.write(target, entry.getValue());
                    written++;
                }

                String what = written + " files written" + (refused > 0 ? ", " + refused + " refused" : "") + ", every system reloaded";
                handedOver = true;
                MinecraftClient.getInstance().execute(() -> {
                    try {
                        Systems.load();
                    } catch (Exception e) {
                        fail("load", loadedId, loadedName, "files written but reloading failed: " + e);
                        return;
                    } finally {
                        busy.set(false);
                    }
                    remote.say("settings '" + loadedName + "' downloaded: " + what);
                    HighwayScanAddon.LOG.info("RemoteFoundation: downloaded '{}' ({}): {}", loadedName, loadedId, what);
                    postResult("load", loadedId, loadedName, true, what);
                });
            } catch (Exception e) {
                fail("load", id, name, e.toString());
            } finally {
                if (!handedOver) busy.set(false);
            }
        });
    }

    /** Whether a path out of a bundle may be written: inside the folder, in the allowed set, never the accounts. */
    private static boolean acceptable(String rel) {
        if (rel == null || rel.isEmpty() || rel.length() > 400) return false;
        if (rel.contains("\\") || rel.indexOf('\0') >= 0) return false;

        String[] segments = rel.split("/");
        for (String s : segments) {
            if (s.isEmpty() || s.equals(".") || s.equals("..") || s.startsWith(".")) return false;
        }

        return segments.length == 1 ? topLevelFile(segments[0]) : FOLDERS.contains(segments[0]);
    }

    /** Copies what a download may overwrite, and the accounts, to meteor-client-backups/<time> beside the folder. */
    private static void backup(File folder) throws IOException {
        File dest = new File(new File(folder.getParentFile(), "meteor-client-backups"), LocalDateTime.now().format(STAMP));

        for (Map.Entry<String, byte[]> entry : collect().entrySet()) {
            Path target = dest.toPath().resolve(entry.getKey());
            Files.createDirectories(target.getParent());
            Files.write(target, entry.getValue());
        }

        File accounts = new File(folder, ACCOUNTS_FILE);
        if (accounts.isFile()) {
            Files.createDirectories(dest.toPath());
            Files.copy(accounts.toPath(), dest.toPath().resolve(ACCOUNTS_FILE), StandardCopyOption.REPLACE_EXISTING);
        }

        HighwayScanAddon.LOG.info("RemoteFoundation: current settings backed up to {}", dest);
    }

    //--- reporting -------------------------------------------------------------------------------------

    private void fail(String action, String id, String name, String reason) {
        remote.say("settings " + (action.equals("save") ? "upload" : "download") + " failed: " + reason);
        HighwayScanAddon.LOG.warn("RemoteFoundation: settings {} failed: {}", action, reason);
        postResult(action, id, name, false, reason);
    }

    //the website's record of the job; "save" and "load" are the old client's words for it
    private void postResult(String action, String id, String name, boolean ok, String message) {
        JsonObject body = RemoteFoundation.body();
        body.addProperty("action", action);
        body.addProperty("id", id == null ? "" : id);
        body.addProperty("name", name == null ? "" : name);
        body.addProperty("ok", ok);
        body.addProperty("message", message == null ? "" : message);
        remote.post("/postConfigResult", body, null);
    }
}
