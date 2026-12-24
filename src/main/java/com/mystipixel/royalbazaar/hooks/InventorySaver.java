package com.mystipixel.royalbazaar.hooks;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Writes a player's inventory to storage right after a trade, so a crash before the next autosave can't keep
 * the money and undo the item change, or the reverse.
 *
 * <p>On a RoyalSkyblock server the vanilla playerdata file is not where inventories live: RoyalSkyblock loads
 * them from its own profile row on join. There the save goes through {@code RoyalSkyblockApi.savePlayerNow},
 * reached by reflection so there's no build-time dependency. It folds calls within a second into one save, so
 * calling it once per trade is fine. Without RoyalSkyblock, or when it can't save this player, the vanilla
 * {@link Player#saveData()} is used. Main thread only.
 */
public class InventorySaver {

    public static final String SKYBLOCK = "RoyalSkyblock";
    private static final String API = "com.mystipixel.royalskyblock.api.RoyalSkyblockApi";

    private final Logger logger;
    private final Function<String, Plugin> plugins;
    // the RoyalSkyblock instance the method was looked up on; a reload or plugman swap brings a new one
    private Plugin resolvedFor;
    private Method savePlayerNow;
    private boolean warned;

    public InventorySaver(Logger logger) {
        this(logger, name -> Bukkit.getPluginManager().getPlugin(name));
    }

    // plugins looks a plugin up by name; tests pass their own
    InventorySaver(Logger logger, Function<String, Plugin> plugins) {
        this.logger = logger;
        this.plugins = plugins;
    }

    /** Persist the player's current inventory now. Never throws. */
    public void save(Player player) {
        if (player == null) {
            return;
        }
        if (!saveThroughSkyblock(player.getUniqueId())) {
            saveVanilla(player);
        }
    }

    // true when RoyalSkyblock took the save; false sends it to the vanilla file
    private boolean saveThroughSkyblock(UUID player) {
        try {
            Plugin skyblock = plugins.apply(SKYBLOCK);
            if (skyblock == null || !skyblock.isEnabled()) {
                return false;
            }
            if (skyblock != resolvedFor) {
                resolvedFor = skyblock;
                savePlayerNow = null;
                Class<?> api = Class.forName(API, true, skyblock.getClass().getClassLoader());
                savePlayerNow = api.getMethod("savePlayerNow", UUID.class);
            }
            if (savePlayerNow == null) {
                return false; // lookup failed on this instance, already reported
            }
            return Boolean.TRUE.equals(savePlayerNow.invoke(null, player));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError t) {
            if (!warned) {
                warned = true;
                logger.log(Level.WARNING, "Could not save a player's RoyalSkyblock profile after a bazaar trade;"
                        + " until the next autosave a crash could undo trades. Using the vanilla player file instead.", t);
            }
            return false;
        }
    }

    private void saveVanilla(Player player) {
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Could not save " + player.getName() + "'s player data after a bazaar trade.", e);
        }
    }
}
