package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.api.BazaarPreTradeEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tells RoyalSkyblock to gate {@link BazaarPreTradeEvent} under the feature {@code bazaar}, so a gamemode that
 * blocks the Bazaar (Ironman) refuses every trade, not only the ones typed as {@code /bazaar}. Reached by
 * reflection; RoyalSkyblock 2026.52.0 and older have no {@code gate} method and keep gating by command word.
 * Registers again whenever RoyalSkyblock enables, since its registrations end when it disables.
 */
public final class SkyblockGate implements Listener {

    public static final String SKYBLOCK = "RoyalSkyblock";
    public static final String FEATURE = "bazaar";
    private static final String API = "com.mystipixel.royalskyblock.api.RoyalSkyblockApi";

    private final Logger logger;

    public SkyblockGate(Logger logger) {
        this.logger = logger;
    }

    /** Registers with RoyalSkyblock if it is enabled now. */
    public void registerIfEnabled(Plugin skyblock) {
        if (skyblock != null && skyblock.isEnabled()) {
            register(skyblock);
        }
    }

    @EventHandler
    public void onEnable(PluginEnableEvent event) {
        if (SKYBLOCK.equals(event.getPlugin().getName())) {
            register(event.getPlugin());
        }
    }

    private void register(Plugin skyblock) {
        try {
            Class<?> api = Class.forName(API, true, skyblock.getClass().getClassLoader());
            Object done = api.getMethod("gate", Class.class, String.class)
                    .invoke(null, BazaarPreTradeEvent.class, FEATURE);
            if (Boolean.TRUE.equals(done)) {
                logger.info("RoyalSkyblock gates bazaar trades by gamemode (feature '" + FEATURE + "').");
            } else {
                logger.warning("RoyalSkyblock refused to gate bazaar trades; Ironman profiles are only kept out"
                        + " by blocked commands.");
            }
        } catch (NoSuchMethodException older) {
            logger.info("This RoyalSkyblock gates the bazaar by command word only; update it to gate every trade.");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logger.log(Level.WARNING, "Could not register bazaar trades with RoyalSkyblock's gamemode gate.", e);
        }
    }
}
