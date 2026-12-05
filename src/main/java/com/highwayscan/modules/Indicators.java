package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.utils.ChatLog;
import com.highwayscan.utils.Reactions;
import com.highwayscan.utils.Reactions.Alert;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EntityTypeListSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemListSetting;
import meteordevelopment.meteorclient.settings.ParticleTypeListSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.entity.EntityType;
import net.minecraft.item.Item;
import net.minecraft.particle.ParticleType;
import net.minecraft.util.math.ChunkPos;

import java.util.EnumMap;
import java.util.List;
import java.util.Set;

/**
 * Plain alerts on things that mean a player is or was about: a suspicious item on the floor, a
 * suspicious particle, a monster deep down, a suspicious entity in the nether. Each has a reaction
 * -- log off, chime, or nothing -- and none of them adds to a suspicion level; that is
 * portal-skip-detector's business. The readings come from entity-analysis, which this module
 * switches on with itself.
 */
public class Indicators extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgEntities = settings.createGroup("Entities");
    private final SettingGroup sgParticles = settings.createGroup("Particles");
    private final SettingGroup sgItems = settings.createGroup("Items");

    private final ChatLog chat = ChatLog.importantOnly(this);

    /** Every indicator, in the order they are listed. */
    public enum Indicator {
        MobsBelow("mobs-below", "A monster below mobsBelowThreshold.", Alert.Ignore),
        SusEntity("sus-entity", "One of the susEntities, in the nether.", Alert.LogOff),
        SusParticle("sus-particle", "One of the susParticles.", Alert.LogOff),
        SuspiciousItem("suspicious-item", "One of the suspicious items lying on the floor.", Alert.Ignore);

        public final String id;
        public final String what;
        public final Alert defaultReaction;

        Indicator(String id, String what, Alert defaultReaction) {
            this.id = id;
            this.what = what;
            this.defaultReaction = defaultReaction;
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

    {
        for (Indicator indicator : Indicator.values()) {
            SettingGroup sg = switch (indicator) {
                case MobsBelow, SusEntity -> sgEntities;
                case SusParticle -> sgParticles;
                case SuspiciousItem -> sgItems;
            };
            reactions.put(indicator, sg.add(new EnumSetting.Builder<Alert>()
                .name(indicator.id)
                .description(indicator.what + Reactions.ALERT_HELP)
                .defaultValue(indicator.defaultReaction)
                .build()));

            switch (indicator) {
                case MobsBelow -> sg.add(mobsBelowThreshold());
                case SusEntity -> sg.add(susEntities());
                case SusParticle -> sg.add(susParticles());
                case SuspiciousItem -> {
                    sg.add(suspiciousItemsNether());
                    sg.add(suspiciousItemsOverworld());
                }
            }
        }
    }

    public Setting<Integer> mobsBelowThreshold;
    public Setting<Set<EntityType<?>>> susEntities;
    public Setting<List<ParticleType<?>>> susParticles;
    public Setting<List<Item>> suspiciousItemsNether;
    public Setting<List<Item>> suspiciousItemsOverworld;

    private Setting<Integer> mobsBelowThreshold() {
        return mobsBelowThreshold = new IntSetting.Builder()
            .name("mobsBelowThreshold")
            .description("A monster below this y fires mobs-below.")
            .defaultValue(64)
            .sliderMax(128)
            .build();
    }

    private Setting<Set<EntityType<?>>> susEntities() {
        return susEntities = new EntityTypeListSetting.Builder()
            .name("susEntities")
            .description("The entities that fire sus-entity.")
            .defaultValue(EntityType.PLAYER)
            .build();
    }

    private Setting<List<ParticleType<?>>> susParticles() {
        return susParticles = new ParticleTypeListSetting.Builder()
            .name("susParticles")
            .description("The particles that fire sus-particle.")
            .build();
    }

    private Setting<List<Item>> suspiciousItemsNether() {
        return suspiciousItemsNether = new ItemListSetting.Builder()
            .name("suspiciousItemsNether")
            .description("The items that fire suspicious-item in the nether.")
            .build();
    }

    private Setting<List<Item>> suspiciousItemsOverworld() {
        return suspiciousItemsOverworld = new ItemListSetting.Builder()
            .name("suspiciousItemsOw")
            .description("The items that fire suspicious-item in the overworld.")
            .build();
    }

    public Indicators() {
        super(HighwayScanAddon.CATEGORY, "indicators", "Logs off or chimes on suspicious items, particles, entities and mobs deep down.");
    }

    public static Indicators get() {
        return Modules.get().get(Indicators.class);
    }

    //entity-analysis comes on with the first tick, not from inside Meteor's world-join activation loop
    private boolean armNextTick = false;

    @Override
    public void onActivate() {
        armNextTick = true;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!armNextTick || mc.player == null) return;
        armNextTick = false;

        EntityAnalysis entityAnalysis = Modules.get().get(EntityAnalysis.class);
        if (entityAnalysis != null && !entityAnalysis.isActive()) entityAnalysis.toggle();
    }

    /** What an indicator does if it fires here: Ignore when the module is off or the account is on a highway with deactivateOnHighway. */
    public Alert reaction(Indicator indicator) {
        if (!isActive()) return Alert.Ignore;
        if (deactivateOnHighway.get() && Reactions.onHighway()) return Alert.Ignore;
        return reactions.get(indicator).get();
    }

    /** Whether the detection behind an indicator is worth running. */
    public boolean enabled(Indicator indicator) {
        return reaction(indicator) != Alert.Ignore;
    }

    public void pingOrDc(Indicator indicator, String status) {
        pingOrDc(indicator, status, null);
    }

    /** Answers an indicator that fired: a chime (Ping, or adaptive mode with somebody at the keyboard) or a logoff. */
    public void pingOrDc(Indicator indicator, String status, ChunkPos where) {
        Alert reaction = reaction(indicator);
        if (reaction == Alert.Ignore) return;
        if (TrailFollower.filteredOut("Indicators", status, where)) return;

        String text = status + (where != null ? " at " + where : "");

        if (reaction == Alert.LogOff && adaptiveMode.get() && Reactions.somebodyWatching()) {
            chat.important("[Indicators] adaptive: somebody is at the keyboard, chiming rather than logging off.");
            reaction = Alert.Ping;
        }

        if (reaction == Alert.Ping) {
            chat.important("[Indicators] " + text);
            Reactions.chime();
        } else {
            chat.important("[Indicators] LOGOUT: " + text);
            Reactions.logOff(this, "Indicators", status);
        }
    }
}
