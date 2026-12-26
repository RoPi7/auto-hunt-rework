package com.highwayscan.modules;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.highwayscan.HighwayScanAddon;
import com.highwayscan.data.TrailGoals;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.remote.ConfigTransfer;
import com.highwayscan.remote.RegionSync;
import com.highwayscan.remote.RemoteRoutine;
import com.highwayscan.remote.SignWaypoints;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.Heading;
import com.highwayscan.utils.PersistentState;
import com.highwayscan.utils.StateJson;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.widgets.WWidget;
import meteordevelopment.meteorclient.gui.widgets.containers.WHorizontalList;
import meteordevelopment.meteorclient.gui.widgets.pressable.WButton;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.game.OpenScreenEvent;
import meteordevelopment.meteorclient.events.world.ChunkDataEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.misc.AutoReconnect;
import meteordevelopment.meteorclient.utils.network.MeteorExecutor;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.multiplayer.ConnectScreen;
import net.minecraft.client.gui.screen.multiplayer.MultiplayerScreen;
import net.minecraft.client.network.ServerAddress;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.network.DisconnectionInfo;
import net.minecraft.network.packet.s2c.common.DisconnectS2CPacket;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The remote foundation: the one place the addon talks to the web map server from, and the one
 * place other modules go to for anything remote.
 *
 * It is the old RemoteManager and RemoteControl in one module:
 *
 *  - where the server is and how a request to it is made (address, timeouts, one shared HTTP client,
 *    {@link #post}, {@link #request}), for every module that sends or fetches anything;
 *  - the player-state heartbeat: position, view, speed and what the hunt is doing, once every
 *    player-state-interval-ms, and once more when the account goes offline;
 *  - the session commands the website queues: connect (to the last server), disconnect, restart
 *    (log off and stop the client for its supervisor to start it again);
 *  - the session upkeep an unattended client needs: AutoReconnect put back on at launch, the client
 *    stopped on an invalid session or a disconnected screen nothing reconnects from, and a
 *    disconnected screen whose reason is a web page cut down so its button can be reached;
 *  - the logoff messages: a module that logs the account off does it through {@link #logOff}, which
 *    records why, tells the website, and is what the heartbeat reports as the account's status
 *    while it is offline;
 *  - the website's goals (the hunt's travel direction turned along the road towards them, a routine
 *    and better-auto-log's coord-log armed for the arrival), its account settings ({@link RemoteRoutine}) and its
 *    clears;
 *  - three buttons: the whole Meteor configuration uploaded to the server or downloaded from it
 *    ({@link ConfigTransfer}, which the website can ask for too), and the website's goal and routine
 *    cleared here and there.
 *
 * The requests and their fields are the old client's, so the old web map server understands them.
 *
 * Switched off, the module sends nothing and runs none of the session upkeep; a logoff through
 * {@link #logOff} still logs off and is still recorded. Switched on with an empty server-address,
 * the session upkeep runs and nothing is sent.
 */
public class RemoteFoundation extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgSession = settings.createGroup("Session");
    private final SettingGroup sgWebsite = settings.createGroup("Website");
    private final SettingGroup sgRegions = settings.createGroup("Regions");
    private final SettingGroup sgTransfer = settings.createGroup("Settings transfer");

    //how near, in blocks, a goal counts as reached however it lies
    private static final double GOAL_REACHED_BLOCKS = 32;

    //how far along a heading the road has to go on for the heading to count as running along it, and
    //how far off the road that point may lie
    private static final double ROAD_PROBE_BLOCKS = 32;
    private static final double ROAD_PROBE_TOLERANCE = 2.5;

    //how often a goal's direction is looked at again while on the road, for a junction passed on the way
    private static final long GOAL_REHEADING_MS = 10_000;

    //how long the account may sit on a disconnected screen nothing reconnects it from before the
    //client is stopped: Meteor's reconnect takes seconds, so a screen that stays is one it is not working on
    private static final long STUCK_SCREEN_MS = 180_000;

    //how long a restart waits after the logoff before the client stops, for the logoff and the
    //status to get where they are going
    private static final long RESTART_STOP_DELAY_MS = 1500;

    //a disconnect reason longer than this, or one that is a web page, is cut down before it is shown
    private static final int MAX_DISCONNECT_REASON_CHARS = 400;
    private static final int DISCONNECT_REASON_KEEP_CHARS = 240;

    //the window the travel speed is measured over: the velocity swings from tick to tick in flight
    private static final long SPEED_WINDOW_MS = 500;

    // General

    public final Setting<String> serverAddress = sgGeneral.add(new StringSetting.Builder()
        .name("server-address")
        .description("host[:port] of the web map server. Plain http unless it starts with https://. Empty: nothing is sent and nothing is polled.")
        .defaultValue("")
        .build()
    );

    public final Setting<Integer> playerStateIntervalMs = sgGeneral.add(new IntSetting.Builder()
        .name("player-state-interval-ms")
        .description("How often, in milliseconds, the position, view, speed and the hunt's state go to the server. Also at the main menu, once, so the website can tell an account that logged off from one whose client fell over.")
        .defaultValue(1000)
        .min(250)
        .sliderRange(250, 30000)
        .build()
    );

    public final Setting<Integer> sessionCommandIntervalMs = sgGeneral.add(new IntSetting.Builder()
        .name("session-command-interval-ms")
        .description("How often, in milliseconds, the website is asked for a connect, disconnect or restart command. Also at the main menu: reconnecting from there is the point.")
        .defaultValue(5000)
        .min(1000)
        .sliderRange(1000, 60000)
        .build()
    );

    public final Setting<Integer> timeoutSeconds = sgGeneral.add(new IntSetting.Builder()
        .name("timeout-seconds")
        .description("How long a poll or a small post may wait for the server's answer before it is given up.")
        .defaultValue(5)
        .min(1)
        .sliderRange(1, 60)
        .build()
    );

    public final Setting<Integer> uploadTimeoutSeconds = sgGeneral.add(new IntSetting.Builder()
        .name("upload-timeout-seconds")
        .description("The same for big uploads: region files, screenshots, configs.")
        .defaultValue(30)
        .min(1)
        .sliderRange(1, 300)
        .build()
    );

    // Session

    public final Setting<Boolean> rearmAutoReconnect = sgSession.add(new BoolSetting.Builder()
        .name("rearm-auto-reconnect")
        .description("Switch Meteor's AutoReconnect on once at launch. Every logoff a module decides on switches it off, and Meteor saves it off; a launch is a new decision to be online.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> stopOnStuckScreen = sgSession.add(new BoolSetting.Builder()
        .name("stop-on-stuck-disconnect-screen")
        .description("Stop the client after three minutes on a disconnected screen that nothing reconnects from and no module logged off to, so whatever supervises it starts it with a fresh login. Closes the game: for unattended clients.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> stopOnInvalidSession = sgSession.add(new BoolSetting.Builder()
        .name("stop-on-invalid-session")
        .description("Stop the client when the server refuses the login as an invalid session: no reconnect fixes a stale session, only a fresh launch does. Closes the game: for unattended clients.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> shortenDisconnectReasons = sgSession.add(new BoolSetting.Builder()
        .name("shorten-disconnect-reasons")
        .description("Cut a disconnect reason that is a web page, or longer than 400 characters, down to its start, so the screen's button stays on screen. The whole reason goes to the game log.")
        .defaultValue(true)
        .build()
    );

    // Website

    public final Setting<Integer> websitePollIntervalMs = sgWebsite.add(new IntSetting.Builder()
        .name("website-poll-interval-ms")
        .description("How often, in milliseconds, the website is asked for a goal, its account settings and a clear. Goals only while in a world: the server hands each one out once.")
        .defaultValue(1000)
        .min(250)
        .sliderRange(250, 30000)
        .build()
    );

    public final Setting<Boolean> acceptGoals = sgWebsite.add(new BoolSetting.Builder()
        .name("accept-goals")
        .description("Take goals from the website: the travel direction turns along the road the account is on, whichever way brings it nearer, and the goal counts as reached once passed. Off, goals are not fetched, and stay on the server.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> acceptSettings = sgWebsite.add(new BoolSetting.Builder()
        .name("accept-settings")
        .description("Apply the settings the website's account menu sends. Off, they are not fetched.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> uploadSigns = sgWebsite.add(new BoolSetting.Builder()
        .name("upload-signs")
        .description("Send the signs with writing on them in every chunk that arrives to the website, which makes them waypoints in its Signs group. Blank signs and the igloo's arrows are left out.")
        .defaultValue(true)
        .build()
    );

    // Regions

    public final Setting<Boolean> uploadRegions = sgRegions.add(new BoolSetting.Builder()
        .name("upload-regions")
        .description("Send every region of chunk data that changes to the server, with a picture of it in the main chunk radar's colours, so the web map shows what the account has seen.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> downloadRegions = sgRegions.add(new BoolSetting.Builder()
        .name("download-regions")
        .description("Fetch the server's copy of the regions around the account -- what every account has sent -- into the chunk data. Chunks the server knows count as seen, so they write no trail goals of their own, and the goals in the server's copy are followed like this account's.")
        .defaultValue(false)
        .build()
    );

    // Settings transfer

    public final Setting<String> uploadName = sgTransfer.add(new StringSetting.Builder()
        .name("upload-name")
        .description("The name the button's upload is stored under on the server. Empty: the account and the time.")
        .defaultValue("")
        .build()
    );

    public final Setting<String> downloadName = sgTransfer.add(new StringSetting.Builder()
        .name("download-name")
        .description("Which stored settings the button's download takes: the newest with this name. Empty: the newest of this account.")
        .defaultValue("")
        .build()
    );

    public final Setting<Boolean> backupBeforeLoad = sgTransfer.add(new BoolSetting.Builder()
        .name("backup-before-download")
        .description("Copy the current files to meteor-client-backups/<time>, beside the meteor-client folder, before a download overwrites them.")
        .defaultValue(true)
        .build()
    );

    private final ChatLog chat = ChatLog.both(this);

    private final ConfigTransfer transfer = new ConfigTransfer(this);

    private final RegionSync regions = new RegionSync(this);

    private final SignWaypoints signs = new SignWaypoints(this);

    /** The chunk data's uploads and downloads, for the data manager and the auto-timer. */
    public RegionSync regions() {
        return regions;
    }

    //one client for the whole addon: a client per request builds a connection pool and a selector
    //thread each time
    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    public RemoteFoundation() {
        super(HighwayScanAddon.CATEGORY, "remote-foundation", "Talks to the web map server: the player-state heartbeat, the website's session commands, and the logoff messages of every module.");

        //the session commands are for the main menu above all, where Meteor would not start a module otherwise
        runInMainMenu = true;
    }

    public static RemoteFoundation get() {
        return Modules.get().get(RemoteFoundation.class);
    }

    //=== the server =================================================================================

    /** Whether the module is on and has a server to talk to. Everything that sends asks this first. */
    public boolean enabled() {
        return isActive() && configured();
    }

    /** Whether a server address is set. Not an identity test against "": a value from the config is a fresh String. */
    public boolean configured() {
        String address = serverAddress.get();
        return address != null && !address.isBlank();
    }

    /** A full URL on the server for a path, with or without its leading slash. Plain http unless the address says https://. */
    public URI url(String path) {
        String address = serverAddress.get() == null ? "" : serverAddress.get().trim();
        String scheme = "http://";

        if (address.startsWith("https://")) {
            scheme = "https://";
            address = address.substring("https://".length());
        } else if (address.startsWith("http://")) {
            address = address.substring("http://".length());
        }
        while (address.endsWith("/")) address = address.substring(0, address.length() - 1);

        if (!path.startsWith("/")) path = "/" + path;
        return URI.create(scheme + address + path);
    }

    public HttpClient client() {
        return CLIENT;
    }

    public Duration timeout() {
        return Duration.ofSeconds(timeoutSeconds.get());
    }

    public Duration uploadTimeout() {
        return Duration.ofSeconds(uploadTimeoutSeconds.get());
    }

    /** A request to a path with the standard timeout set. */
    public HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder().uri(url(path)).timeout(timeout());
    }

    /** A JSON POST to a path with the standard timeout set. */
    public HttpRequest.Builder jsonPost(String path, String json) {
        return request(path)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json));
    }

    /**
     * Posts a JSON body off the calling thread, when the module is on and has a server. The answer
     * goes to onAnswer (on the worker thread) when the server says 200; a failure is logged and
     * otherwise dropped -- the next post or poll tries again. onAnswer may be null.
     */
    public void post(String path, JsonObject body, Consumer<String> onAnswer) {
        post(path, body, onAnswer, null);
    }

    /**
     * {@link #post(String, JsonObject, Consumer)}, skipped while the last post through the same gate
     * is still waiting for its answer: a slow server gets one heartbeat or poll at a time, not a
     * queue of them.
     */
    public void post(String path, JsonObject body, Consumer<String> onAnswer, AtomicBoolean gate) {
        if (!enabled()) return;
        if (gate != null && !gate.compareAndSet(false, true)) return;

        String json = body.toString();
        MeteorExecutor.execute(() -> {
            try {
                HttpResponse<String> response = CLIENT.send(jsonPost(path, json).build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    if (onAnswer != null) onAnswer.accept(response.body());
                } else {
                    HighwayScanAddon.LOG.debug("RemoteFoundation: {} answered {}", path, response.statusCode());
                }
            } catch (Exception e) {
                HighwayScanAddon.LOG.debug("RemoteFoundation: {} failed: {}", path, e.toString());
            } finally {
                if (gate != null) gate.set(false);
            }
        });
    }

    /** A JSON body holding the account's name, which every request to the server carries. */
    public static JsonObject body() {
        JsonObject body = new JsonObject();
        body.addProperty("playerName", MinecraftClient.getInstance().getSession().getUsername());
        return body;
    }

    /** The "message" object of the server's {"status":..., "message":{...}} answer, or null. */
    public static JsonObject message(String answer) {
        try {
            JsonElement root = JsonParser.parseString(answer);
            if (!root.isJsonObject()) return null;
            JsonElement message = root.getAsJsonObject().get("message");
            return message != null && message.isJsonObject() ? message.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Tells the website what the account is up to, as a one-line status under its name. */
    public void postStatus(String status) {
        JsonObject body = body();
        body.addProperty("status", status == null ? "" : status);
        post("/postStatus", body, null);
    }

    //=== logging off ===================================================================================

    //why the account went offline, as the module that took it off put it; null while online or
    //after a logoff nobody decided on. Written on the client thread, read by the heartbeat.
    private volatile String logoffMessage = null;

    /** Why the account is offline, as the module that took it off said, or null. */
    public String logoffMessage() {
        return logoffMessage;
    }

    /**
     * Logs the account off for a module: the reason recorded (the heartbeat reports it while the
     * account is offline, and it marks the logoff as one somebody decided on, so the stuck-screen stop
     * leaves it alone), AutoReconnect switched off so the account stays off, the website told, and the
     * disconnect screen showing "[who] why". Works whether this module is on or not; only the telling
     * needs it on.
     */
    public void logOff(String who, String why) {
        String text = "[" + who + "] " + why;
        noteLogoff(text);
        //before the disconnect, while the dump can still read the world around the account
        BlackBox.noteLogoff(text);

        MinecraftClient mc = MinecraftClient.getInstance();

        AutoReconnect autoReconnect = Modules.get().get(AutoReconnect.class);
        if (autoReconnect != null && autoReconnect.isActive()) autoReconnect.toggle();

        if (mc.player != null) mc.player.networkHandler.onDisconnect(new DisconnectS2CPacket(Text.literal(text)));
    }

    /**
     * Records a logoff decided on elsewhere -- one this module did not carry out itself, Meteor's
     * AutoLog say -- and tells the website. The text is what the website shows.
     */
    public void noteLogoff(String text) {
        logoffMessage = text;
        HighwayScanAddon.LOG.info("RemoteFoundation: logoff -- {}", text);
        postStatus(text);
    }

    //=== the tick ========================================================================================

    private long lastStateSentMs = 0;
    private long lastCommandPollMs = 0;
    private long lastWebsitePollMs = 0;
    private boolean reconnectArmedThisRun = false;
    private long stuckScreenSinceMs = 0;

    private final AtomicBoolean commandPollInFlight = new AtomicBoolean(false);
    private final AtomicBoolean stateInFlight = new AtomicBoolean(false);
    private final AtomicBoolean goalPollInFlight = new AtomicBoolean(false);
    private final AtomicBoolean settingsPollInFlight = new AtomicBoolean(false);
    private final AtomicBoolean clearPollInFlight = new AtomicBoolean(false);

    @Override
    public void onActivate() {
        //Meteor replays this at every world join for modules that do not run in the main menu; this
        //one does, so it is a real switch-on: report straight away
        lastStateSentMs = 0;
        lastCommandPollMs = 0;
        lastWebsitePollMs = 0;
        stuckScreenSinceMs = 0;
        offlineReported = false;
        reportedOfflineStatus = null;

        //a reason recorded while this module was off and the account has since come back
        if (online()) logoffMessage = null;
    }

    /**
     * A logoff message describes the logoff it was set for: on the next join it goes, so a later
     * logoff nobody decided on reports "Offline" rather than this one's reason. Not cleared on any
     * tick with a player: the tick right after a logoff can still have one, and would wipe the
     * reason before the heartbeat had said it.
     */
    @EventHandler
    private void onGameJoined(GameJoinedEvent event) {
        logoffMessage = null;
        speedFromMs = 0;
    }

    //the signs in each chunk as it arrives, for the website's Signs waypoints
    @EventHandler
    private void onChunkData(ChunkDataEvent event) {
        if (enabled() && uploadSigns.get()) signs.onChunkLoaded(event.chunk());
    }

    //Meteor posts the tick events on every client tick, at the main menu as well as in a world
    @EventHandler
    private void onPostTick(TickEvent.Post event) {
        if (!isActive()) return;

        long now = System.currentTimeMillis();

        armReconnectOnce();
        watchStuckScreen(now);
        rememberServer();
        sampleState(now);
        tickGoal(now);

        if (!configured()) return;

        if (now - lastStateSentMs >= playerStateIntervalMs.get()) {
            lastStateSentMs = now;
            sendPlayerState();
        }

        if (now - lastCommandPollMs >= sessionCommandIntervalMs.get()) {
            lastCommandPollMs = now;
            pollSessionCommand();
            //the website's settings uploads and downloads, at the main menu as readily as in a world
            transfer.pollJob();
        }

        if (now - lastWebsitePollMs >= websitePollIntervalMs.get()) {
            lastWebsitePollMs = now;
            if (acceptGoals.get() && online()) pollGoal();
            if (acceptSettings.get()) pollSettings();
            pollClear();
        }

        regions.tick(now);
    }

    //=== session upkeep ====================================================================================

    /** AutoReconnect on once per launch: a logoff in an earlier run left it off, and Meteor saved it so. */
    private void armReconnectOnce() {
        if (reconnectArmedThisRun) return;
        reconnectArmedThisRun = true;

        if (!rearmAutoReconnect.get()) return;

        AutoReconnect autoReconnect = Modules.get().get(AutoReconnect.class);
        if (autoReconnect != null && !autoReconnect.isActive()) {
            autoReconnect.toggle();
            HighwayScanAddon.LOG.info("RemoteFoundation: AutoReconnect was off from a logoff in an earlier run -- back on for this one");
        }
    }

    /** A disconnected screen nothing reconnects from, after no logoff of anyone's: the client is stopped for a fresh login. */
    private void watchStuckScreen(long now) {
        if (mc.world != null || !(mc.currentScreen instanceof DisconnectedScreen) || logoffMessage != null || !stopOnStuckScreen.get()) {
            stuckScreenSinceMs = 0;
            return;
        }

        if (stuckScreenSinceMs == 0) {
            stuckScreenSinceMs = now;
            return;
        }

        if (now - stuckScreenSinceMs < STUCK_SCREEN_MS) return;
        stuckScreenSinceMs = 0;

        HighwayScanAddon.LOG.warn("RemoteFoundation: on a disconnected screen for {} s with nothing reconnecting -- stopping the client for a fresh login", STUCK_SCREEN_MS / 1000);
        chat.important("[RemoteFoundation] stuck on a disconnected screen -- stopping the client for a fresh login");
        mc.scheduleStop();
    }

    @EventHandler
    private void onOpenScreen(OpenScreenEvent event) {
        if (!isActive() || !(event.screen instanceof DisconnectedScreen screen)) return;

        String rawReason = disconnectReason(screen);
        String oneLine = rawReason.replace('\n', ' ');
        HighwayScanAddon.LOG.info("RemoteFoundation: disconnected screen: {}", oneLine.length() > 300 ? oneLine.substring(0, 300) + "..." : oneLine);

        //Meteor's AutoLog logs off on its own, without telling anyone: its reason is a logoff
        //somebody decided on, and what the website should show
        if (logoffMessage == null && rawReason.startsWith("[AutoLog]")) noteLogoff(oneLine);

        if (stopOnInvalidSession.get() && oneLine.toLowerCase().contains("invalid session")) {
            chat.important("[RemoteFoundation] invalid session -- stopping the client for a fresh login");
            HighwayScanAddon.LOG.warn("RemoteFoundation: invalid session, stopping the client");
            mc.scheduleStop();
        }

        if (shortenDisconnectReasons.get()) shortenUnreadableReason(event, screen, rawReason);
    }

    /** The reason a disconnected screen shows, through the field the access widener opens; the narrated title when there is none. */
    private static String disconnectReason(DisconnectedScreen screen) {
        DisconnectionInfo info = screen.info;
        if (info != null && info.reason() != null) return info.reason().getString();
        return screen.getNarratedTitle().getString();
    }

    /**
     * A reason the length of a web page -- a login answered with an HTML error page -- fills the
     * screen and pushes its button off the bottom. Such a screen is swapped for one with the same
     * title and the start of the reason. The replacement is set first (its own event passes, its
     * reason is short) and the original cancelled after, since the event object is one shared
     * instance that the inner setScreen() resets.
     */
    private void shortenUnreadableReason(OpenScreenEvent event, DisconnectedScreen screen, String rawReason) {
        String lower = rawReason.toLowerCase();
        boolean webPage = lower.contains("<!doctype") || lower.contains("<html");
        if (!webPage && rawReason.length() <= MAX_DISCONNECT_REASON_CHARS) return;

        String head = rawReason;
        int markup = Math.min(indexOrEnd(lower, "<!doctype"), indexOrEnd(lower, "<html"));
        if (markup < head.length()) head = head.substring(0, markup);
        head = head.replace('\n', ' ').trim();
        if (head.length() > DISCONNECT_REASON_KEEP_CHARS) head = head.substring(0, DISCONNECT_REASON_KEEP_CHARS).trim() + "...";
        if (head.isEmpty()) head = "(unreadable reason)";

        String summary = webPage
            ? "The server answered with a web page (" + rawReason.length() + " characters), left out here; the whole text is in the game log."
            : "Reason cut to its start (" + rawReason.length() + " characters in all); the whole text is in the game log.";

        Text shortReason = Text.literal(head).append(Text.literal("\n\n" + summary).formatted(Formatting.GRAY));
        HighwayScanAddon.LOG.info("RemoteFoundation: disconnected screen's reason ({} chars{}) replaced by a readable one", rawReason.length(), webPage ? ", a web page" : "");

        mc.setScreen(new DisconnectedScreen(new MultiplayerScreen(new TitleScreen()), screen.getTitle(), shortReason));
        event.cancel();
    }

    private static int indexOrEnd(String haystack, String needle) {
        int i = haystack.indexOf(needle);
        return i < 0 ? haystack.length() : i;
    }

    //=== session commands ====================================================================================

    //the server last connected to, for the website's connect command
    private volatile String lastServerAddress = null;
    private volatile String lastServerName = null;

    private void rememberServer() {
        ServerInfo entry = mc.getCurrentServerEntry();
        if (entry == null) return;
        lastServerAddress = entry.address;
        lastServerName = entry.name;
    }

    /** Asks the website for a queued command: {"message":{"command":"connect"|"disconnect"|"restart"|null}}. */
    private void pollSessionCommand() {
        post("/getSessionCommand", body(), answer -> {
            JsonObject message = message(answer);
            JsonElement command = message == null ? null : message.get("command");
            if (command == null || !command.isJsonPrimitive()) return;

            switch (command.getAsString()) {
                case "connect" -> mc.execute(this::executeConnect);
                case "disconnect" -> mc.execute(this::executeDisconnect);
                case "restart" -> mc.execute(this::executeRestart);
                default -> HighwayScanAddon.LOG.info("RemoteFoundation: unknown session command '{}'", command.getAsString());
            }
        }, commandPollInFlight);
    }

    /** Connects to the server last connected to, when nothing is connected and one is known. */
    private void executeConnect() {
        if (mc.getCurrentServerEntry() != null || mc.world != null || lastServerAddress == null) return;

        chat.important("[RemoteFoundation] connect asked for -- joining " + lastServerAddress);
        HighwayScanAddon.LOG.info("RemoteFoundation: connect asked for, joining {}", lastServerAddress);

        ServerInfo info = new ServerInfo(lastServerName != null ? lastServerName : lastServerAddress, lastServerAddress, ServerInfo.ServerType.OTHER);
        ConnectScreen.connect(new TitleScreen(), mc, ServerAddress.parse(lastServerAddress), info, false, null);
    }

    /** Leaves the server for the title screen: no disconnected screen, so nothing reconnects. */
    private void executeDisconnect() {
        if (mc.world == null && mc.getCurrentServerEntry() == null) return;

        HighwayScanAddon.LOG.info("RemoteFoundation: disconnect asked for by the website");
        noteLogoff("[RemoteFoundation] disconnected from the website");
        leaveServer();
    }

    /**
     * Logs off and stops the client, for whatever supervises it to start it again. Off the server
     * first, so the account logs out rather than timing out and the chunk data is written; the stop
     * waits a moment for the logoff and the status to leave.
     */
    private void executeRestart() {
        chat.important("[RemoteFoundation] restart asked for -- logging off and stopping");
        HighwayScanAddon.LOG.info("RemoteFoundation: restart asked for, logging off and stopping");

        noteLogoff("Restarting");
        if (mc.world != null || mc.getCurrentServerEntry() != null) leaveServer();

        MeteorExecutor.execute(() -> {
            try {
                Thread.sleep(RESTART_STOP_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            MinecraftClient.getInstance().execute(MinecraftClient.getInstance()::scheduleStop);
        });
    }

    private void leaveServer() {
        //the game menu's own way out, which lands on the server list rather than a disconnected screen
        mc.disconnect(Text.literal("Disconnected by the remote foundation"));
        mc.setScreen(new TitleScreen());
    }

    //=== the website: goals, settings, clears ===================================================================

    //the goal the website set, in the dimension it was set in, the heading chosen for it, and the
    //routine waiting for it. Client thread only. A logoff on arrival is better-auto-log's coord-log's.
    private Integer goalX = null;
    private Integer goalZ = null;
    private Dimension goalDimension = null;
    private Heading goalHeading = null;
    private RemoteRoutine pendingRoutine = null;
    private long lastReheadingMs = 0;
    //a goal with Travel here: the travel module goes there, in the goal's own dimension, and says when it
    //has arrived; and whether its arrival is to log off (coord-log, armed by the travel)
    private boolean goalTravel = false;
    private boolean goalLogOff = false;

    //whether the above is this run's own: a goal came, was cleared or was cancelled, or was read back
    private boolean goalKnown = false;

    //the routine's key in the saved state, for a clear of the routine alone
    public static final String ROUTINE = "routine";

    /** Whether a routine waits for the goal. */
    public boolean routineWaiting() {
        return pendingRoutine != null;
    }

    /**
     * What {@link PersistentState} keeps: the website's goal and the routine waiting for it, which the
     * server hands out once. A rejoin does not need it -- this module runs on at the main menu -- but a
     * restart does. Null with neither.
     */
    public JsonObject saveState() {
        if (goalX == null) return null;

        JsonObject o = new JsonObject();
        o.addProperty("x", goalX);
        o.addProperty("z", goalZ);
        o.addProperty("dimension", goalDimension.name());
        o.addProperty("heading", goalHeading.name());
        if (goalTravel) o.addProperty("travel", true);
        if (goalLogOff) o.addProperty("logOff", true);
        if (pendingRoutine != null) o.add(ROUTINE, pendingRoutine.payload);
        return o;
    }

    /** After a restart: the goal as it was, unless the website has said something since. Says what was picked up, or null. */
    public String resumeState(JsonObject o) {
        if (goalKnown) return null;
        goalKnown = true;
        if (!isActive() || goalX != null || !o.has("x") || !o.has("z")) return null;

        Dimension dimension = StateJson.constant(o, "dimension", Dimension.class, null);
        Heading heading = StateJson.constant(o, "heading", Heading.class, null);
        if (dimension == null || heading == null) return null;

        goalX = StateJson.integer(o, "x", 0);
        goalZ = StateJson.integer(o, "z", 0);
        goalDimension = dimension;
        goalHeading = heading;
        goalTravel = StateJson.bool(o, "travel");
        goalLogOff = StateJson.bool(o, "logOff");
        JsonObject routine = StateJson.object(o, ROUTINE);
        pendingRoutine = routine == null ? null : RemoteRoutine.parse(routine);
        return "the website's goal " + goalX + " " + goalZ + (pendingRoutine != null ? " with the routine waiting for it" : "");
    }

    /** The website's goal as a chunk, or null. */
    public ChunkPos remoteGoal() {
        return goalX == null ? null : new ChunkPos(goalX >> 4, goalZ >> 4);
    }

    /** The website's goal when it was set in the dimension the account is in now, else null. */
    public ChunkPos remoteGoalHere() {
        return goalX == null || PlayerUtils.getDimension() != goalDimension ? null : remoteGoal();
    }

    /**
     * The flat settings object in the server's answer, {"status":..., "message":{<key>:{...}}} in
     * the old client's reading: the first object inside "message", else "message" itself. Null when
     * there is nothing in it.
     */
    private static JsonObject payload(String answer) {
        JsonObject message = message(answer);
        if (message == null) return null;

        for (Map.Entry<String, JsonElement> entry : message.entrySet()) {
            if (entry.getValue() instanceof JsonObject inner) return inner.isEmpty() ? null : inner;
        }

        return message.isEmpty() ? null : message;
    }

    private void pollGoal() {
        post("/getGoal", body(), answer -> {
            JsonObject payload = payload(answer);
            if (payload != null) mc.execute(() -> receiveGoal(payload));
        }, goalPollInFlight);
    }

    private void pollSettings() {
        post("/getSettings", body(), answer -> {
            JsonObject payload = payload(answer);
            if (payload != null) mc.execute(() -> applyRoutine(RemoteRoutine.parse(payload), "website settings"));
        }, settingsPollInFlight);
    }

    /** {"message":{"clear":{"errand":bool,"routine":bool,"goal":bool}}}, one-shot on the server, which has dropped its own side already. */
    private void pollClear() {
        post("/getClear", body(), answer -> {
            JsonObject message = message(answer);
            if (message == null || !(message.get("clear") instanceof JsonObject clear)) return;

            boolean routine = flag(clear, "routine");
            boolean goal = flag(clear, "goal");
            boolean errand = flag(clear, "errand");
            if (routine || goal || errand) mc.execute(() -> ClearState.get().clear(ClearState.Origin.website, errand, false, false, routine, goal));
        }, clearPollInFlight);
    }

    private static boolean flag(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }

    private void applyRoutine(RemoteRoutine routine, String what) {
        if (!routine.ignored.isEmpty()) chat.debug("[RemoteFoundation] " + what + ": not in this addon, left alone: " + String.join(", ", routine.ignored));
        if (routine.empty()) return;

        String done = routine.apply();
        chat.important("[RemoteFoundation] " + what + ": " + done);
        HighwayScanAddon.LOG.info("RemoteFoundation: {} applied: {}", what, done);
    }

    /**
     * A goal from the website. executionPolicy "now" (the default) applies its settings at once,
     * anything else keeps them for when the goal is reached, and "cancel" only drops the routine
     * waiting. The hunt's travel direction turns along the road towards the goal; reaching it starts
     * the waiting routine and tells the website the routine is done; logOffInput arms better-auto-log's
     * coord-log, which logs off on crossing the coordinate of the goal's longer leg.
     */
    private void receiveGoal(JsonObject payload) {
        String policy = RemoteRoutine.string(payload, "executionPolicy");
        if (RemoteRoutine.unset(policy)) policy = "now";

        if (policy.equals("cancel")) {
            pendingRoutine = null;
            PersistentState.forget(Set.of(), true);
            chat.important("[RemoteFoundation] the website cancelled the routine waiting for the goal");
            return;
        }

        String rawX = RemoteRoutine.string(payload, "goalX");
        String rawZ = RemoteRoutine.string(payload, "goalZ");
        int x, z;
        try {
            x = Integer.parseInt(rawX);
            z = Integer.parseInt(rawZ);
        } catch (NumberFormatException | NullPointerException e) {
            chat.important("[RemoteFoundation] a goal from the website without goalX/goalZ -- left alone");
            return;
        }

        RemoteRoutine routine = RemoteRoutine.parse(payload);

        //Travel here: where the goal was pointed at, in that dimension (travelX/travelZ/travelDim), not
        //the copy in the account's dimension that goalX/goalZ are
        boolean travel = Boolean.TRUE.equals(routine.travelHere);
        int hereX = x;
        int hereZ = z;
        Dimension dimension = PlayerUtils.getDimension();
        if (travel) {
            Dimension travelDimension = travelDimension(RemoteRoutine.string(payload, "travelDim"), dimension);
            if (travelDimension == Dimension.Overworld || travelDimension == Dimension.Nether) {
                x = coordinate(payload, "travelX", x);
                z = coordinate(payload, "travelZ", z);
                dimension = travelDimension;
            } else {
                chat.important("[RemoteFoundation] a goal to travel to in the " + travelDimension + " -- travel does not go there, taken as an ordinary goal");
                travel = false;
            }
        }

        goalKnown = true;
        goalX = x;
        goalZ = z;
        goalDimension = dimension;
        goalTravel = travel;
        boolean logOffOnArrival = Boolean.TRUE.equals(routine.logOff);
        goalLogOff = travel && logOffOnArrival;
        //a travel's coord-log is armed by the travel, once it is in the goal's dimension
        String armed = BetterAutoLog.get().armForGoal(x, z, logOffOnArrival && !travel);
        TrailFollower follower = TrailFollower.get();
        if (follower != null) follower.anchorFilterOn(hereX, hereZ);
        pendingRoutine = policy.equals("now") ? null : routine;
        if (policy.equals("now")) applyRoutine(routine, "goal settings");

        //after the routine: the goal decides the direction, whatever travel yaw came with it -- a
        //travel's own, its legs
        if (travel) goalHeading = headingTowards(x + 0.5, z + 0.5);
        else headForGoal();
        lastReheadingMs = System.currentTimeMillis();

        String travelling = travel ? Travel.get().startTravel(x, z, dimension) : null;
        if (logOffOnArrival && travel) armed = "coord-log armed once in the " + dimension;

        chat.important("[RemoteFoundation] goal " + x + " " + z + " from the website -- " + (travel ? travelling : "flying " + goalHeading)
            + (pendingRoutine != null ? ", routine waiting for it" : "") + (armed != null ? ", " + armed : ""));
        HighwayScanAddon.LOG.info("RemoteFoundation: goal {} {} ({}), heading {}, routine {}, {}", x, z, goalDimension, goalHeading,
            pendingRoutine != null ? "waiting" : "none", armed != null ? armed : "no logoff");
    }

    /**
     * Reaching the goal: within GOAL_REACHED_BLOCKS of it, or past it along the heading flown for it
     * -- a goal off the road is as near as the road goes when it lies abeam. Checked every tick in a
     * world of the goal's dimension; on the road the heading is looked at again every ten seconds,
     * for a junction on the way that leads nearer.
     */
    private void tickGoal(long now) {
        if (goalX == null || mc.player == null || PlayerUtils.getDimension() != goalDimension) return;
        //a travel says itself when it has arrived
        if (goalTravel && Travel.get().isActive()) return;

        double dx = goalX + 0.5 - mc.player.getX();
        double dz = goalZ + 0.5 - mc.player.getZ();
        double length = Math.hypot(goalHeading.dx(), goalHeading.dz());
        double ahead = (dx * goalHeading.dx() + dz * goalHeading.dz()) / length;

        if (Math.hypot(dx, dz) <= GOAL_REACHED_BLOCKS || ahead <= 0) {
            goalReached();
            return;
        }

        if (now - lastReheadingMs >= GOAL_REHEADING_MS) {
            lastReheadingMs = now;
            if (NetherHighways.nearest(mc.player.getX(), mc.player.getZ()).distance <= ROAD_PROBE_TOLERANCE) headForGoal();
        }
    }

    private void goalReached() {
        String where = goalX + " " + goalZ;
        RemoteRoutine routine = pendingRoutine;

        goalX = null;
        goalZ = null;
        goalDimension = null;
        goalHeading = null;
        pendingRoutine = null;
        goalTravel = false;
        goalLogOff = false;

        chat.important("[RemoteFoundation] reached the goal " + where);
        HighwayScanAddon.LOG.info("RemoteFoundation: reached the goal {}", where);

        if (routine != null) {
            applyRoutine(routine, "routine at the goal");
            postRoutineCompleted(routine.routineId);
        }
    }

    /** Travel: whether the website's goal is this travel's and is to log off on arrival. */
    public boolean travelLogOff(int x, int z, Dimension dimension) {
        return goalLogOff && travelling(x, z, dimension);
    }

    /** Travel: arrived. When the website's goal was this travel's, it is reached: the routine waiting for it starts. */
    public void travelArrived(int x, int z, Dimension dimension) {
        if (travelling(x, z, dimension)) goalReached();
    }

    private boolean travelling(int x, int z, Dimension dimension) {
        return goalTravel && goalX != null && goalX == x && goalZ == z && goalDimension == dimension;
    }

    //the website names the dimension in the waypoint's own words; missing or unknown is the account's
    private static Dimension travelDimension(String name, Dimension otherwise) {
        if (RemoteRoutine.unset(name)) return otherwise;
        if (name.equalsIgnoreCase("Overworld")) return Dimension.Overworld;
        if (name.equalsIgnoreCase("Nether")) return Dimension.Nether;
        if (name.equalsIgnoreCase("End") || name.equalsIgnoreCase("The End")) return Dimension.End;
        return otherwise;
    }

    private static int coordinate(JsonObject payload, String key, int otherwise) {
        String raw = RemoteRoutine.string(payload, key);
        if (RemoteRoutine.unset(raw)) return otherwise;
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    private void postRoutineCompleted(String routineId) {
        if (routineId == null) return;
        JsonObject body = body();
        body.addProperty("routineId", routineId);
        post("/postRoutineCompleted", body, null);
    }

    /** Turns the hunt (and the flight, at its next decision) along the road towards the goal. */
    private void headForGoal() {
        goalHeading = headingTowards(goalX + 0.5, goalZ + 0.5);
        HighwayScan hunt = Modules.get().get(HighwayScan.class);
        if (hunt != null && hunt.travelDir.get() != goalHeading) hunt.travelDir.set(goalHeading);
    }

    /**
     * Of the headings that run along the nearest road -- the road still within ROAD_PROBE_TOLERANCE
     * a little way along them from its nearest point -- the one most towards the goal. Heading
     * straight at a goal off the road would only have the hunt walk back to the road again and
     * again. With no heading along the road, the nearest heading to the goal.
     */
    private Heading headingTowards(double x, double z) {
        double dx = x - mc.player.getX();
        double dz = z - mc.player.getZ();
        NetherHighways.Nearest road = NetherHighways.nearest(mc.player.getX(), mc.player.getZ());

        Heading best = null;
        double bestAhead = -Double.MAX_VALUE;

        for (Heading heading : Heading.values()) {
            double length = Math.hypot(heading.dx(), heading.dz());
            double ux = heading.dx() / length;
            double uz = heading.dz() / length;

            if (NetherHighways.nearest(road.x + ux * ROAD_PROBE_BLOCKS, road.z + uz * ROAD_PROBE_BLOCKS).distance > ROAD_PROBE_TOLERANCE) continue;

            double ahead = dx * ux + dz * uz;
            if (ahead > bestAhead) {
                bestAhead = ahead;
                best = heading;
            }
        }

        return best != null ? best : Heading.nearest(TrailGoals.yawTowards(dx, dz));
    }

    /**
     * clear-state's half here: what the website set, the routine waiting for the goal and the goal
     * itself, which trail-follower may be flying to as its own. Says what there was, or null.
     */
    public String clearWebsite(boolean routine, boolean goal) {
        if (goal) goalKnown = true;

        String was = null;
        if (goal && goalX != null) was = "the website's goal " + goalX + " " + goalZ + " forgotten";
        if (routine && pendingRoutine != null) was = (was == null ? "" : was + "; ") + "the routine waiting for it dropped";

        if (routine) pendingRoutine = null;

        if (goal) {
            TrailFollower follower = TrailFollower.get();
            if (follower != null && follower.goal != null && follower.goal.equals(remoteGoal())) follower.goal = null;

            goalX = null;
            goalZ = null;
            goalDimension = null;
            goalHeading = null;
            goalTravel = false;
            goalLogOff = false;
            BetterAutoLog.get().disarmGoalWires();
        }

        return was;
    }

    /** Tells the website what was cleared here, so it drops its own side: its routine list and its pending goal. */
    public void postClear(boolean errand, boolean routine, boolean goal, String origin) {
        JsonObject body = body();
        body.addProperty("errand", errand);
        body.addProperty("routine", routine);
        body.addProperty("goal", goal);
        body.addProperty("source", "client");
        body.addProperty("origin", origin);
        post("/postClear", body, null);
    }

    //=== the buttons ===========================================================================================

    @Override
    public WWidget getWidget(GuiTheme theme) {
        WHorizontalList list = theme.horizontalList();

        WButton upload = list.add(theme.button("Upload settings")).widget();
        upload.action = () -> {
            if (needsServer("upload")) transfer.upload(null, uploadName.get(), "client");
        };

        WButton download = list.add(theme.button("Download settings")).widget();
        download.action = () -> {
            if (needsServer("download")) transfer.download(null, downloadName.get());
        };

        WButton clear = list.add(theme.button("Clear state")).widget();
        clear.action = () -> ClearState.get().press();

        return list;
    }

    //true when there is a server to talk to; says why not otherwise
    private boolean needsServer(String what) {
        if (enabled()) return true;
        say("nothing to " + what + " with: " + (isActive() ? "no server-address set" : "the module is off"));
        return false;
    }

    /** A line in chat through log-important, from any thread. */
    public void say(String message) {
        mc.execute(() -> chat.important("[RemoteFoundation] " + message));
    }

    //=== the player-state heartbeat =============================================================================

    //sampled on the client thread; kept after a logoff, so the website draws the account where it went offline
    private int stateX, stateY, stateZ;
    private float stateYaw, statePitch;
    private String stateDim = "Overworld";
    private double stateSpeed = 0;

    private double speedFromX, speedFromZ;
    private long speedFromMs = 0;

    private boolean offlineReported = false;
    private String reportedOfflineStatus = null;

    private void sampleState(long now) {
        if (mc.player == null) return;

        stateX = mc.player.getBlockX();
        stateY = mc.player.getBlockY();
        stateZ = mc.player.getBlockZ();
        stateYaw = MathHelper.wrapDegrees(mc.player.getYaw());
        statePitch = mc.player.getPitch();
        stateDim = PlayerUtils.getDimension().toString();

        if (speedFromMs == 0) {
            speedFromMs = now;
            speedFromX = mc.player.getX();
            speedFromZ = mc.player.getZ();
        } else if (now - speedFromMs >= SPEED_WINDOW_MS) {
            //horizontal only: elytra bobbing is not progress
            stateSpeed = Math.hypot(mc.player.getX() - speedFromX, mc.player.getZ() - speedFromZ) / ((now - speedFromMs) / 1000.0);
            speedFromMs = now;
            speedFromX = mc.player.getX();
            speedFromZ = mc.player.getZ();
        }
    }

    private boolean online() {
        return mc.world != null && mc.player != null;
    }

    //Regearing before Hunting: the hunt stays on while the regear runs
    private String currentStatus() {
        if (!online()) {
            String message = logoffMessage;
            return message == null || message.isEmpty() ? "Offline" : message;
        }

        AutoRegear regear = Modules.get().get(AutoRegear.class);
        if (regear != null && regear.isActive()) return "Regearing";

        HighwayScan hunt = Modules.get().get(HighwayScan.class);
        if (hunt != null && hunt.isActive()) return "Hunting";

        TrailFollower follower = TrailFollower.get();
        if (follower != null && follower.isActive()) return "Hunting";

        return "Online";
    }

    /**
     * The heartbeat: built here on the client thread, where the modules' state may be read, and
     * sent off it. Offline it goes once, and again only if the status changes -- the gap between the
     * world going and the logoff reason arriving.
     *
     * The fields and their spelling are the old client's, every value a string. The old hunt's
     * concepts are filled with what this hunt has: one mode (ScanHighway), the travel direction for
     * both dimensions' yaw, its investigate settings, and the values of features it has not got set
     * so that they change nothing (no filter, keep-ahead 180, no errand).
     */
    private void sendPlayerState() {
        boolean online = online();
        String status = currentStatus();

        if (online) {
            offlineReported = false;
            reportedOfflineStatus = null;
        } else {
            if (offlineReported && Objects.equals(reportedOfflineStatus, status)) return;
            offlineReported = true;
            reportedOfflineStatus = status;
        }

        JsonObject s = body();
        put(s, "online", online);
        put(s, "status", status);
        put(s, "playerPosX", stateX);
        put(s, "playerPosY", stateY);
        put(s, "playerPosZ", stateZ);
        put(s, "dim", stateDim);
        put(s, "yaw", stateYaw);
        put(s, "pitch", statePitch);
        put(s, "speed", stateSpeed);

        HighwayScan hunt = Modules.get().get(HighwayScan.class);
        TrailFollower follower = TrailFollower.get();
        if (follower != null && follower.isActive()) {
            putFollowerState(s, follower, online);
            post("/postPlayerState", s, null, stateInFlight);
            return;
        }

        //the website's goal while there is one, else the trail goal the hunt is after
        ChunkPos goal = remoteGoal() != null ? remoteGoal() : hunt == null ? null : hunt.goal;
        ChunkPos returnGoal = hunt == null ? null : hunt.returnGoal;
        double travelYaw = hunt == null ? 0 : hunt.travelDirYaw();
        boolean investigate = hunt != null && hunt.hwUseInvestigate.get();

        put(s, "owFollowMode", "ScanHighway");
        put(s, "neFollowMode", "ScanHighway");
        put(s, "travelDirYawOw", travelYaw);
        put(s, "travelDirYawNe", travelYaw);
        put(s, "strictTravelDir", true);
        put(s, "increasePriority", false);
        put(s, "useInvestigate", investigate);
        put(s, "exploreAreas", false);
        put(s, "followStatus", hunt == null ? "Following" : hunt.status.name());
        put(s, "walking", online && Pathing.busy());
        put(s, "playerGoalX", goal == null ? "null" : String.valueOf(goal.x));
        put(s, "playerGoalZ", goal == null ? "null" : String.valueOf(goal.z));
        put(s, "useFilter", false);
        put(s, "filterNorth", -30_000_000);
        put(s, "filterEast", 30_000_000);
        put(s, "filterSouth", 30_000_000);
        put(s, "filterWest", -30_000_000);
        put(s, "currentMode", "ScanHighway");
        put(s, "travelDirYaw", travelYaw);
        put(s, "closeRange", HighwayScan.MAX_FOLLOW_RANGE);
        put(s, "promoteRange", 0);
        put(s, "backtrackRange", 0);
        put(s, "keepAheadAngle", 180);
        put(s, "investigateOn", investigate && online && PlayerUtils.getDimension() == Dimension.Nether);
        put(s, "investigateMinRange", HighwayScan.MIN_INVESTIGATE_RANGE);
        put(s, "investigateActivationRange", hunt == null ? 0 : hunt.hwInvestigateActivationRange.get());
        put(s, "investigateMaxRange", hunt == null ? 0 : hunt.hwMaxInvestigateRange.get());
        put(s, "investigateMinAngle", hunt == null ? 0 : hunt.scanHighwayMinAngle.get());
        put(s, "homeDimension", "Nether");
        put(s, "lostSwitched", false);
        put(s, "errandKind", "None");
        put(s, "errandStep", "None");
        put(s, "returnGoalX", returnGoal == null ? "null" : String.valueOf(returnGoal.x));
        put(s, "returnGoalZ", returnGoal == null ? "null" : String.valueOf(returnGoal.z));

        post("/postPlayerState", s, null, stateInFlight);
    }

    /**
     * The heartbeat's hunt fields while the trail follower runs: its modes, travel directions,
     * ranges and status in the old client's terms -- the follower is the old hunt, less its highway
     * scan.
     */
    private void putFollowerState(JsonObject s, TrailFollower follower, boolean online) {
        boolean inNether = online && PlayerUtils.getDimension() == Dimension.Nether;
        ChunkPos goal = remoteGoal() != null ? remoteGoal() : follower.goal;
        ChunkPos returnGoal = follower.returnGoal;
        double travelYaw = online ? follower.travelYaw() : follower.travelDirNether.get().yaw();

        put(s, "owFollowMode", follower.overworldFollowMode.get().name());
        put(s, "neFollowMode", follower.netherFollowMode.get().name());
        put(s, "travelDirYawOw", follower.travelDirOverworld.get().yaw());
        put(s, "travelDirYawNe", follower.travelDirNether.get().yaw());
        put(s, "strictTravelDir", follower.strictTravelDir.get());
        put(s, "increasePriority", follower.increasePriority.get());
        put(s, "useInvestigate", follower.useInvestigate.get());
        put(s, "exploreAreas", follower.exploreAreas.get());
        put(s, "followStatus", follower.status.name());
        put(s, "walking", online && Pathing.busy());
        put(s, "playerGoalX", goal == null ? "null" : String.valueOf(goal.x));
        put(s, "playerGoalZ", goal == null ? "null" : String.valueOf(goal.z));
        put(s, "useFilter", follower.useFilter.get());
        put(s, "filterNorth", follower.filterNorth.get());
        put(s, "filterEast", follower.filterEast.get());
        put(s, "filterSouth", follower.filterSouth.get());
        put(s, "filterWest", follower.filterWest.get());
        put(s, "currentMode", online ? follower.currentMode().name() : follower.netherFollowMode.get().name());
        put(s, "travelDirYaw", travelYaw);
        put(s, "closeRange", inNether || !online ? follower.maxFollowRange.get() : follower.maxFollowRangeOw.get());
        //how near a higher priority level's goal has to come to take over, for the account's dimension
        put(s, "promoteRange", follower.priorities.promoteRange());
        put(s, "backtrackRange", follower.maxBacktrackRange.get());
        //said, not left out: the web map takes a missing one for 90
        put(s, "keepAheadAngle", 180);
        put(s, "investigateOn", follower.useInvestigate.get() && online);
        put(s, "investigateMinRange", follower.minInvestigateRange.get());
        put(s, "investigateActivationRange", follower.investigateActivationRange.get());
        put(s, "investigateMaxRange", follower.maxInvestigateRange.get());
        put(s, "investigateMinAngle", follower.investigateMinAngle.get());
        put(s, "homeDimension", online ? PlayerUtils.getDimension().name() : "Nether");
        put(s, "lostSwitched", false);
        put(s, "errandKind", "None");
        put(s, "errandStep", "None");
        put(s, "returnGoalX", returnGoal == null ? "null" : String.valueOf(returnGoal.x));
        put(s, "returnGoalZ", returnGoal == null ? "null" : String.valueOf(returnGoal.z));
    }

    /**
     * The player's state as the old client sent it with every region's flat map (/post), read on the
     * client thread with a player in the world: name, position, view and what the hunt is doing.
     */
    public JsonObject mapState() {
        JsonObject s = body();
        TrailFollower follower = TrailFollower.get();
        if (follower != null && follower.isActive()) {
            ChunkPos goal = remoteGoal() != null ? remoteGoal() : follower.goal;
            put(s, "playerPosX", mc.player.getBlockX());
            put(s, "playerPosZ", mc.player.getBlockZ());
            put(s, "playerPosY", mc.player.getBlockY());
            put(s, "owFollowMode", follower.overworldFollowMode.get().name());
            put(s, "neFollowMode", follower.netherFollowMode.get().name());
            put(s, "followStatus", follower.status.name());
            put(s, "playerGoalX", goal == null ? "null" : String.valueOf(goal.x));
            put(s, "playerGoalZ", goal == null ? "null" : String.valueOf(goal.z));
            put(s, "yaw", MathHelper.wrapDegrees(mc.player.getYaw()));
            put(s, "pitch", mc.player.getPitch());
            put(s, "useInvestigate", follower.useInvestigate.get());
            put(s, "exploreAreas", follower.exploreAreas.get());
            put(s, "walking", Pathing.busy());
            return s;
        }

        HighwayScan hunt = Modules.get().get(HighwayScan.class);
        ChunkPos goal = remoteGoal() != null ? remoteGoal() : hunt == null ? null : hunt.goal;

        put(s, "playerPosX", mc.player.getBlockX());
        put(s, "playerPosZ", mc.player.getBlockZ());
        put(s, "playerPosY", mc.player.getBlockY());
        put(s, "owFollowMode", "ScanHighway");
        put(s, "neFollowMode", "ScanHighway");
        put(s, "followStatus", hunt == null ? "Following" : hunt.status.name());
        put(s, "playerGoalX", goal == null ? "null" : String.valueOf(goal.x));
        put(s, "playerGoalZ", goal == null ? "null" : String.valueOf(goal.z));
        put(s, "yaw", MathHelper.wrapDegrees(mc.player.getYaw()));
        put(s, "pitch", mc.player.getPitch());
        put(s, "useInvestigate", hunt != null && hunt.hwUseInvestigate.get());
        put(s, "exploreAreas", false);
        put(s, "walking", Pathing.busy());
        return s;
    }

    //every value as a string, as the old client sent them
    private static void put(JsonObject o, String key, Object value) {
        o.addProperty(key, String.valueOf(value));
    }

    @Override
    public String getInfoString() {
        if (!configured()) return "no server";
        return online() ? currentStatus() : "menu";
    }
}
