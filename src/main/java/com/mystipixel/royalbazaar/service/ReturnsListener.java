package com.mystipixel.royalbazaar.service;

import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/** Hands back items kept for a seller whose refused sale finished after they left. */
public final class ReturnsListener implements Listener {

    private final BazaarService service;

    public ReturnsListener(BazaarService service) {
        this.service = service;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        service.deliverReturns(event.getPlayer());
    }
}
