package com.mystipixel.royalbazaar.hooks;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A player's RoyalLevels level, reached by reflection so this plugin runs without it. Main thread. */
public final class LevelsHook {

    private static final String LEVELS = "RoyalLevels";
    private static final String API = "com.mystipixel.royallevels.api.RoyalLevelsApi";

    /** RoyalLevels knows no level for the player yet: it reads it a few seconds after they join. */
    public static final int LOADING = -1;
    /** RoyalLevels is not running. */
    public static final int ABSENT = -2;

    private final Logger logger;
    private Plugin plugin;
    private Method getLevel;

    public LevelsHook(Logger logger) {
        this.logger = logger;
    }

    /** Whether RoyalLevels is on the server, enabled or not yet. */
    public static boolean installed() {
        return Bukkit.getPluginManager().getPlugin(LEVELS) != null;
    }

    /** The player's level, {@link #LOADING} or {@link #ABSENT}. */
    public int level(Player player) {
        Plugin levels = Bukkit.getPluginManager().getPlugin(LEVELS);
        if (levels == null || !levels.isEnabled()) {
            return ABSENT;
        }
        try {
            if (levels != plugin) {
                plugin = levels;
                getLevel = null;
                getLevel = Class.forName(API, true, levels.getClass().getClassLoader()).getMethod("getLevel", UUID.class);
            }
            return getLevel == null ? ABSENT : Math.max(LOADING, (int) getLevel.invoke(null, player.getUniqueId()));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            getLevel = null; // said once, until RoyalLevels is enabled again
            logger.log(Level.WARNING, "Could not read levels from RoyalLevels; settings that use them are ignored.", e);
            return ABSENT;
        }
    }
}
