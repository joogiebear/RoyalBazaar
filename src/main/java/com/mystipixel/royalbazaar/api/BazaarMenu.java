package com.mystipixel.royalbazaar.api;

import org.bukkit.entity.Player;

/**
 * Menus another plugin draws in place of the Bazaar's own. Register one implementation with Bukkit's
 * {@code ServicesManager}; RoyalBazaar asks it each time the command runs, on the main thread after the
 * permission check, and opens its own menu (or the admin usage) when the answer is {@code false}. Build the
 * menus with {@link BazaarMarket}.
 */
public interface BazaarMenu {

    /** {@code /bazaar}; {@code category} is the id of the category asked for, or null for the default one. */
    boolean open(Player player, String category);

    /** {@code /bazaar admin} without arguments. */
    boolean openAdmin(Player player);
}
