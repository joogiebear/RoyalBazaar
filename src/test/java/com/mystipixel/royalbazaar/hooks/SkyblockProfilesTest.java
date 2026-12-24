package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.service.BazaarService;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SkyblockProfilesTest {

    // the parts of RoyalSkyblock's events that are read, all on one class
    public static class Fired extends Event {
        private final Player player;
        private final UUID one;
        private final UUID two;
        private final boolean forced;
        boolean cancelled;
        String denied;

        Fired(Player player, UUID one, UUID two, boolean forced) {
            this.player = player;
            this.one = one;
            this.two = two;
            this.forced = forced;
        }

        public Player getPlayer() { return player; }
        public UUID getFromProfile() { return one; }
        public UUID getToProfile() { return two; }
        public UUID getProfileId() { return one; }
        public UUID getFormerMember() { return two; }
        public boolean isForced() { return forced; }
        public void setCancelled(boolean cancel) { cancelled = cancel; }
        public void setDenyMessage(String text) { denied = text; }

        @Override
        public HandlerList getHandlers() { return new HandlerList(); }
    }

    private final BazaarService service = mock(BazaarService.class);
    private final MessageManager messages = mock(MessageManager.class);
    private final PluginManager plugins = mock(PluginManager.class);
    private final Player player = mock(Player.class);
    private final UUID id = UUID.randomUUID();
    private SkyblockProfiles profiles;

    @BeforeEach
    void setup() {
        Plugin plugin = mock(Plugin.class);
        Server server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("SkyblockProfilesTest"));
        when(server.getPluginManager()).thenReturn(plugins);
        when(player.getUniqueId()).thenReturn(id);
        when(messages.get(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        profiles = new SkyblockProfiles(plugin, service, messages);
    }

    @Test
    void aSwitchWaitsForATradeUnlessItIsForced() {
        Fired idle = new Fired(player, null, null, false);
        profiles.preSwitch(idle);
        assertFalse(idle.cancelled);

        when(service.trading(id)).thenReturn(true);
        Fired trading = new Fired(player, null, null, false);
        profiles.preSwitch(trading);
        assertTrue(trading.cancelled);
        assertNotNull(trading.denied);

        Fired forced = new Fired(player, null, null, true);
        profiles.preSwitch(forced);
        assertFalse(forced.cancelled);
    }

    @Test
    void whatIsKeptFollowsAFormerCoopMembersThings() {
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        profiles.payout(new Fired(player, one, two, false));
        verify(service).moveReturns(id, one, player, two);
        profiles.claim(new Fired(player, one, two, false));
        verify(service).moveReturns(two, one, player, one);
        profiles.switched(new Fired(player, one, two, false));
        verify(service).deliverReturns(player);
    }

    @Test
    void anInstalledRoyalSkyblockCountsBeforeItIsEnabled() {
        assertFalse(profiles.used());
        when(plugins.getPlugin(SkyblockGate.SKYBLOCK)).thenReturn(mock(Plugin.class));
        assertTrue(profiles.used());
        assertNull(profiles.active(id));
    }

    @Test
    void aRoyalSkyblockWithoutTheProfileLookupIsIgnored() {
        Plugin old = mock(Plugin.class);
        when(old.isEnabled()).thenReturn(true);
        when(plugins.getPlugin(SkyblockGate.SKYBLOCK)).thenReturn(old);
        profiles.registerIfEnabled(old);
        assertFalse(profiles.used());
    }
}
