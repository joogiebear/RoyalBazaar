package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.Profiles;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * RoyalSkyblock's profiles, each with an inventory of its own. Reached by reflection and by event class name, so
 * RoyalBazaar runs without it. A RoyalSkyblock too old to tell the active profile counts as none.
 *
 * <ul>
 *   <li>{@code ProfilePreSwitchEvent}: a trade still going through holds up a switch the player asked for.</li>
 *   <li>{@code ProfileSwitchEvent}, also sent on join once the profile has loaded: kept items are handed back.</li>
 *   <li>{@code CoopPayoutEvent} and {@code CoopForfeitClaimEvent}: items kept for a former coop member go where
 *       the rest of their things go.</li>
 * </ul>
 */
public final class SkyblockProfiles implements Profiles, Listener {

    private static final String API = "com.mystipixel.royalskyblock.api.";

    private final Plugin plugin;
    private final BazaarService service;
    private final MessageManager messages;
    private final Logger logger;
    // set only when both the lookup and the switch event work, since items kept for a profile wait for that event
    private Plugin skyblock;
    private Method activeProfileId;
    private boolean tooOld;

    public SkyblockProfiles(Plugin plugin, BazaarService service, MessageManager messages) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
        this.logger = plugin.getLogger();
    }

    /** Follows RoyalSkyblock if it is enabled now. */
    public void registerIfEnabled(Plugin found) {
        if (found != null && found.isEnabled()) {
            register(found);
        }
    }

    @EventHandler
    public void onEnable(PluginEnableEvent event) {
        if (SkyblockGate.SKYBLOCK.equals(event.getPlugin().getName())) {
            register(event.getPlugin());
        }
    }

    private void register(Plugin found) {
        ClassLoader loader = found.getClass().getClassLoader();
        skyblock = null;
        tooOld = true;
        try {
            activeProfileId = Class.forName(API + "RoyalSkyblockApi", true, loader)
                    .getMethod("activeProfileId", UUID.class);
        } catch (ReflectiveOperationException | LinkageError older) {
            logger.info("This RoyalSkyblock can't tell which profile a player is on; update it so items from a"
                    + " refused sale always go back to the profile they came from.");
            return;
        }
        if (!hook(loader, "ProfileSwitchEvent", EventPriority.MONITOR, this::switched)) {
            return;
        }
        hook(loader, "ProfilePreSwitchEvent", EventPriority.HIGH, this::preSwitch);
        hook(loader, "CoopPayoutEvent", EventPriority.MONITOR, this::payout);
        hook(loader, "CoopForfeitClaimEvent", EventPriority.MONITOR, this::claim);
        skyblock = found;
        tooOld = false;
    }

    private boolean hook(ClassLoader loader, String name, EventPriority priority, Consumer<Event> handler) {
        Class<? extends Event> type;
        try {
            type = Class.forName(API + name, false, loader).asSubclass(Event.class);
        } catch (ClassNotFoundException | ClassCastException | LinkageError absent) {
            return false;
        }
        plugin.getServer().getPluginManager().registerEvent(type, this, priority, (listener, event) -> {
            if (!type.isInstance(event)) {
                return;
            }
            try {
                handler.accept(event);
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "RoyalSkyblock's " + name + " could not be handled", e);
            }
        }, plugin, true);
        return true;
    }

    @Override
    public boolean used() {
        // also while it is not enabled: an inventory handed out then may not be the player's profile's
        return !tooOld && plugin.getServer().getPluginManager().getPlugin(SkyblockGate.SKYBLOCK) != null;
    }

    @Override
    public UUID active(UUID player) {
        if (skyblock == null || !skyblock.isEnabled()) {
            return null;
        }
        try {
            return (UUID) activeProfileId.invoke(null, player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logger.log(Level.WARNING, "Could not ask RoyalSkyblock for the profile of " + player, e);
            return null;
        }
    }

    void switched(Event event) {
        Player player = get(event, "getPlayer", Player.class);
        if (player != null) {
            service.deliverReturns(player);
        }
    }

    // the trade's items and money belong to the profile being left
    void preSwitch(Event event) {
        Player player = get(event, "getPlayer", Player.class);
        if (player == null || Boolean.TRUE.equals(get(event, "isForced", Boolean.class))
                || !service.trading(player.getUniqueId())) {
            return;
        }
        try {
            event.getClass().getMethod("setCancelled", boolean.class).invoke(event, true);
            event.getClass().getMethod("setDenyMessage", String.class).invoke(event,
                    messages.get("trade.reasons.busy", "Your last trade is still going through."));
        } catch (ReflectiveOperationException e) {
            logger.log(Level.WARNING, "Could not hold up a profile switch during a bazaar trade", e);
        }
    }

    void payout(Event event) {
        Player player = get(event, "getPlayer", Player.class);
        UUID from = get(event, "getFromProfile", UUID.class);
        UUID to = get(event, "getToProfile", UUID.class);
        if (player != null && from != null && to != null) {
            service.moveReturns(player.getUniqueId(), from, player, to);
        }
    }

    void claim(Event event) {
        Player player = get(event, "getPlayer", Player.class);
        UUID profile = get(event, "getProfileId", UUID.class);
        UUID former = get(event, "getFormerMember", UUID.class);
        if (player != null && profile != null && former != null) {
            service.moveReturns(former, profile, player, profile);
        }
    }

    private <T> T get(Event event, String getter, Class<T> type) {
        try {
            Object value = event.getClass().getMethod(getter).invoke(event);
            return type.isInstance(value) ? type.cast(value) : null;
        } catch (ReflectiveOperationException e) {
            logger.log(Level.WARNING, "Could not read " + getter + " of " + event.getEventName(), e);
            return null;
        }
    }
}
