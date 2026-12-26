package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.ProfileThings;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.OrderService;
import com.mystipixel.royalbazaar.service.Profiles;
import com.mystipixel.royalbazaar.service.SavedNotes;
import com.mystipixel.royalcommon.hooks.RoyalSkyblockHook;
import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileListener;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Whose orders, items and coins are whose: the profile a player is on where RoyalSkyblock runs, the player
 * everywhere else. {@link ProfileScope} decides which, and moves what belongs to a profile when coop members leave
 * or RoyalSkyblock comes or goes. While it can't tell, nothing is traded.
 *
 * <p>Also where {@link SavedNotes} are kept: with the profile, or in the player's own file on a server without
 * RoyalSkyblock.
 */
public final class SkyblockProfiles implements Profiles, SavedNotes, Listener {

    private static final String SWITCHED = "com.mystipixel.royalskyblock.api.ProfileSwitchEvent";
    private static final String NOTE = "royalbazaar:orders";
    private static final String TRADE_NOTE = "royalbazaar:trades";

    private final Plugin plugin;
    private final BazaarService service;
    private final MessageManager messages;
    private OrderService orders;
    private Consumer<Player> closeScreens = player -> { };
    private ProfileScope scope;

    public SkyblockProfiles(Plugin plugin, BazaarService service, MessageManager messages) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
    }

    /** What closes the menus and prompts of a player who changes profile. Set once in onEnable. */
    public void closeScreens(Consumer<Player> action) {
        this.closeScreens = action;
    }

    /**
     * Finds out whether this server has profiles, and starts listening. If this throws, nothing may be traded: call it
     * before anybody can.
     */
    public void start(OrderService orderService, BazaarDatabase database, DbExecutor db, String serverId)
            throws SQLException, IOException {
        start(orderService, database, db, serverId, ProfileScope.builder(plugin), new RoyalSkyblockHook(plugin));
        Plugin found = plugin.getServer().getPluginManager().getPlugin(SkyblockGate.SKYBLOCK);
        if (found != null && found.isEnabled()) {
            hookSwitch(found);
        }
    }

    void start(OrderService orderService, BazaarDatabase database, DbExecutor db, String serverId,
               ProfileScope.Builder builder, Skyblock skyblock) throws SQLException, IOException {
        this.orders = orderService;
        this.scope = builder.skyblock(new Watched(skyblock, orderService))
                .rows(new ProfileThings(database, orderService.run(), serverId, plugin.getLogger()), database.transactions(), db,
                        "rb", serverId)
                .listener(new FromScope()).build();
        scope.start();
    }

    /** For onDisable, before the database thread stops. */
    public void stop() {
        if (scope != null) {
            scope.stop();
        }
    }

    /** For staff commands. */
    public ProfileScope scope() {
        return scope;
    }

    @EventHandler
    public void onEnable(PluginEnableEvent event) {
        if (SkyblockGate.SKYBLOCK.equals(event.getPlugin().getName())) {
            hookSwitch(event.getPlugin());
        }
    }

    // On its own, before the helper hears of it: the note and the purse are read before other plugins pay a player
    // who just arrived.
    private void hookSwitch(Plugin skyblock) {
        Class<? extends Event> type;
        try {
            type = Class.forName(SWITCHED, false, skyblock.getClass().getClassLoader()).asSubclass(Event.class);
        } catch (ClassNotFoundException | ClassCastException | LinkageError tooOld) {
            return;     // the helper says so
        }
        plugin.getServer().getPluginManager().registerEvent(type, this, EventPriority.LOWEST, (listener, event) -> {
            if (!type.isInstance(event)) {
                return;
            }
            try {
                if (type.getMethod("getPlayer").invoke(event) instanceof Player player) {
                    entered(player);
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                plugin.getLogger().log(Level.WARNING, "A change of profile could not be handled", e);
            }
        }, plugin, true);
    }

    /** The player holds another inventory: that of a profile that just loaded. */
    void entered(Player player) {
        closeScreens.accept(player);
        orders.loaded(player);
    }

    private final class FromScope implements ProfileListener {

        @Override
        public void loaded(ProfileKey key, boolean join) {
            Player player = plugin.getServer().getPlayer(key.player());
            if (player != null) {
                service.deliverReturns(player);
            }
        }

        // the trade's items and money belong to the profile being left
        @Override
        public void beforeSwitch(Skyblock.BeforeSwitch event) {
            if (!event.forced() && (service.trading(event.player()) || orders.holds(event.player()))) {
                event.deny(messages.get("trade.reasons.busy", "Your last trade is still going through."));
            }
        }

        @Override
        public void oldDataWaits(UUID id) {
            Player player = plugin.getServer().getPlayer(id);
            if (player != null) {
                messages.send(player, "profiles.old-data-waits", "&eYou still have bazaar orders or items from before"
                        + " profiles. You get them once you have a profile of your own that isn't Ironman.");
            }
        }

        @Override
        public void oldDataMoved(ProfileKey to) {
            Player player = plugin.getServer().getPlayer(to.player());
            if (player != null && !to.equals(scope.now(to.player()).key())) {
                messages.send(player, "profiles.old-data-moved", "&eYour bazaar orders and items from before profiles are"
                        + " on your oldest profile.");
            }
        }
    }

    // ---- which profile

    @Override
    public boolean used() {
        return !scope.isPerPlayer();
    }

    @Override
    public UUID active(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return answer.mode() == ProfileAnswer.Mode.PER_PROFILE ? UUID.fromString(answer.key().scope()) : null;
    }

    @Override
    public UUID holding(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return answer.ready() || answer.reason().passing() ? scope.skyblock().activeProfile(player) : null;
    }

    @Override
    public boolean closed(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return !answer.ready() && !answer.reason().passing();
    }

    @Override
    public boolean notReady(UUID player) {
        return !scope.now(player).ready();
    }

    @Override
    public Owner whereNow(UUID player, UUID profile) {
        if (profile == null) {
            return new Owner(player, null);
        }
        ProfileKey now = scope.whereNow(ProfileKey.of(player, profile));
        return new Owner(now.player(), UUID.fromString(now.scope()));
    }

    @Override
    public boolean ironman(UUID player) {
        return scope.isIronman(player);
    }

    // ---- notes

    @Override
    public boolean supported() {
        return scope.skyblock().state() != Skyblock.State.TOO_OLD;
    }

    @Override
    public String read(UUID player) {
        return read(player, NOTE);
    }

    @Override
    public boolean write(UUID player, String note) {
        return write(player, NOTE, note);
    }

    /** The note of instant trades, apart from the one of orders. */
    public SavedNotes tradeNotes() {
        return new SavedNotes() {
            @Override
            public boolean supported() {
                return SkyblockProfiles.this.supported();
            }

            @Override
            public String read(UUID player) {
                return SkyblockProfiles.this.read(player, TRADE_NOTE);
            }

            @Override
            public boolean write(UUID player, String note) {
                return SkyblockProfiles.this.write(player, TRADE_NOTE, note);
            }
        };
    }

    // with RoyalSkyblock the inventory doesn't come from the player's own file, so neither may the note
    private String read(UUID player, String key) {
        if (used()) {
            return holding(player) == null ? null : scope.skyblock().note(player, key);
        }
        Player online = plugin.getServer().getPlayer(player);
        return online == null ? null
                : online.getPersistentDataContainer().getOrDefault(pdc(key), PersistentDataType.STRING, "");
    }

    private static NamespacedKey pdc(String key) {
        return Objects.requireNonNull(NamespacedKey.fromString(key));
    }

    private boolean write(UUID player, String key, String note) {
        if (used()) {
            return holding(player) != null && scope.skyblock().setNote(player, key, note);
        }
        Player online = plugin.getServer().getPlayer(player);
        if (online == null) {
            return false;
        }
        if (note.isEmpty()) {
            online.getPersistentDataContainer().remove(pdc(key));
        } else {
            online.getPersistentDataContainer().set(pdc(key), PersistentDataType.STRING, note);
        }
        return true;
    }

    /** RoyalSkyblock, with the orders told first when a coop member's things are about to be moved. */
    private record Watched(Skyblock skyblock, OrderService orders) implements Skyblock {

        @Override
        public State state() {
            return skyblock.state();
        }

        @Override
        public UUID activeProfile(UUID player) {
            return skyblock.activeProfile(player);
        }

        @Override
        public String gamemode(UUID player) {
            return skyblock.gamemode(player);
        }

        @Override
        public boolean featureBlocked(UUID player, String feature) {
            return skyblock.featureBlocked(player, feature);
        }

        @Override
        public CompletableFuture<List<SkyblockProfile>> profilesOf(UUID player) {
            return skyblock.profilesOf(player);
        }

        @Override
        public boolean setNote(UUID player, String key, String value) {
            return skyblock.setNote(player, key, value);
        }

        @Override
        public String note(UUID player, String key) {
            return skyblock.note(player, key);
        }

        @Override
        public Collection<UUID> online() {
            return skyblock.online();
        }

        @Override
        public void listen(Events events) {
            skyblock.listen(new WatchedEvents(events, orders));
        }

        @Override
        public void stopListening() {
            skyblock.stopListening();
        }
    }

    private record WatchedEvents(Skyblock.Events events, OrderService orders) implements Skyblock.Events {

        @Override
        public void started() {
            events.started();
        }

        @Override
        public void serverStarted() {
            events.serverStarted();
        }

        @Override
        public void stopped() {
            events.stopped();
        }

        @Override
        public void beforeSwitch(Skyblock.BeforeSwitch event) {
            events.beforeSwitch(event);
        }

        @Override
        public void switched(UUID player, UUID from, UUID to) {
            events.switched(player, from, to);
        }

        @Override
        public void created(UUID profile, UUID owner, String gamemode) {
            events.created(profile, owner, gamemode);
        }

        @Override
        public void deleted(UUID profile, UUID owner, Set<UUID> formerMembers) {
            events.deleted(profile, owner, formerMembers);
        }

        @Override
        public void memberJoined(UUID profile, UUID member) {
            events.memberJoined(profile, member);
        }

        @Override
        public void memberRemoved(UUID profile, UUID member, boolean forfeits) {
            events.memberRemoved(profile, member, forfeits);
        }

        @Override
        public void payout(UUID player, UUID from, UUID to) {
            orders.changingHands(player, from);
            events.payout(player, from, to);
        }

        @Override
        public void forfeitClaimed(UUID profile, UUID formerMember, UUID claimer) {
            orders.changingHands(formerMember, profile);
            events.forfeitClaimed(profile, formerMember, claimer);
        }

        @Override
        public void forfeitExpired(UUID profile, UUID formerMember) {
            events.forfeitExpired(profile, formerMember);
        }

        @Override
        public void quit(UUID player) {
            events.quit(player);
        }
    }
}
