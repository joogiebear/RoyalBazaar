package com.mystipixel.royalbazaar.service;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Hands back items kept for a seller whose refused sale finished after they left or died. With RoyalSkyblock the profile
 * is still loading here, and {@link com.mystipixel.royalbazaar.hooks.SkyblockProfiles} does it once it has.
 */
public final class ReturnsListener implements Listener {

    private final BazaarService service;

    public ReturnsListener(BazaarService service) {
        this.service = service;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        service.deliverReturns(event.getPlayer());
    }

    @EventHandler
    public void onRespawn(PlayerPostRespawnEvent event) {
        service.deliverReturns(event.getPlayer());
    }
}
