package com.mystipixel.royalbazaar.hooks;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Optional RoyalMayors integration: a sitting mayor's perks can lower a player's bazaar spread. Reached by
 * reflection against its static {@code RoyalModifiers} class so there's no build-time dependency. Every
 * call answers 1.0 (no change) when RoyalMayors is absent, disabled or broken. Main thread only.
 */
public final class RoyalMayorsBridge {

    public static final String PLUGIN = "RoyalMayors";
    public static final String SPREAD_KEY = "bazaar_spread";
    private static final String API = "com.mystipixel.royalmayors.api.RoyalModifiers";

    private final Logger logger;
    // the RoyalMayors instance the method was looked up on; a reload or plugman swap brings a new one
    private Plugin resolvedFor;
    private Method multiplier;
    private boolean warned;

    public RoyalMayorsBridge(Logger logger) {
        this.logger = logger;
    }

    /** Whether RoyalMayors is installed, enabled or not yet. */
    public static boolean installed() {
        return Bukkit.getPluginManager().getPlugin(PLUGIN) != null;
    }

    /** RoyalMayors' multiplier for {@code key} and this player, or 1.0 when nothing applies. Never throws. */
    public double multiplier(UUID player, String key) {
        try {
            Plugin plugin = Bukkit.getPluginManager().getPlugin(PLUGIN);
            if (plugin == null || !plugin.isEnabled()) {
                return 1.0;
            }
            if (plugin != resolvedFor) {
                resolvedFor = plugin;
                multiplier = null;
                Class<?> api = Class.forName(API, true, plugin.getClass().getClassLoader());
                multiplier = api.getMethod("multiplier", UUID.class, String.class);
            }
            if (multiplier == null) {
                return 1.0; // lookup failed on this instance, already reported
            }
            Object out = multiplier.invoke(null, player, key);
            return out instanceof Double value && Double.isFinite(value) && value > 0 ? value : 1.0;
        } catch (Throwable t) {
            if (!warned) {
                warned = true;
                logger.log(Level.WARNING, "Could not read RoyalMayors modifiers; mayor perks won't change bazaar"
                        + " prices.", t);
            }
            return 1.0;
        }
    }
}
