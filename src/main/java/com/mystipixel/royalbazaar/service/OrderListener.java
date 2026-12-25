package com.mystipixel.royalbazaar.service;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Tells {@link OrderService} when players come and go. With RoyalSkyblock the profile is still loading on join, and
 * {@link com.mystipixel.royalbazaar.hooks.SkyblockProfiles} tells once it has.
 */
public final class OrderListener implements Listener {

    private final OrderService orders;

    public OrderListener(OrderService orders) {
        this.orders = orders;
    }

    // first, so the purse is read before other plugins pay someone for joining
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        orders.loaded(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        orders.left(event.getPlayer().getUniqueId());
    }
}
