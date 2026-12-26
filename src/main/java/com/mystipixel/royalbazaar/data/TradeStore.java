package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.Tx;
import com.mystipixel.royalcommon.storage.TxRunner;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Trades whose items and coins are not known to be saved yet ({@code rb_trade_moves}), and questions about them only
 * staff can answer ({@code rb_trade_checks}). A row is written together with the trade it is about.
 */
public final class TradeStore {

    /** Stands for the item where coins are of trades that are settled already. */
    public static final String KEPT = "trade";

    /** Where the items of a trade are: in the inventory, or in another plugin's storage. */
    public enum Items { INVENTORY, STORAGE_ASKED, STORAGE_TOOK }

    /** What is written down with a trade; {@code purse} is the player's coins before it. */
    public record Begin(String server, String run, double purse, Items items) {
    }

    /**
     * A trade not known to be saved.
     *
     * @param id the logged trade's
     * @param inInventory whether the inventory was found to have it, or null when nobody looked yet
     * @param unsure whether the purse changed in another way since, so it proves nothing
     * @param paid whether the coins have moved for certain, so only the items are open
     */
    public record Row(long id, UUID player, UUID profile, String server, String run, String itemId, TradeSide side,
                      long qty, double coins, double purse, Items items, Boolean inInventory, boolean unsure, boolean paid, long ts) {

        /** What the trade adds to the purse. */
        public double change() {
            return side == TradeSide.BUY ? -coins : coins;
        }
    }

    /**
     * A question for staff: did the coins move? {@code ifDone} is what the player is still to get if they did,
     * {@code ifNot} if they did not; below zero is to be taken. {@code trade} is the logged trade that is no trade if
     * they say no, or null.
     */
    public record Check(String id, UUID player, UUID profile, String server, long ts, String text, double ifDone,
                        double ifNot, Long trade) {
    }

    private final TxRunner db;

    TradeStore(TxRunner db) {
        this.db = db;
    }

