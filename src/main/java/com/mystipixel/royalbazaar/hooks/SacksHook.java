package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.service.Sacks;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/** RoyalSacks' {@code SacksApi}, reached by reflection so RoyalBazaar runs without it. */
public final class SacksHook implements Sacks {

    private static final String SACKS = "RoyalSacks";
    private static final String API = "com.mystipixel.royalsacks.api.SacksApi";

    private record Api(Plugin plugin, Method scope, Method itemId, Method amount, Method room, Method take,
                       Method putBack) {
    }

    private final Function<String, ItemStack> samples;
    private final Logger logger;
    private Api api;
    private Plugin tooOld;

    /** @param samples makes one of a bazaar item, or null when it can't */
    public SacksHook(Function<String, ItemStack> samples, Logger logger) {
        this.samples = samples;
        this.logger = logger;
    }

    @Override
    public Stored stored(Player player, Collection<String> ids) {
        Api found = resolve();
        if (found == null) {
            return Stored.NOTHING;
        }
        try {
            String scope = (String) found.scope().invoke(null, player);
            if (scope == null) {
                return Stored.NOTHING;
            }
            Map<String, String> sackItems = new LinkedHashMap<>();
            Map<String, Long> amounts = new LinkedHashMap<>();
            Set<String> seen = new HashSet<>();
            for (String id : ids) {
                ItemStack sample = samples.apply(id);
                String sackItem = sample == null ? null : (String) found.itemId().invoke(null, sample);
                // no room known also means the player may not use that sack
                if (sackItem == null || (long) found.room().invoke(null, player, sackItem) < 0) {
                    continue;
                }
                long amount = (long) found.amount().invoke(null, player, sackItem);
                if (amount > 0 && seen.add(sackItem)) {
                    sackItems.put(id, sackItem);
                    amounts.put(id, amount);
                }
            }
            return new Held(found, player, scope, sackItems, amounts);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logger.log(Level.WARNING, "Could not read the sacks of " + player.getName() + " from RoyalSacks", e);
            return Stored.NOTHING;
        }
    }

    // bound to the sacks of the profile the player was on, wherever they are when an answer comes
    private record Held(Api api, Player player, String scope, Map<String, String> sackItems,
                        Map<String, Long> amounts) implements Stored {

        @Override
        @SuppressWarnings("unchecked")
        public CompletableFuture<Boolean> take(String id, long amount) {
            try {
                return (CompletableFuture<Boolean>) api.take().invoke(null, player, scope, sackItems.get(id), amount);
            } catch (ReflectiveOperationException e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        @Override
        public void giveBack(String id, long amount) {
            if (!api.plugin().isEnabled()) {
                throw new IllegalStateException("RoyalSacks is not running");     // it would ignore the call
            }
            try {
                api.putBack().invoke(null, player.getUniqueId(), scope, sackItems.get(id), amount);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("RoyalSacks did not take the items back", e);
            }
        }
    }

    private Api resolve() {
        Plugin sacks = Bukkit.getPluginManager().getPlugin(SACKS);
        if (sacks == null || !sacks.isEnabled() || sacks == tooOld) {
            return null;
        }
        if (api == null || api.plugin() != sacks) {
            try {
                Class<?> type = Class.forName(API, true, sacks.getClass().getClassLoader());
                api = new Api(sacks, type.getMethod("scope", Player.class), type.getMethod("itemId", ItemStack.class),
                        type.getMethod("amount", Player.class, String.class),
                        type.getMethod("room", Player.class, String.class),
                        type.getMethod("takeDirect", Player.class, String.class, String.class, long.class),
                        type.getMethod("putBack", UUID.class, String.class, String.class, long.class));
            } catch (ReflectiveOperationException | LinkageError e) {
                tooOld = sacks;
                logger.warning("This RoyalSacks can't sell through Sell All; update it to include sacks.");
                return null;
            }
        }
        return api;
    }
}
