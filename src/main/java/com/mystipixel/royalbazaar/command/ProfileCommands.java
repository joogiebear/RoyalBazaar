package com.mystipixel.royalbazaar.command;

import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * What staff do when RoyalSkyblock was added or removed: {@code old-data [player]}, {@code skyblock-removed
 * [confirm]} and {@code hand-back <player> [profile]} of /bazaar admin.
 */
public final class ProfileCommands {

    static final List<String> NAMES = List.of("old-data", "skyblock-removed", "hand-back");
    private static final int LISTED = 50;

    private final Server server;
    private final ProfileScope scope;
    private final BazaarDatabase database;
    private final DbExecutor db;
    private final MessageManager messages;
    private final Logger logger;

    public ProfileCommands(Server server, ProfileScope scope, BazaarDatabase database, DbExecutor db,
                           MessageManager messages, Logger logger) {
        this.server = server;
        this.scope = scope;
        this.database = database;
        this.db = db;
        this.messages = messages;
        this.logger = logger;
    }

    /** {@code args} start with one of {@link #NAMES}; false when they don't. */
    boolean run(CommandSender sender, String... args) {
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "old-data" -> {
                if (args.length > 1) {
                    moveOldData(sender, args[1]);
                } else {
                    listOldData(sender);
                }
            }
            case "skyblock-removed" -> removed(sender, args.length > 1 && args[1].equalsIgnoreCase("confirm"));
            case "hand-back" -> {
                if (args.length < 2) {
                    messages.send(sender, "profiles.hand-back-usage", "&cUsage: /bazaar admin hand-back <player> [profile]");
                } else {
                    handBack(sender, args[1], args.length > 2 ? args[2] : null);
                }
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void listOldData(CommandSender sender) {
        scope.oldData(LISTED).whenCompleteAsync((players, failure) -> {
            if (failure != null) {
                failed(sender);
            } else if (players.isEmpty()) {
                messages.send(sender, "profiles.old-data-none", "&7Nobody has bazaar orders or items from before RoyalSkyblock.");
            } else {
                messages.send(sender, "profiles.old-data-list", "&eWith bazaar orders or items from before RoyalSkyblock:"
                                + " &f{players}&e. Move them with /bazaar admin old-data <player>.",
                        Map.of("players", players.stream().map(this::name).collect(Collectors.joining(", "))));
            }
        }, db.mainThread());
    }

    private void moveOldData(CommandSender sender, String typed) {
        OfflinePlayer who = known(sender, typed);
        if (who != null) {
            scope.moveOldData(who.getUniqueId()).whenComplete((outcome, failure) ->
                    tell(sender, failure == null ? outcome : ProfileScope.Outcome.FAILED, name(who.getUniqueId())));
        }
    }

    private void removed(CommandSender sender, boolean confirmed) {
        if (!confirmed) {
            messages.send(sender, "profiles.removed-explain", "&eOnly if RoyalSkyblock was removed for good: with"
                    + " /bazaar admin skyblock-removed confirm and a restart, players trade without profiles, in every"
                    + " Royal plugin. What was on profiles stays stored; give it back with /bazaar admin hand-back.");
            return;
        }
        try {
            if (scope.confirmRemoval(sender.getName())) {
                messages.send(sender, "profiles.removed-confirmed", "&aNoted. Restart the server to trade without profiles.");
            } else {
                messages.send(sender, "profiles.removed-still-here", "&cRoyalSkyblock is still on this server.");
            }
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Could not note that RoyalSkyblock was removed", e);
            failed(sender);
        }
    }

    private void handBack(CommandSender sender, String typed, String typedProfile) {
        OfflinePlayer who = known(sender, typed);
        if (who == null) {
            return;
        }
        UUID player = who.getUniqueId();
        UUID profile = null;
        try {
            profile = typedProfile == null ? null : UUID.fromString(typedProfile);
        } catch (IllegalArgumentException notAnId) {
            // shows which there are
        }
        if (profile != null) {
            scope.handBack(player, profile).whenComplete((outcome, failure) ->
                    tell(sender, failure == null ? outcome : ProfileScope.Outcome.FAILED, name(player)));
            return;
        }
        db.submit("list profiles of " + player, () -> database.profilesWithThings(player)).whenCompleteAsync((found, failure) -> {
            if (failure != null) {
                failed(sender);
            } else if (found.isEmpty()) {
                tell(sender, ProfileScope.Outcome.NOTHING_THERE, name(player));
            } else {
                messages.send(sender, "profiles.hand-back-list", "&e{player} has bazaar orders or items on these profiles: &f{profiles}",
                        Map.of("player", name(player), "profiles", found.stream().map(UUID::toString)
                                .collect(Collectors.joining(", "))));
            }
        }, db.mainThread());
    }

    private void tell(CommandSender sender, ProfileScope.Outcome outcome, String player) {
        Map<String, String> who = Map.of("player", player);
        switch (outcome) {
            case MOVED -> messages.send(sender, "profiles.outcome.moved", "&aMoved the bazaar orders and items of {player}.", who);
            case NOTHING_THERE -> messages.send(sender, "profiles.outcome.nothing", "&7{player} has nothing there to move.", who);
            case NO_PROFILE_FOR_IT -> messages.send(sender, "profiles.outcome.no-profile",
                    "&c{player} owns no profile that can get them. They never go onto an Ironman profile.", who);
            case BUSY -> messages.send(sender, "profiles.outcome.busy", "&cSomething of {player} is being saved. Try again in a moment.", who);
            case ON_ANOTHER_SERVER -> messages.send(sender, "profiles.outcome.elsewhere", "&c{player} is on another server right now.", who);
            case NOT_NOW -> messages.send(sender, "profiles.outcome.not-now", "&cNot possible now: old-data needs RoyalSkyblock"
                    + " to run, and hand-back needs it to be removed for good.");
            case FAILED -> failed(sender);
        }
    }

    private void failed(CommandSender sender) {
        messages.send(sender, "profiles.outcome.failed", "&cThat did not work. The console says why.");
    }

    private OfflinePlayer known(CommandSender sender, String typed) {
        Player online = server.getPlayerExact(typed);
        OfflinePlayer who = online != null ? online : server.getOfflinePlayerIfCached(typed);
        if (who == null) {
            try {
                // the list shows an id for somebody whose name isn't known here
                who = server.getOfflinePlayer(UUID.fromString(typed));
            } catch (IllegalArgumentException notAnId) {
                messages.send(sender, "history.unknown-player", "&cNo player called {player} has been here.", Map.of("player", typed));
            }
        }
        return who;
    }

    private String name(UUID player) {
        String name = server.getOfflinePlayer(player).getName();
        return name == null ? player.toString() : name;
    }
}
