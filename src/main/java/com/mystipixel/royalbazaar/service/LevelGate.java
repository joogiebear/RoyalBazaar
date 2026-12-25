package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.hooks.LevelsHook;
import com.mystipixel.royalbazaar.message.MessageManager;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.function.IntSupplier;
import java.util.function.ToIntFunction;

/** Keeps players below {@code trading.min-level} out of the Bazaar, and tells them why. Main thread. */
public final class LevelGate {

    private final IntSupplier minLevel;
    private final ToIntFunction<Player> levels;
    private final MessageManager messages;

    /** @param levels the player's level as {@link LevelsHook#level} answers it */
    public LevelGate(IntSupplier minLevel, ToIntFunction<Player> levels, MessageManager messages) {
        this.minLevel = minLevel;
        this.levels = levels;
        this.messages = messages;
    }

    public boolean allows(Player player) {
        int needed = minLevel.getAsInt();
        if (needed <= 0 || player.hasPermission("royalbazaar.admin")) {
            return true;
        }
        int level = levels.applyAsInt(player);
        if (level == LevelsHook.ABSENT || level >= needed) {
            return true;
        }
        if (level == LevelsHook.LOADING) {
            messages.send(player, "level-loading", "&eYour level has not loaded yet. Try again in a moment, and tell staff if this stays.");
        } else {
            messages.send(player, "level-too-low", "&cYou need level {level} to use the bazaar. You are level {current}.",
                    Map.of("level", String.valueOf(needed), "current", String.valueOf(level)));
        }
        return false;
    }
}
