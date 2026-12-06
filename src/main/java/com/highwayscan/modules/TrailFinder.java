package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.Reactions;
import com.highwayscan.utils.Reactions.Alert;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.world.Dimension;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.util.math.ChunkPos;

import java.util.EnumMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Alerts on what marks a trail or the way onto one: a portal on the trail, an overworld portal with
 * no nether portal near where it maps to, and a phase trail -- the edge between two chunks that does
 * not line up, found by chunk-analysis's edge scan. Each has a reaction: log off, chime, or nothing.
 * The readings come from chunk-analysis -- its portal scan and edge scan, which run in its lite-mode too.
 */
public class TrailFinder extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgTrails = settings.createGroup("Portals & Trails");

    private final ChatLog chat = ChatLog.importantOnly(this);

    /** Every indicator, in the order they are listed. */
    public enum Indicator {
        UnlinkedPortal("unlinked-portal", "An overworld portal with no nether portal within unlinkedPortalRadius of its nether chunk."),
        Portal("portal", "A portal on the trail."),
        NewTrail("new-trail", "A new trail. Not wired to any detection yet."),
        UnfollowedOldTrail("unfollowed-old-trail", "An old trail nobody followed: a 1.12 chunk seen for the first time that nobody had loaded since 1.19. At most once a minute."),
        PhaseTrail("phase-trail", "A phase trail: chunk-analysis's edge scan found one (advancedEdgeAnalysis), with no 1.12 ground right beside it.");

        public final String id;
        public final String what;

        Indicator(String id, String what) {
            this.id = id;
            this.what = what;
        }
    }

    public final Setting<Boolean> adaptiveMode = sgGeneral.add(new BoolSetting.Builder()
        .name("adaptive-mode")
        .description("Decide between a chime and a logoff by whether anybody is there: real keyboard or mouse input in the last minute means the chime; no input means the logoff. The minute, and the watch behind it, are better-auto-log's own. Off, every indicator does what its reaction says.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> deactivateOnHighway = sgGeneral.add(new BoolSetting.Builder()
        .name("deactivateOnHighway")
        .description("Within ten blocks of a highway, no indicator fires.")
        .defaultValue(false)
        .build()
    );

    private final EnumMap<Indicator, Setting<Alert>> reactions = new EnumMap<>(Indicator.class);

    public Setting<Integer> unlinkedPortalRadius;

    {
        for (Indicator indicator : Indicator.values()) {
            reactions.put(indicator, sgTrails.add(new EnumSetting.Builder<Alert>()
                .name(indicator.id)
                .description(indicator.what + Reactions.ALERT_HELP)
                .defaultValue(Alert.Ignore)
                .build()));

            if (indicator == Indicator.UnlinkedPortal) {
                unlinkedPortalRadius = sgTrails.add(new IntSetting.Builder()
                    .name("unlinkedPortalRadius")
                    .description("Search radius in chunks around the corresponding nether chunk to look for a linked portal.")
                    .defaultValue(3)
                    .min(0)
                    .sliderMax(20)
                    .build());
            }
        }
    }

    public TrailFinder() {
        super(HighwayScanAddon.CATEGORY, "trail-finder", "Logs off or chimes on portals, unlinked overworld portals and phase trails.");
    }

    public static TrailFinder get() {
        return Modules.get().get(TrailFinder.class);
    }

    //chunk-analysis comes on with the first tick, not from inside Meteor's world-join activation loop
    private boolean armNextTick = false;

    @Override
    public void onActivate() {
        armNextTick = true;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!armNextTick || mc.player == null) return;
        armNextTick = false;

        ChunkAnalysis chunkAnalysis = Modules.get().get(ChunkAnalysis.class);
        if (chunkAnalysis != null && !chunkAnalysis.isActive()) chunkAnalysis.toggle();
    }

    /** What an indicator does if it fires here: Ignore when the module is off or the account is on a highway with deactivateOnHighway. */
    public Alert reaction(Indicator indicator) {
        if (!isActive()) return Alert.Ignore;
        if (deactivateOnHighway.get() && Reactions.onHighway()) return Alert.Ignore;
        return reactions.get(indicator).get();
    }

    public boolean enabled(Indicator indicator) {
        return reaction(indicator) != Alert.Ignore;
    }

    //the chunks unlinked-portal has answered for already: every portal block in the chunk would ask again
    private final Set<ChunkPos> unlinkedChecked = ConcurrentHashMap.newKeySet();

    /**
     * An overworld portal was seen in this chunk: unlinked-portal fires when no nether portal has been
     * recorded within unlinkedPortalRadius of the nether chunk it maps to.
     */
    public void checkUnlinkedPortal(ChunkPos overworldChunk) {
        if (!enabled(Indicator.UnlinkedPortal) || !unlinkedChecked.add(overworldChunk)) return;

        ChunkDataManager chunkData = Modules.get().get(ChunkDataManager.class);
        int netherX = (int) Math.round(overworldChunk.x / 8.0);
        int netherZ = (int) Math.round(overworldChunk.z / 8.0);
        int radius = unlinkedPortalRadius.get();

        for (int x = netherX - radius; x <= netherX + radius; x++) {
            for (int z = netherZ - radius; z <= netherZ + radius; z++) {
                if (chunkData.portalIn(new ChunkPos(x, z), Dimension.Nether)) return;
            }
        }

        pingOrDc(Indicator.UnlinkedPortal, "Unlinked portal", overworldChunk);
    }

    /** Answers an indicator that fired: a chime (Ping, or adaptive mode with somebody at the keyboard) or a logoff. */
    public void pingOrDc(Indicator indicator, String status, ChunkPos where) {
        Alert reaction = reaction(indicator);
        if (reaction == Alert.Ignore) return;
        if (TrailFollower.filteredOut("TrailFinder", status, where)) return;

        String text = status + (where != null ? " at " + where : "");

        if (reaction == Alert.LogOff && adaptiveMode.get() && Reactions.somebodyWatching()) {
            chat.important("[TrailFinder] adaptive: somebody is at the keyboard, chiming rather than logging off.");
            reaction = Alert.Ping;
        }

        if (reaction == Alert.Ping) {
            chat.important("[TrailFinder] " + text);
            Reactions.chime();
        } else {
            chat.important("[TrailFinder] LOGOUT: " + text);
            Reactions.logOff(this, "TrailFinder", status);
        }
    }
}
