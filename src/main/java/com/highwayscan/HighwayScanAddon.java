package com.highwayscan;

import com.highwayscan.hud.ChunkRadar;
import com.highwayscan.modules.AdvancedStealer;
import com.highwayscan.modules.AnchorAlert;
import com.highwayscan.modules.AreaAnalysis;
import com.highwayscan.modules.AutoPortal;
import com.highwayscan.modules.BlackBox;
import com.highwayscan.modules.EntityAnalysis;
import com.highwayscan.modules.HidingSpotFinder;
import com.highwayscan.modules.Indicators;
import com.highwayscan.modules.PortalSkipDetector;
import com.highwayscan.modules.StashAlert;
import com.highwayscan.modules.TrailFinder;
import com.highwayscan.modules.AutoRegear;
import com.highwayscan.modules.HighwayScan;
import com.highwayscan.modules.AutoTimer;
import com.highwayscan.modules.BetterAutoLog;
import com.highwayscan.modules.ChunkAnalysis;
import com.highwayscan.modules.ChunkDataManager;
import com.highwayscan.modules.ClearState;
import com.highwayscan.modules.RemoteFoundation;
import com.highwayscan.modules.TrailFollower;
import com.highwayscan.modules.Travel;
import com.highwayscan.modules.elytrafly.AddonElytraFly;
import com.highwayscan.pathing.BaritoneMixinPlugin;
import com.highwayscan.pathing.Pathing;
import com.highwayscan.utils.LavaEscape;
import com.highwayscan.utils.PersistentState;
import com.mojang.logging.LogUtils;
import meteordevelopment.meteorclient.addons.GithubRepo;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.hud.Hud;
import meteordevelopment.meteorclient.systems.hud.HudGroup;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;
import org.slf4j.Logger;

/**
 * Highway Scan: flies a nether highway in the addon's elytra Bounce mode, detects trails of
 * previously loaded chunks and old terrain beside it, investigates them on foot with baritone and
 * comes back to the road -- with the regear, timer and alerts that keep such a run going.
 *
 * The addon's only traffic outside the game goes through modules.RemoteFoundation, to the web map
 * server set there; with no server set, or the module off, there is none.
 */
public class HighwayScanAddon extends MeteorAddon {
    public static final Logger LOG = LogUtils.getLogger();
    public static final Category CATEGORY = new Category("Highway Scan");
    public static final HudGroup HUD_GROUP = new HudGroup("Highway Scan");

    @Override
    public void onInitialize() {
        LOG.info("Initializing Highway Scan");
        LOG.info("Highway Scan: Baritone is {} -- highway-scan, trail-follower, auto-regear and addon-elytra-fly need it", Pathing.describe());
        if (Pathing.available()) {
            String landing = BaritoneMixinPlugin.landingIn();
            if (landing != null) LOG.info("Highway Scan: Baritone's landing at the goal found in {} -- held off while trail-follower is on", landing);
            else LOG.warn("Highway Scan: Baritone's landing at the goal not found in this build -- it will land at trail-follower's goals");
        }

        //the data and the analysis first: the modules after them look them up in their constructors
        Modules.get().add(new ChunkDataManager());
        Modules.get().add(new ChunkAnalysis());
        Modules.get().add(new AreaAnalysis());
        Modules.get().add(new EntityAnalysis());
        Modules.get().add(new HighwayScan());
        Modules.get().add(new TrailFollower());
        Modules.get().add(new AddonElytraFly());
        Modules.get().add(new AutoRegear());
        Modules.get().add(new AutoTimer());
        Modules.get().add(new AnchorAlert());
        Modules.get().add(new BetterAutoLog());
        Modules.get().add(new AutoPortal());
        Modules.get().add(new Travel());
        Modules.get().add(new PortalSkipDetector());
        Modules.get().add(new Indicators());
        Modules.get().add(new TrailFinder());
        Modules.get().add(new StashAlert());
        Modules.get().add(new HidingSpotFinder());
        Modules.get().add(new RemoteFoundation());
        Modules.get().add(new ClearState());
        Modules.get().add(new BlackBox());
        Modules.get().add(new AdvancedStealer());

        Hud.get().register(ChunkRadar.INFO);

        //the lava escape works on its own whenever highway-scan or trail-follower is on, and speaks
        //through whichever of them that is
        LavaEscape.chatSource = () -> {
            TrailFollower follower = TrailFollower.get();
            if (follower != null && follower.isActive()) return follower.chatLog();
            HighwayScan hunt = HighwayScan.get();
            return hunt == null ? null : hunt.chatLog();
        };
        LavaEscape.register();

        //what the modules are in the middle of, kept across a disconnect
        PersistentState.register();
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "com.highwayscan";
    }

    @Override
    public GithubRepo getRepo() {
        return new GithubRepo("MeteorDevelopment", "meteor-addon-template");
    }
}
