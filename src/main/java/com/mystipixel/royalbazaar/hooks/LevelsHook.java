package com.mystipixel.royalbazaar.hooks;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A player's RoyalLevels level, reached by reflection so this plugin runs without it. Any thread. */
public final class LevelsHook {

    private static final String LEVELS = "RoyalLevels";
    private static final String API = "com.mystipixel.royallevels.api.RoyalLevelsApi";

    /** RoyalLevels knows no level for the player yet: it reads it a few seconds after they join. */
    public static final int LOADING = -1;
    /** RoyalLevels is not running. */
    public static final int ABSENT = -2;

    // getLevel is null when this RoyalLevels cannot be read
    private record Api(Plugin plugin, Method getLevel) {
    }

    private final Logger logger;
    private volatile Api api;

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
        Api found = api;
        try {
            if (found == null || found.plugin() != levels) {
                found = new Api(levels, Class.forName(API, true, levels.getClass().getClassLoader())
                        .getMethod("getLevel", UUID.class));
                api = found;
            }
            return found.getLevel() == null ? ABSENT
                    : Math.max(LOADING, (int) found.getLevel().invoke(null, player.getUniqueId()));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            api = new Api(levels, null); // said once, until RoyalLevels is enabled again
            logger.log(Level.WARNING, "Could not read levels from RoyalLevels; settings that use them are ignored.", e);
            return ABSENT;
        }
    }
}
