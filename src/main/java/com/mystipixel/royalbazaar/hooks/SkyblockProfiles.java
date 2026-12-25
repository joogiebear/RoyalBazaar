package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.OrderService;
import com.mystipixel.royalbazaar.service.Profiles;
import com.mystipixel.royalbazaar.service.SavedNotes;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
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
 *       the rest of their things go, and so do their orders.</li>
 *   <li>{@code ProfileDeleteEvent} and {@code CoopForfeitExpireEvent}: orders of a profile that is gone go too.</li>
 * </ul>
 *
 * <p>Also where {@link SavedNotes} are kept: with the profile, or in the player's own file on a server without
 * RoyalSkyblock.
 */
public final class SkyblockProfiles implements Profiles, SavedNotes, Listener {

    private static final String API = "com.mystipixel.royalskyblock.api.";
    private static final String NOTE = "royalbazaar:orders";
    private static final NamespacedKey NOTE_KEY = Objects.requireNonNull(NamespacedKey.fromString(NOTE));

    private final Plugin plugin;
    private final BazaarService service;
    private final MessageManager messages;
    private final Logger logger;
    // set only when both the lookup and the switch event work, since items kept for a profile wait for that event
    private Plugin skyblock;
    private Method activeProfileId;
    private boolean tooOld;
    // null on a RoyalSkyblock from before profile notes
    private Method readNote;
    private Method writeNote;
    private OrderService orders;

    public SkyblockProfiles(Plugin plugin, BazaarService service, MessageManager messages) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
        this.logger = plugin.getLogger();
    }

    /** Told about changes of profile. Set once in onEnable. */
    public void orders(OrderService service) {
        this.orders = service;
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
        readNote = null;
        writeNote = null;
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
        // the note and the purse are read before other plugins pay a player who just arrived
        hook(loader, "ProfileSwitchEvent", EventPriority.LOWEST, this::loaded);
        hook(loader, "ProfileDeleteEvent", EventPriority.MONITOR, this::deleted);
        hook(loader, "CoopForfeitExpireEvent", EventPriority.MONITOR, this::expired);
        hook(loader, "ProfilePreSwitchEvent", EventPriority.HIGH, this::preSwitch);
        hook(loader, "CoopPayoutEvent", EventPriority.MONITOR, this::payout);
        hook(loader, "CoopForfeitClaimEvent", EventPriority.MONITOR, this::claim);
        try {
            Class<?> api = activeProfileId.getDeclaringClass();
            writeNote = api.getMethod("setProfileNote", UUID.class, String.class, String.class);
            readNote = api.getMethod("profileNote", UUID.class, String.class);
        } catch (ReflectiveOperationException | LinkageError older) {
            readNote = null;
        }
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

    private boolean installed() {
        return plugin.getServer().getPluginManager().getPlugin(SkyblockGate.SKYBLOCK) != null;
    }

    @Override
    public boolean supported() {
        return readNote != null || !installed();
    }

    // with RoyalSkyblock the inventory doesn't come from the player's own file, so neither may the note
    @Override
    public String read(UUID player) {
        if (installed()) {
            return readNote != null && active(player) != null && call(readNote, player, NOTE) instanceof String note
                    ? note : null;
        }
        Player online = plugin.getServer().getPlayer(player);
        return online == null ? null
                : online.getPersistentDataContainer().getOrDefault(NOTE_KEY, PersistentDataType.STRING, "");
    }

    @Override
    public boolean write(UUID player, String note) {
        if (installed()) {
            return readNote != null && active(player) != null && Boolean.TRUE.equals(call(writeNote, player, NOTE, note));
        }
        Player online = plugin.getServer().getPlayer(player);
        if (online == null) {
            return false;
        }
        if (note.isEmpty()) {
            online.getPersistentDataContainer().remove(NOTE_KEY);
        } else {
            online.getPersistentDataContainer().set(NOTE_KEY, PersistentDataType.STRING, note);
        }
        return true;
    }

    private Object call(Method method, Object... args) {
        try {
            return method.invoke(null, args);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logger.log(Level.WARNING, "RoyalSkyblock could not answer " + method.getName(), e);
            return null;
        }
    }

    void loaded(Event event) {
        Player player = get(event, "getPlayer", Player.class);
        if (player != null && orders != null) {
            orders.loaded(player);
        }
    }

    void deleted(Event event) {
        UUID profile = get(event, "getProfileId", UUID.class);
        Collection<?> former = get(event, "getFormerMembers", Collection.class);
        // without the list nobody can say whose orders must stay
        if (profile != null && former != null && orders != null) {
            Set<UUID> keep = new HashSet<>();
            former.forEach(member -> keep.add((UUID) member));
            orders.profileDeleted(profile, keep);
        }
    }

    void expired(Event event) {
        UUID profile = get(event, "getProfileId", UUID.class);
        UUID former = get(event, "getFormerMember", UUID.class);
        if (profile != null && former != null && orders != null) {
            orders.forfeited(profile, former);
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
                || !service.trading(player.getUniqueId()) && (orders == null || !orders.holds(player.getUniqueId()))) {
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
            if (orders != null) {
                orders.moved(player.getUniqueId(), from, player.getUniqueId(), to);
            }
        }
    }

    void claim(Event event) {
        Player player = get(event, "getPlayer", Player.class);
        UUID profile = get(event, "getProfileId", UUID.class);
        UUID former = get(event, "getFormerMember", UUID.class);
        if (player != null && profile != null && former != null) {
            service.moveReturns(former, profile, player, profile);
            if (orders != null) {
                orders.moved(former, profile, player.getUniqueId(), profile);
            }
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
