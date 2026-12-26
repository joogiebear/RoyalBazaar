package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.storage.Tx;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Orders, and items and coins kept for a player, as things that belong to a profile. Without RoyalSkyblock their
 * profile is null. Logged trades are records: they stay when a profile is deleted, since the volumes count them,
 * and only go along when a coop member leaves with their own things.
 */
public final class ProfileThings implements ProfileRows {

    private final BazaarDatabase database;
    private final Logger logger;
    // hand-overs this start of the server began: it settles those itself
    private final String run;
    private final String server;
    // an older one was cut off, and its server may be gone for good
    private static final long RECENT_MS = 10 * 60_000;

    public ProfileThings(BazaarDatabase database, String run, String server, Logger logger) {
        this.database = database;
        this.run = run;
        this.server = server;
        this.logger = logger;
    }

    private static UUID profile(ProfileKey key) {
        return key.scope() == null ? null : UUID.fromString(key.scope());
    }

    @Override
    public List<String> tables() {
        return List.of("rb_orders", "rb_order_items", "rb_order_moves", "rb_returns", "rb_trade_moves",
                "rb_trade_checks");
    }

    @Override
    public boolean anyProfileRows(Connection connection) throws SQLException {
        return !database.profilesWithThings(connection, null, 1).isEmpty();
    }

    @Override
    public boolean hasRows(Connection connection, ProfileKey key) throws SQLException {
        String where = " WHERE player = ? AND " + OrderStore.sameProfile(profile(key));
        for (String table : List.of("rb_orders", "rb_returns", "rb_trade_moves", "rb_trade_checks")) {
            try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM " + table + where + " LIMIT 1")) {
                OrderStore.bindOwner(ps, 1, key.player(), profile(key));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Override
    public List<UUID> playersWithOldRows(Connection connection, int limit) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("SELECT player FROM rb_orders WHERE profile IS NULL"
                + " UNION SELECT player FROM rb_returns WHERE profile IS NULL"
                + " UNION SELECT player FROM rb_trade_moves WHERE profile IS NULL"
                + " UNION SELECT player FROM rb_trade_checks WHERE profile IS NULL LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(UUID.fromString(rs.getString(1)));
                }
            }
        }
        return out;
    }

    @Override
    public void move(Tx tx, ProfileKey from, ProfileKey to, Why why) throws SQLException {
        List<OrderStore.OpenMove> open = OrderStore.transfer(tx, from.player(), profile(from), to.player(), profile(to));
        reassign(tx, "rb_returns", from, to);
        reassign(tx, "rb_trade_checks", from, to);
        cutOff(tx, from, to);
        reassign(tx, "rb_trade_moves", from, to);
        if (why == Why.COOP_PAYOUT) {
            reassign(tx, "rb_transactions", from, to);
        }
        for (OrderStore.OpenMove move : open) {
            if (!move.run().equals(run)) {
                logger.severe("The hand-over " + move.id() + " of a bazaar order of " + from.player()
                        + " had not finished when the order changed profile, so it can't be told whether it happened. The order"
                        + " now belongs to " + to.player() + (to.scope() == null ? "" : " on profile " + to.scope())
                        + ". Compare with what they have, then use /bazaar admin order-settle "
                        + move.id() + " done, or undo if it did not happen.");
            }
        }
    }

    // The inventory that could tell is not loaded for this owner any more. Rare: the player has to change profile
    // before the first join after the server went down in the middle of a trade.
    private void cutOff(Tx tx, ProfileKey from, ProfileKey to) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT id, side, quantity, item_id, coins"
                + " FROM rb_trade_moves WHERE run <> ? AND player = ? AND " + OrderStore.sameProfile(profile(from)))) {
            ps.setString(1, run);
            OrderStore.bindOwner(ps, 2, from.player(), profile(from));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                    boolean buy = rs.getInt(2) == 0;
                    logger.severe("A bazaar trade of " + from.player() + " had not finished when their profile changed hands: "
                            + (rs.getString(4).equals(TradeStore.KEPT) ? (buy ? "taking " : "paying ")
                            : (buy ? "buying " : "selling ") + rs.getLong(3) + " " + rs.getString(4) + " for ")
                            + rs.getDouble(5) + " coins. Compare with what " + to.player() + " has now.");
                }
            }
        }
        TradeStore.delete(tx, ids);
    }

    private static void reassign(Tx tx, String table, ProfileKey from, ProfileKey to) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE " + table
                + " SET player = ?, profile = ? WHERE player = ? AND " + OrderStore.sameProfile(profile(from)))) {
            ps.setString(1, to.player().toString());
            OrderStore.setProfile(ps, 2, profile(to));
            OrderStore.bindOwner(ps, 3, from.player(), profile(from));
            ps.executeUpdate();
        }
    }

    @Override
    public boolean openElsewhere(UUID player) throws SQLException {
        long since = System.currentTimeMillis() - RECENT_MS;
        return database.orders().movingElsewhere(server, player, since) || database.trades().openElsewhere(server, player, since);
    }

    @Override
    public void delete(Tx tx, ProfileKey key) throws SQLException {
        OrderStore.deleteAll(tx, key.player(), profile(key));
        for (String table : List.of("rb_returns", "rb_trade_moves", "rb_trade_checks")) {
            try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM " + table + " WHERE player = ? AND "
                    + OrderStore.sameProfile(profile(key)))) {
                OrderStore.bindOwner(ps, 1, key.player(), profile(key));
                ps.executeUpdate();
            }
        }
    }
}