    static void createTables(Connection c, Dialect dialect) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_trade_moves ("
                    + "id BIGINT PRIMARY KEY,"
                    + "player CHAR(36) NOT NULL,"
                    + "profile CHAR(36),"
                    + "server VARCHAR(64) NOT NULL,"
                    + "run CHAR(12) NOT NULL,"
                    + "item_id VARCHAR(96) NOT NULL,"
                    + "side TINYINT NOT NULL,"
                    + "quantity BIGINT NOT NULL,"
                    + "coins DOUBLE PRECISION NOT NULL,"
                    + "purse DOUBLE PRECISION NOT NULL,"
                    + "items TINYINT NOT NULL,"
                    + "in_inventory TINYINT,"
                    + "unsure TINYINT NOT NULL DEFAULT 0,"
                    + "paid TINYINT NOT NULL DEFAULT 0,"
                    // which price the trade moved, and by how much
                    + "state_id VARCHAR(96) NOT NULL,"
                    + "factor DOUBLE PRECISION NOT NULL,"
                    + "ts BIGINT NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_trade_checks ("
                    + "id CHAR(12) PRIMARY KEY,"
                    + "player CHAR(36) NOT NULL,"
                    + "profile CHAR(36),"
                    + "server VARCHAR(64) NOT NULL,"
                    + "ts BIGINT NOT NULL,"
                    + "text VARCHAR(500) NOT NULL,"
                    + "if_done DOUBLE PRECISION NOT NULL,"
                    + "if_not DOUBLE PRECISION NOT NULL,"
                    + "trade BIGINT)");
        }
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_trade_moves_player", "rb_trade_moves", "player");
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_trade_moves_state", "rb_trade_moves", "state_id");
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_trade_checks_player", "rb_trade_checks", "player");
    }

    static void insert(Tx tx, long id, UUID player, UUID profile, String itemId, TradeSide side, long qty, double coins,
                       Begin begin, String stateId, double factor, long now) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement("INSERT INTO rb_trade_moves (id, player, profile,"
                + " server, run, item_id, side, quantity, coins, purse, items, ts, state_id, factor)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, id);
            ps.setString(2, player.toString());
            ps.setString(3, profile == null ? null : profile.toString());
            ps.setString(4, begin.server());
            ps.setString(5, begin.run());
            ps.setString(6, itemId);
            ps.setInt(7, side == TradeSide.BUY ? 0 : 1);
            ps.setLong(8, qty);
            ps.setDouble(9, coins);
            ps.setDouble(10, begin.purse());
            ps.setInt(11, begin.items().ordinal());
            ps.setLong(12, now);
            ps.setString(13, stateId);
            ps.setDouble(14, factor);
            ps.executeUpdate();
        }
    }

    /** Returns how many of them were still there. */
    static int delete(Tx tx, Collection<Long> ids) throws SQLException {
        int gone = 0;
        try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_trade_moves WHERE id = ?")) {
            for (long id : ids) {
                ps.setLong(1, id);
                gone += ps.executeUpdate();
            }
        }
        return gone;
    }

    /** The trades are saved for good. */
    public void close(Collection<Long> ids) throws SQLException {
        db.inTransaction(tx -> delete(tx, ids));
    }

    /** The purse right before the coins move is another than when the trade began. */
    public void purse(long id, double purse) throws SQLException {
        db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_trade_moves SET purse = ? WHERE id = ?")) {
                ps.setDouble(1, purse);
                ps.setLong(2, id);
                return ps.executeUpdate();
            }
        });
    }

    /** The storage has removed the items and the price has moved; {@code purse} is what the player has now. */
    static void took(Tx tx, long id, double purse, double factor, long now) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "UPDATE rb_trade_moves SET items = ?, purse = ?, factor = ?, ts = ? WHERE id = ?")) {
            ps.setInt(1, Items.STORAGE_TOOK.ordinal());
            ps.setDouble(2, purse);
            ps.setDouble(3, factor);
            ps.setLong(4, now);
            ps.setLong(5, id);
            ps.executeUpdate();
        }
    }

    /** By how much a trade on record moved its price, or null when it isn't on record. */
    static Double factor(Tx tx, long id) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT factor FROM rb_trade_moves WHERE id = ?"
                + tx.dialect().forUpdate())) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getDouble(1) : null;
            }
        }
    }

    /**
     * Prices have gone back towards their base, and what trades on record did to them with it. {@code left} has the part
     * of a change that is left of it, by price.
     */
    static void wearOff(Tx tx, Map<String, Double> left) throws SQLException {
        if (left.isEmpty()) {
            return;
        }
        Map<Long, Double> factors = new HashMap<>();
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "SELECT id, state_id, factor FROM rb_trade_moves WHERE factor <> 1");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Double part = left.get(rs.getString(2));
                if (part != null) {
                    factors.put(rs.getLong(1), Math.pow(rs.getDouble(3), part));
                }
            }
        }
        try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_trade_moves SET factor = ? WHERE id = ?")) {
            for (Map.Entry<Long, Double> factor : factors.entrySet()) {
                ps.setDouble(1, factor.getValue());
                ps.setLong(2, factor.getKey());
                ps.executeUpdate();
            }
        }
    }

    /** By how much trades that may still be taken back have raised a price, or lowered it, together. */
    static double openFactor(Tx tx, String stateId, long since, boolean raised) throws SQLException {
        double all = 1;
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "SELECT factor FROM rb_trade_moves WHERE state_id = ? AND ts > ?")) {
            ps.setString(1, stateId);
            ps.setLong(2, since);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    double factor = rs.getDouble(1);
                    all *= raised ? Math.max(1, factor) : Math.min(1, factor);
                }
            }
        }
        return all;
    }

    /** The coins of these have moved and are saved; whether the items are isn't known yet. */
    public void paid(Collection<Long> ids) throws SQLException {
        mark("paid", ids);
    }

    /** The player's purse changed otherwise. */
    public void unsure(Collection<Long> ids) throws SQLException {
        mark("unsure", ids);
    }

    private void mark(String column, Collection<Long> ids) throws SQLException {
        db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_trade_moves SET " + column
                    + " = 1 WHERE id = ?")) {
                for (long id : ids) {
                    ps.setLong(1, id);
                    ps.executeUpdate();
                }
            }
            return null;
        });
    }

    /**
     * The player has an inventory of another server here now, so their purse no longer tells that server anything.
     * {@code last} is the newest trade the inventory has, or null when unknown.
     */
    public void seenElsewhere(Collection<Long> ids, Long last) throws SQLException {
        db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_trade_moves SET unsure = 1,"
                    + " in_inventory = COALESCE(in_inventory, ?) WHERE id = ?")) {
                for (long id : ids) {
                    if (last == null) {
                        ps.setNull(1, java.sql.Types.INTEGER);
                    } else {
                        ps.setInt(1, id <= last ? 1 : 0);
                    }
                    ps.setLong(2, id);
                    ps.executeUpdate();
                }
            }
            return null;
        });
    }

    /** What is open for a player on one profile, oldest first. */
    public List<Row> open(UUID player, UUID profile) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, server, run, item_id, side, quantity, coins, purse, items, in_inventory, unsure, ts, paid"
                        + " FROM rb_trade_moves WHERE player = ? AND " + OrderStore.sameProfile(profile) + " ORDER BY id")) {
            OrderStore.bindOwner(ps, 1, player, profile);
            List<Row> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int found = rs.getInt(10);
                    Boolean inInventory = rs.wasNull() ? null : found != 0;
                    out.add(new Row(rs.getLong(1), player, profile, rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getInt(5) == 0 ? TradeSide.BUY : TradeSide.SELL, rs.getLong(6), rs.getDouble(7),
                            rs.getDouble(8), Items.values()[rs.getInt(9)], inInventory, rs.getInt(11) != 0, rs.getInt(13) != 0,
                            rs.getLong(12)));
                }
            }
            return out;
        }
    }

    /** Whether another server has a trade of the player that isn't saved yet. */
    boolean openElsewhere(String server, UUID player, long since) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM rb_trade_moves WHERE player = ? AND server <> ? AND ts > ? LIMIT 1")) {
            ps.setString(1, player.toString());
            ps.setString(2, server);
            ps.setLong(3, since);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static void ask(Tx tx, Check check) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement("INSERT INTO rb_trade_checks (id, player, profile,"
                + " server, ts, text, if_done, if_not, trade) VALUES (?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, check.id());
            ps.setString(2, check.player().toString());
            ps.setString(3, check.profile() == null ? null : check.profile().toString());
            ps.setString(4, check.server());
            ps.setLong(5, check.ts());
            ps.setString(6, check.text().length() <= 500 ? check.text() : check.text().substring(0, 497) + "...");
            ps.setDouble(7, check.ifDone());
            ps.setDouble(8, check.ifNot());
            ps.setObject(9, check.trade());
            ps.executeUpdate();
        }
    }

    /** What staff still have to decide about a player's trades, on every profile. */
    public List<Check> checks(UUID player) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(CHECK + "player = ? ORDER BY ts")) {
            return checks(ps, player.toString());
        }
    }

    private static final String CHECK = "SELECT id, player, profile, server, ts, text, if_done, if_not, trade FROM rb_trade_checks WHERE ";

    private static List<Check> checks(PreparedStatement ps, String value) throws SQLException {
        ps.setString(1, value);
        List<Check> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String profile = rs.getString(3);
                long trade = rs.getLong(9);
                boolean noTrade = rs.wasNull();
                out.add(new Check(rs.getString(1), UUID.fromString(rs.getString(2)),
                        profile == null ? null : UUID.fromString(profile), rs.getString(4), rs.getLong(5), rs.getString(6),
                        rs.getDouble(7), rs.getDouble(8), noTrade ? null : trade));
            }
        }
        return out;
    }

    /** Staff say whether the coins moved: what follows is kept for the player. Null when there is no such question. */
    public Check decide(String id, boolean done) throws SQLException {
        return db.inTransaction(tx -> {
            List<Check> found;
            try (PreparedStatement ps = tx.connection().prepareStatement(CHECK + "id = ?" + tx.dialect().forUpdate())) {
                found = checks(ps, id);
            }
            if (found.isEmpty()) {
                return null;
            }
            Check check = found.getFirst();
            try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_trade_checks WHERE id = ?")) {
                ps.setString(1, id);
                ps.executeUpdate();
            }
            // its small effect on the price wears off by itself
            if (!done && check.trade() != null) {
                try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_transactions WHERE id = ?")) {
                    ps.setLong(1, check.trade());
                    ps.executeUpdate();
                }
            }
            double coins = done ? check.ifDone() : check.ifNot();
            if (coins != 0) {
                BazaarDatabase.insertReturns(tx, check.player(),
                        List.of(BazaarDatabase.PendingReturn.ofCoins(KEPT, coins, check.profile())), check.id());
            }
            return check;
        });
    }
}
