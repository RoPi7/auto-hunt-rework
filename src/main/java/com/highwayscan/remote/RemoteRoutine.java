package com.highwayscan.remote;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.highwayscan.modules.AutoTimer;
import com.highwayscan.modules.HighwayScan;
import com.highwayscan.modules.TrailFollower;
import com.highwayscan.modules.elytrafly.AddonElytraFly;
import com.highwayscan.utils.Heading;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.player.Rotation;
import net.minecraft.client.MinecraftClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The settings the website sends with a goal or from its account Settings menu, as the old client
 * read them: one flat object of "key":"value" pairs, a value of "-", "", " " or "null" meaning "leave
 * this alone". Null fields here mean the same.
 *
 * Only what this addon has is applied: the hunt on or off, the flight on or off, the view, whether
 * trails are investigated, the travel direction (snapped to the nearest highway heading), the
 * auto-timer's radius, the view lock and trail-follower's use-filter. Every other key the old client
 * knew -- follow modes, areas, priorities, portals, walking -- is listed in {@link #ignored} and left
 * alone. logOff and travelHere are the goal's business (better-auto-log's coord-log armed for the
 * arrival; the travel module started for travelX/travelZ/travelDim), not applied here.
 */
public final class RemoteRoutine {
    public Boolean activate;
    public Boolean elytraFly;
    public Boolean useInvestigate;
    public Boolean viewLock;
    public Boolean logOff;
    public Boolean travelHere;
    public Float pitch;
    public Float yaw;
    public Double travelDirYawNether;
    public Double travelDirYawOverworld;
    public Integer autoTimerRadius;
    public Boolean useFilter;
    public String routineId;

    /** What this was parsed from, for a routine that waits across a restart. */
    public JsonObject payload = new JsonObject();

    /** The keys that came with a value this addon has no use for, for the debug chat. */
    public final List<String> ignored = new ArrayList<>();

    //read by the goal path itself, never a routine setting
    private static final Set<String> GOAL_KEYS = Set.of("playername", "goalx", "goalz", "travelx", "travelz", "traveldim", "executionpolicy");

    /** Whether a value means "not sent". */
    public static boolean unset(String value) {
        return value == null || value.isBlank() || value.equals("-") || value.equals("null");
    }

    /** A primitive member as a string, or null when it is absent, null or not a primitive. */
    public static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString().trim() : null;
    }

    /** Reads the website's flat settings object. Values that do not parse are listed as ignored. */
    public static RemoteRoutine parse(JsonObject payload) {
        RemoteRoutine r = new RemoteRoutine();
        r.payload = payload;

        for (Map.Entry<String, JsonElement> entry : payload.entrySet()) {
            String key = entry.getKey().trim();
            if (GOAL_KEYS.contains(key.toLowerCase())) continue;
            if (!entry.getValue().isJsonPrimitive()) continue;

            String value = entry.getValue().getAsString().trim();
            if (unset(value)) continue;

            try {
                switch (key) {
                    case "autoHuntInput" -> r.activate = Boolean.parseBoolean(value);
                    case "elytraFlyInput" -> r.elytraFly = Boolean.parseBoolean(value);
                    case "useInvestigateInput" -> r.useInvestigate = Boolean.parseBoolean(value);
                    case "viewLock" -> r.viewLock = Boolean.parseBoolean(value);
                    case "logOffInput" -> r.logOff = Boolean.parseBoolean(value);
                    case "travelHereInput" -> r.travelHere = Boolean.parseBoolean(value);
                    case "pitchInput" -> r.pitch = Float.parseFloat(value);
                    case "yawInput" -> r.yaw = Float.parseFloat(value);
                    case "travelDirYawNeInput" -> r.travelDirYawNether = Double.parseDouble(value);
                    case "travelDirYawOwInput" -> r.travelDirYawOverworld = Double.parseDouble(value);
                    case "autoTimerRadiusInput" -> r.autoTimerRadius = Integer.parseInt(value);
                    case "useFilterInput" -> r.useFilter = Boolean.parseBoolean(value);
                    case "routineId" -> r.routineId = value;
                    default -> r.ignored.add(key + "=" + value);
                }
            } catch (NumberFormatException e) {
                r.ignored.add(key + "=" + value + " (not a number)");
            }
        }

        return r;
    }

    /** Whether anything here changes a setting or a module. */
    public boolean empty() {
        return activate == null && elytraFly == null && useInvestigate == null && viewLock == null && pitch == null
            && yaw == null && travelDirYawNether == null && travelDirYawOverworld == null && autoTimerRadius == null && useFilter == null;
    }

    /**
     * Applies what was sent, on the client thread, and says what it did. The travel direction comes
     * from the nether yaw, else the overworld one: the hunt has one direction, and flies the nether.
     */
    public String apply() {
        MinecraftClient mc = MinecraftClient.getInstance();
        List<String> done = new ArrayList<>();

        HighwayScan hunt = Modules.get().get(HighwayScan.class);
        Double travelYaw = travelDirYawNether != null ? travelDirYawNether : travelDirYawOverworld;
        if (travelYaw != null) {
            hunt.travelDir.set(Heading.nearest(travelYaw));
            done.add("travel-dir " + hunt.travelDir.get());
        }

        if (useInvestigate != null) {
            hunt.hwUseInvestigate.set(useInvestigate);
            done.add("investigate " + useInvestigate);
        }

        if (autoTimerRadius != null) {
            AutoTimer timer = Modules.get().get(AutoTimer.class);
            timer.sampleRadius.set(Math.max(1, autoTimerRadius));
            done.add("auto-timer radius " + timer.sampleRadius.get());
        }

        if (useFilter != null) {
            TrailFollower follower = Modules.get().get(TrailFollower.class);
            follower.useFilter.set(useFilter);
            done.add("trail-follower use-filter " + useFilter);
        }

        if (pitch != null && mc.player != null) {
            mc.player.setPitch(pitch);
            done.add("pitch " + pitch);
        }

        if (yaw != null && mc.player != null) {
            mc.player.setYaw(yaw);
            done.add("yaw " + yaw);
        }

        if (switchTo(hunt, activate)) done.add("highway-scan " + (activate ? "on" : "off"));
        if (switchTo(Modules.get().get(AddonElytraFly.class), elytraFly)) done.add("addon-elytra-fly " + (elytraFly ? "on" : "off"));
        if (switchTo(Modules.get().get(Rotation.class), viewLock)) done.add("rotation " + (viewLock ? "on" : "off"));

        return done.isEmpty() ? "nothing to change" : String.join(", ", done);
    }

    //switches a module to the state asked for; true when that was a change
    private static boolean switchTo(Module module, Boolean on) {
        if (module == null || on == null || module.isActive() == on) return false;
        module.toggle();
        return true;
    }
}
