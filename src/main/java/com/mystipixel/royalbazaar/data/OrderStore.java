package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalbazaar.data.Order.Status;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.OrderPricing;
import com.mystipixel.royalbazaar.market.PricingEngine;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.Tx;
import com.mystipixel.royalcommon.storage.TxRunner;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Buy and sell orders with the items and coins in them. Every change is one transaction. Rows are locked in one
 * order everywhere: the item's price, the order, the move. Every method blocks: call it on a database thread.
 */
public final class OrderStore {

    // older ones are not being made any more; their price stays until their player is back
    private static final long UNSAVED_TRADE_MS = 40_000;

    private static final long HOUR_MS = 60L * 60L * 1000L;
    // what rounding to whole coins can add
    private static final double ROUNDING = 1e-5;
    private static final String COLUMNS = "o.id, o.player, o.profile, o.item_id, o.side, o.price, o.qty, o.filled,"
            + " o.held, o.traded, o.items_ready, o.coins_ready, o.returned, o.reported, o.status, o.created, o.expires";
    private static final String SELECT = "SELECT " + COLUMNS
            + ", (SELECT COUNT(*) FROM rb_order_moves m WHERE m.order_id = o.id),"
            + " (SELECT COUNT(*) FROM rb_order_moves m WHERE m.order_id = o.id AND m.held = 1) FROM rb_orders o";

    /** {@code amount} items like {@code stack}, which holds one. */
    public record Lot(byte[] stack, int amount) {
    }

    /** What a new order starts with. {@code held} is 0 for a sell order. */
    public record NewOrder(UUID player, UUID profile, String itemId, TradeSide side, double price, int qty,
                           double held, long expires) {
    }

    /** A hand-over about to start. */
    public record NewMove(String id, String server, String run, int items, double coins, double purse) {
    }

    /** An open order, as far as the engine needs it to decide whether it is worth a transaction. */
    public record Candidate(long id, String itemId, TradeSide side, double price, long expires) {
    }

    /** The item's price row after a pass over its orders, or null when nothing was filled. */
    public record Fills(StateRow row, int orders) {
    }

    private final TxRunner db;

    OrderStore(TxRunner db) {
        this.db = db;
    }

    static void createTables(Connection c, Dialect dialect) throws SQLException {
        boolean mysql = dialect == Dialect.MYSQL;
        try (Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_orders ("
                    + "id INTEGER PRIMARY KEY " + (mysql ? "AUTO_INCREMENT" : "AUTOINCREMENT") + ","
                    + "player CHAR(36) NOT NULL,"
                    + "profile CHAR(36),"
                    + "item_id VARCHAR(96) NOT NULL,"
                    + "side TINYINT NOT NULL,"
                    + "price DOUBLE PRECISION NOT NULL,"
                    + "qty INT NOT NULL,"
                    + "filled INT NOT NULL,"
                    + "held DOUBLE PRECISION NOT NULL,"
                    + "traded DOUBLE PRECISION NOT NULL,"
                    + "items_ready INT NOT NULL,"
                    + "coins_ready DOUBLE PRECISION NOT NULL,"
                    + "returned INT NOT NULL,"
                    + "reported INT NOT NULL,"
                    + "status TINYINT NOT NULL,"
                    + "told TINYINT NOT NULL,"
                    + "created BIGINT NOT NULL,"
                    + "expires BIGINT NOT NULL,"
                    + "log_id BIGINT NOT NULL,"
                    + "log_ts BIGINT NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_order_items ("
                    + "order_id INTEGER NOT NULL,"
                    + "n INT NOT NULL,"
                    + "amount INT NOT NULL,"
                    + "stack " + (mysql ? "MEDIUMBLOB" : "BLOB") + " NOT NULL,"
                    + "PRIMARY KEY (order_id, n))");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_order_moves ("
                    + "id CHAR(12) PRIMARY KEY,"
                    + "order_id INTEGER NOT NULL,"
                    + "player CHAR(36) NOT NULL,"
                    + "profile CHAR(36),"
                    + "server VARCHAR(64) NOT NULL,"
                    + "run CHAR(12) NOT NULL,"
                    + "place TINYINT NOT NULL,"
                    + "items INT NOT NULL,"
                    + "coins DOUBLE PRECISION NOT NULL,"
                    + "purse DOUBLE PRECISION NOT NULL,"
                    + "ts BIGINT NOT NULL,"
                    + "held TINYINT NOT NULL)");
        }
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_orders_player", "rb_orders", "player");
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_orders_profile", "rb_orders", "profile");
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_orders_status", "rb_orders", "status, told");
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_order_moves_player", "rb_order_moves", "player");
        BazaarDatabase.createIndexIfMissing(c, dialect, "idx_rb_order_moves_order", "rb_order_moves", "order_id");
    }

    // ---- placing, collecting, cancelling

    /**
     * Stores an order that is still waiting for its items or coins. It opens when {@code move} is settled.
     * Returns its id, or -1 when the player already has {@code maxOpen} orders, ended ones with something left
     * to collect included.
     */
    public long place(NewOrder order, List<Lot> lots, NewMove move, int maxOpen) throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT COUNT(*) FROM rb_orders WHERE player = ? AND " + sameProfile(order.profile()))) {
                bindOwner(ps, 1, order.player(), order.profile());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) >= maxOpen) {
                        return -1L;
                    }
                }
            }
            long id;
            try (PreparedStatement ps = tx.connection().prepareStatement("INSERT INTO rb_orders (player, profile,"
                    + " item_id, side, price, qty, filled, held, traded, items_ready, coins_ready, returned, reported,"
                    + " status, told, created, expires, log_id, log_ts)"
                    + " VALUES (?,?,?,?,?,?,0,?,0,0,0,0,0,?,0,?,?,0,0)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, order.player().toString());
                setProfile(ps, 2, order.profile());
                ps.setString(3, order.itemId());
                ps.setInt(4, side(order.side()));
                ps.setDouble(5, order.price());
                ps.setInt(6, order.qty());
                ps.setDouble(7, order.held());
                ps.setInt(8, Status.PLACING.ordinal());
                ps.setLong(9, now);
                ps.setLong(10, order.expires());
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("The database gave the new order no id");
                    }
                    id = keys.getLong(1);
                }
            }
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "INSERT INTO rb_order_items (order_id, n, amount, stack) VALUES (?,?,?,?)")) {
                for (int n = 0; n < lots.size(); n++) {
                    ps.setLong(1, id);
                    ps.setInt(2, n);
                    ps.setInt(3, lots.get(n).amount());
                    ps.setBytes(4, lots.get(n).stack());
                    ps.executeUpdate();
                }
            }
            insertMove(tx, id, order.player(), order.profile(), move, true, now);
            return id;
        });
    }

    /**
     * Takes items and coins out of an order for the player. Returns the order as it was before, or null when they
     * are not there (any more), the order is someone else's, or another hand-over of it has not finished.
     */
    public Order collect(long id, UUID player, UUID profile, NewMove move) throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> {
            Order order = locked(tx, id);
            if (order == null || !order.player().equals(player) || !Objects.equals(order.profile(), profile)
                    || order.moving() || move.items() > order.items() || move.coins() > order.coinsReady() + ROUNDING) {
                return null;
            }
            boolean buy = order.side() == TradeSide.BUY;
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_orders SET items_ready = ?,"
                    + " returned = ?, coins_ready = ?, reported = ? WHERE id = ?")) {
                ps.setInt(1, order.itemsReady() - (buy ? move.items() : 0));
                ps.setInt(2, order.returned() + (buy ? 0 : move.items()));
                ps.setDouble(3, Math.max(0, order.coinsReady() - move.coins()));
                ps.setInt(4, !buy && move.coins() > 0 ? order.filled() : order.reported());
                ps.setLong(5, id);
                ps.executeUpdate();
            }
            insertMove(tx, id, player, profile, move, false, now);
            return order;
        });
    }

    /** Ends an open order. Returns it as it is then, or null when it is not open or not this player's. */
    public Order cancel(long id, UUID player, UUID profile) throws SQLException {
        return db.inTransaction(tx -> {
            Order order = locked(tx, id);
            if (order == null || !order.player().equals(player) || !Objects.equals(order.profile(), profile)
                    || order.status() != Status.OPEN) {
                return null;
            }
            end(tx, order, Status.CANCELLED, true);
            return locked(tx, id);
        });
    }

    /** Ends an open order whose time is up. */
    public boolean expire(long id, long now) throws SQLException {
        return db.inTransaction(tx -> {
            Order order = locked(tx, id);
            if (order == null || order.status() != Status.OPEN || order.expires() == 0 || order.expires() > now) {
                return false;
            }
            end(tx, order, Status.EXPIRED, false);
            return true;
        });
    }

    // the coins a buy order did not need become the player's to collect
    private static void end(Tx tx, Order order, Status status, boolean told) throws SQLException {
        double unused = order.side() == TradeSide.BUY ? Math.max(0, order.held() - order.traded()) : 0;
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "UPDATE rb_orders SET status = ?, coins_ready = coins_ready + ?, told = ? WHERE id = ?")) {
            ps.setInt(1, status.ordinal());
            ps.setDouble(2, unused);
            ps.setInt(3, told ? 1 : 0);
            ps.setLong(4, order.id());
            ps.executeUpdate();
        }
    }

    /**
     * Settles a hand-over: {@code items} and {@code coins} each say whether that part happened, null leaves it as
     * it is. A part that did not happen is put back; an order that was never paid for or filled is removed. Doing
     * it again changes nothing. {@code smallestCoin} is what an ended order must still hold to be kept.
     * Returns whether nothing of the hand-over is left.
     */
    public boolean settle(String moveId, Boolean items, Boolean coins, double smallestCoin) throws SQLException {
        return db.inTransaction(tx -> {
            long orderId = orderOf(tx, moveId);
            if (orderId < 0) {
                return true;
            }
            Order order = locked(tx, orderId);
            OrderMove move = lockedMove(tx, moveId);
            if (move == null) {
                return true;
            }
            boolean itemsDone = move.items() == 0 || items != null;
            boolean coinsDone = move.coins() == 0 || coins != null;
            boolean itemsBack = move.items() > 0 && Boolean.FALSE.equals(items);
            boolean coinsBack = move.coins() > 0 && Boolean.FALSE.equals(coins);
            if (order != null && move.place()) {
                if (itemsBack || coinsBack) {
                    delete(tx, orderId);
                    return true;
                }
                if (itemsDone && coinsDone) {
                    update(tx, "UPDATE rb_orders SET status = " + Status.OPEN.ordinal() + " WHERE id = ?", orderId);
                }
            } else if (order != null) {
                try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_orders SET items_ready ="
                        + " items_ready + ?, returned = returned - ?, coins_ready = coins_ready + ? WHERE id = ?")) {
                    boolean buy = order.side() == TradeSide.BUY;
                    ps.setInt(1, itemsBack && buy ? move.items() : 0);
                    ps.setInt(2, itemsBack && !buy ? move.items() : 0);
                    ps.setDouble(3, coinsBack ? move.coins() : 0);
                    ps.setLong(4, orderId);
                    ps.executeUpdate();
                }
            }
            if (itemsDone && coinsDone) {
                try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_order_moves WHERE id = ?")) {
                    ps.setString(1, moveId);
                    ps.executeUpdate();
                }
                deleteIfEmpty(tx, orderId, smallestCoin);
                return true;
            }
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE rb_order_moves SET items = ?, coins = ? WHERE id = ?")) {
                ps.setInt(1, itemsDone ? 0 : move.items());
                ps.setDouble(2, coinsDone ? 0 : move.coins());
                ps.setString(3, moveId);
                ps.executeUpdate();
            }
            return false;
        });
    }

    /** Leaves a hand-over to staff. */
    public void hold(String moveId) throws SQLException {
        db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_order_moves SET held = 1 WHERE id = ?")) {
                ps.setString(1, moveId);
                return ps.executeUpdate();
            }
        });
    }

    /** Removes an ended order that holds nothing worth a coin any more. */
    public boolean removeIfEmpty(long id, double smallestCoin) throws SQLException {
        return db.inTransaction(tx -> locked(tx, id) != null && deleteIfEmpty(tx, id, smallestCoin));
    }

    private boolean deleteIfEmpty(Tx tx, long id, double smallestCoin) throws SQLException {
        Order order = locked(tx, id);
        if (order == null || !order.status().ended() || order.moving() || order.items() > 0
                || order.coinsReady() >= smallestCoin * (1 - 1e-6)) {
            return false;
        }
        delete(tx, id);
        return true;
    }

    private static void delete(Tx tx, long id) throws SQLException {
        update(tx, "DELETE FROM rb_order_moves WHERE order_id = ?", id);
        update(tx, "DELETE FROM rb_order_items WHERE order_id = ?", id);
        update(tx, "DELETE FROM rb_orders WHERE id = ?", id);
    }

    // ---- filling

    /** Every open order. */
    public List<Candidate> open() throws SQLException {
        List<Candidate> out = new ArrayList<>();
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, item_id, side, price, expires FROM rb_orders WHERE status = " + Status.OPEN.ordinal());
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Candidate(rs.getLong(1), rs.getString(2), side(rs.getInt(3)), rs.getDouble(4),
                        rs.getLong(5)));
            }
        }
        return out;
    }

    /**
     * Fills one item's orders as far as their limits allow, each at the price the one before it left. The ids are
     * tried in the order given, best price first, until one gets nothing. A price that only trades made it reach
     * which may still be taken back doesn't count yet.
     */
    public Fills fill(Curve curve, List<Long> buys, List<Long> sells) throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> {
            StateRow row = BazaarDatabase.lockedRow(tx, curve.stateId());
            if (row == null || row.frozen()) {
                return new Fills(null, 0);
            }
            double before = curve.clamp(curve.fromStored(row.mid()));
            double mid = before;
            double lowered = TradeStore.openFactor(tx, curve.stateId(), now - UNSAVED_TRADE_MS, false);
            double raised = TradeStore.openFactor(tx, curve.stateId(), now - UNSAVED_TRADE_MS, true);
            int filled = 0;
            for (List<Long> ids : List.of(buys, sells)) {
                for (long id : ids) {
                    Order order = locked(tx, id);
                    if (order == null || order.status() != Status.OPEN || !order.itemId().equals(curve.id())) {
                        continue;
                    }
                    boolean buy = order.side() == TradeSide.BUY;
                    int left = order.qty() - order.filled();
                    int qty = buy ? OrderPricing.buyable(curve, mid / lowered, order.price(), left)
                            : OrderPricing.sellable(curve, mid / raised, order.price(), left);
                    if (qty <= 0) {
                        break;
                    }
                    double coins = buy ? PricingEngine.buyCost(curve, mid, qty) : PricingEngine.sellProceeds(curve, mid, qty);
                    mid = buy ? PricingEngine.midAfterBuy(curve, mid, qty) : PricingEngine.midAfterSell(curve, mid, qty);
                    addFill(tx, order, qty, coins, mid, now);
                    filled++;
                }
            }
            return new Fills(filled == 0 ? null : BazaarDatabase.writeMid(tx, row, curve.toStored(mid), now), filled);
        });
    }

    private static void addFill(Tx tx, Order order, int qty, double coins, double mid, long now) throws SQLException {
        boolean buy = order.side() == TradeSide.BUY;
        logFill(tx, order, qty, coins, mid, now);
        try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_orders SET filled = filled + ?,"
                + " traded = traded + ?, items_ready = items_ready + ?, coins_ready = coins_ready + ? WHERE id = ?")) {
            ps.setInt(1, qty);
            ps.setDouble(2, coins);
            ps.setInt(3, buy ? qty : 0);
            ps.setDouble(4, buy ? 0 : coins);
            ps.setLong(5, order.id());
            ps.executeUpdate();
        }
        if (order.filled() + qty >= order.qty()) {
            end(tx, locked(tx, order.id()), Status.FILLED, false);
        }
    }

    // a big order can fill a little every few seconds for days: its fills within an hour share one line in the
    // trade log. A line pruned in the meantime is started again.
    private static void logFill(Tx tx, Order order, int qty, double coins, double mid, long now) throws SQLException {
        long logId = 0;
        long logTs = 0;
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT log_id, log_ts FROM rb_orders WHERE id = ?"
                + tx.dialect().forUpdate())) {
            ps.setLong(1, order.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    logId = rs.getLong(1);
                    logTs = rs.getLong(2);
                }
            }
        }
        if (logId > 0 && now - logTs < HOUR_MS) {
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_transactions SET"
                    + " quantity = quantity + ?, total = total + ?, unit_mid = ? WHERE id = ?")) {
                ps.setInt(1, qty);
                ps.setDouble(2, coins);
                ps.setDouble(3, mid);
                ps.setLong(4, logId);
                if (ps.executeUpdate() > 0) {
                    return;
                }
            }
        }
        long line = BazaarDatabase.log(tx, order.player(), order.profile(), order.itemId(), order.side(), qty, mid, coins, now);
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "UPDATE rb_orders SET log_id = ?, log_ts = ? WHERE id = ?")) {
            ps.setLong(1, line);
            ps.setLong(2, now);
            ps.setLong(3, order.id());
            ps.executeUpdate();
        }
    }

    // ---- reading

    /** A player's orders on one profile, newest first. */
    public List<Order> of(UUID player, UUID profile) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                SELECT + " WHERE o.player = ? AND o." + sameProfile(profile) + " ORDER BY o.id DESC")) {
            bindOwner(ps, 1, player, profile);
            return orders(ps);
        }
    }

    /** A player's orders on every profile, newest first. */
    public List<Order> ofAnyProfile(UUID player) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(SELECT + " WHERE o.player = ? ORDER BY o.id DESC")) {
            ps.setString(1, player.toString());
            return orders(ps);
        }
    }

    public Order order(long id) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(SELECT + " WHERE o.id = ?")) {
            ps.setLong(1, id);
            List<Order> found = orders(ps);
            return found.isEmpty() ? null : found.getFirst();
        }
    }

    /** The items of an ended sell order from its unit {@code from} on, at most {@code most} of them. */
    public List<Lot> lots(long id, int from, int most) throws SQLException {
        List<Lot> out = new ArrayList<>();
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT amount, stack FROM rb_order_items WHERE order_id = ? ORDER BY n")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                int skip = from;
                int left = most;
                while (left > 0 && rs.next()) {
                    int amount = rs.getInt(1);
                    int take = Math.min(left, amount - Math.min(skip, amount));
                    skip = Math.max(0, skip - amount);
                    if (take > 0) {
                        out.add(new Lot(rs.getBytes(2), take));
                        left -= take;
                    }
                }
            }
        }
        return out;
    }

    /** Hand-overs of a player's profile that have not finished. */
    public List<OrderMove> moves(UUID player, UUID profile) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                MOVE + " WHERE o.player = ? AND o." + sameProfile(profile))) {
            bindOwner(ps, 1, player, profile);
            return moves(ps);
        }
    }

    /** Notes on every coin hand-over begun on another server that the player has been here since. */
    public void seenOn(String server, UUID player) throws SQLException {
        String open = " WHERE player = ? AND server <> ? AND coins > 0 AND elsewhere = 0";
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT 1 FROM rb_order_moves" + open + " LIMIT 1")) {
            ps.setString(1, player.toString());
            ps.setString(2, server);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
            }
        }
        db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_order_moves SET elsewhere = 1" + open)) {
                ps.setString(1, player.toString());
                ps.setString(2, server);
                return ps.executeUpdate();
            }
        });
    }

    /** Whether another server is in the middle of a hand-over with the player. */
    public boolean movingElsewhere(String server, UUID player, long since) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM rb_order_moves WHERE player = ? AND server <> ? AND held = 0 AND ts > ? LIMIT 1")) {
            ps.setString(1, player.toString());
            ps.setString(2, server);
            ps.setLong(3, since);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public OrderMove move(String id) throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(MOVE + " WHERE o.id = ?")) {
            ps.setString(1, id);
            List<OrderMove> found = moves(ps);
            return found.isEmpty() ? null : found.getFirst();
        }
    }

    /** The hand-overs of a player on every profile. */
    public List<OrderMove> movesOfAnyProfile(UUID player) throws SQLException {
        try (Connection c = db.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement(MOVE + " WHERE o.player = ?")) {
            ps.setString(1, player.toString());
            return moves(ps);
        }
    }

    /** Ended orders whose owner has not been told. */
    public List<Order> untold() throws SQLException {
        try (Connection c = db.dataSource().getConnection(); PreparedStatement ps = c.prepareStatement(
                SELECT + " WHERE o.told = 0 AND o.status IN (" + Status.FILLED.ordinal() + ","
                        + Status.CANCELLED.ordinal() + "," + Status.EXPIRED.ordinal() + ")")) {
            return orders(ps);
        }
    }

    /** True for the one caller that is to tell the owner. */
    public boolean tell(long id) throws SQLException {
        return db.inTransaction(tx -> update(tx, "UPDATE rb_orders SET told = 1 WHERE id = ? AND told = 0", id) > 0);
    }

    // ---- profiles

    /** A hand-over that was still open when its order changed owner. */
    public record OpenMove(String id, String run) {
    }

    /**
     * Gives one player's orders on a profile, or on none, to another player or profile. Hand-overs still open are
     * left to staff, as the note that tells how they ended went with the old inventory; those are returned.
     */
    static List<OpenMove> transfer(Tx tx, UUID from, UUID fromProfile, UUID to, UUID toProfile) throws SQLException {
        for (long id : ids(tx, from, fromProfile)) {
            give(tx, id, to, toProfile);
        }
        List<OpenMove> open = new ArrayList<>();
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT id, run FROM rb_order_moves WHERE"
                + " player = ? AND " + sameProfile(fromProfile) + tx.dialect().forUpdate())) {
            bindOwner(ps, 1, from, fromProfile);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    open.add(new OpenMove(rs.getString(1), rs.getString(2)));
                }
            }
        }
        for (OpenMove move : open) {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE rb_order_moves SET player = ?, profile = ?, held = 1 WHERE id = ?")) {
                ps.setString(1, to.toString());
                setProfile(ps, 2, toProfile);
                ps.setString(3, move.id());
                ps.executeUpdate();
            }
        }
        return open;
    }

    /** Gives one order to a player's profile. False when it doesn't exist or a hand-over of it is still open. */
    public boolean give(long id, UUID to, UUID toProfile) throws SQLException {
        return db.inTransaction(tx -> {
            Order order = locked(tx, id);
            if (order == null || order.moving()) {
                return false;
            }
            give(tx, id, to, toProfile);
            return true;
        });
    }

    private static void give(Tx tx, long id, UUID to, UUID toProfile) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "UPDATE rb_orders SET player = ?, profile = ? WHERE id = ?")) {
            ps.setString(1, to.toString());
            setProfile(ps, 2, toProfile);
            ps.setLong(3, id);
            ps.executeUpdate();
        }
    }

    /** Deletes one player's orders on a profile with everything in them. */
    static void deleteAll(Tx tx, UUID player, UUID profile) throws SQLException {
        for (long id : ids(tx, player, profile)) {
            delete(tx, id);
        }
    }

    // locks the rows by their key, in order
    private static List<Long> ids(Tx tx, UUID player, UUID profile) throws SQLException {
        List<Long> found = new ArrayList<>();
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT id FROM rb_orders WHERE player = ? AND "
                + sameProfile(profile) + " ORDER BY id")) {
            bindOwner(ps, 1, player, profile);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getLong(1));
                }
            }
        }
        return List.copyOf(tx.lockAll("rb_orders", "id", found));
    }

    // ---- rows

    private static final String MOVE = "SELECT o.id, o.order_id, o.player, o.profile, o.server, o.run, o.place, o.items,"
            + " o.coins, o.purse, o.ts, o.held, b.item_id, b.side,"
            // a trade of their own right after it, which changed their purse too; what an order traded doesn't
            + " EXISTS (SELECT 1 FROM rb_transactions t WHERE t.player = o.player AND t.ts >= o.ts"
            + " AND t.ts < o.ts + 60000 AND t.id NOT IN (SELECT log_id FROM rb_orders WHERE player = o.player)), o.elsewhere"
            + " FROM rb_order_moves o JOIN rb_orders b ON b.id = o.order_id";

    private static List<OrderMove> moves(PreparedStatement ps) throws SQLException {
        List<OrderMove> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new OrderMove(rs.getString(1), rs.getLong(2), UUID.fromString(rs.getString(3)),
                        uuid(rs.getString(4)), rs.getString(5), rs.getString(6), rs.getInt(7) != 0, rs.getInt(8),
                        rs.getDouble(9), rs.getDouble(10), rs.getLong(11), rs.getInt(12) != 0, rs.getString(13),
                        side(rs.getInt(14)), rs.getInt(15) != 0, rs.getInt(16) != 0));
            }
        }
        return out;
    }

    private static long orderOf(Tx tx, String moveId) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT order_id FROM rb_order_moves WHERE id = ?")) {
            ps.setString(1, moveId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        }
    }

    // only what settling needs
    private static OrderMove lockedMove(Tx tx, String id) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT order_id, player, profile, server, run,"
                + " place, items, coins, purse, ts, held FROM rb_order_moves WHERE id = ?" + tx.dialect().forUpdate())) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return !rs.next() ? null : new OrderMove(id, rs.getLong(1), UUID.fromString(rs.getString(2)),
                        uuid(rs.getString(3)), rs.getString(4), rs.getString(5), rs.getInt(6) != 0, rs.getInt(7),
                        rs.getDouble(8), rs.getDouble(9), rs.getLong(10), rs.getInt(11) != 0, null, null, false, false);
            }
        }
    }

    private static void insertMove(Tx tx, long orderId, UUID player, UUID profile, NewMove move, boolean place, long now)
            throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement("INSERT INTO rb_order_moves (id, order_id, player,"
                + " profile, server, run, place, items, coins, purse, ts, held) VALUES (?,?,?,?,?,?,?,?,?,?,?,0)")) {
            ps.setString(1, move.id());
            ps.setLong(2, orderId);
            ps.setString(3, player.toString());
            setProfile(ps, 4, profile);
            ps.setString(5, move.server());
            ps.setString(6, move.run());
            ps.setInt(7, place ? 1 : 0);
            ps.setInt(8, move.items());
            ps.setDouble(9, move.coins());
            ps.setDouble(10, move.purse());
            ps.setLong(11, now);
            ps.executeUpdate();
        }
    }

    // A locking read of the row itself: on MySQL a plain read could show it as it was before the lock was granted.
    // Its moves are only ever written with this lock held, and are read with a lock for the same reason.
    private static Order locked(Tx tx, long id) throws SQLException {
        String lock = tx.dialect().forUpdate();
        int moves = 0;
        int held = 0;
        try (PreparedStatement ps = tx.connection().prepareStatement("SELECT " + COLUMNS
                + " FROM rb_orders o WHERE o.id = ?" + lock)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                try (PreparedStatement open = tx.connection().prepareStatement(
                        "SELECT held FROM rb_order_moves WHERE order_id = ?" + lock)) {
                    open.setLong(1, id);
                    try (ResultSet found = open.executeQuery()) {
                        while (found.next()) {
                            moves++;
                            held += found.getInt(1);
                        }
                    }
                }
                return read(rs, moves > 0, held > 0);
            }
        }
    }

    private static List<Order> orders(PreparedStatement ps) throws SQLException {
        List<Order> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(read(rs, rs.getInt(18) > 0, rs.getInt(19) > 0));
            }
        }
        return out;
    }

    private static Order read(ResultSet rs, boolean moving, boolean checking) throws SQLException {
        return new Order(rs.getLong(1), UUID.fromString(rs.getString(2)), uuid(rs.getString(3)), rs.getString(4),
                side(rs.getInt(5)), rs.getDouble(6), rs.getInt(7), rs.getInt(8), rs.getDouble(9), rs.getDouble(10),
                rs.getInt(11), rs.getDouble(12), rs.getInt(13), rs.getInt(14), Status.values()[rs.getInt(15)],
                rs.getLong(16), rs.getLong(17), moving, checking);
    }

    private static int update(Tx tx, String sql, long id) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement(sql)) {
            ps.setLong(1, id);
            return ps.executeUpdate();
        }
    }

    static String sameProfile(UUID profile) {
        return profile == null ? "profile IS NULL" : "profile = ?";
    }

    static void bindOwner(PreparedStatement ps, int at, UUID player, UUID profile) throws SQLException {
        ps.setString(at, player.toString());
        if (profile != null) {
            ps.setString(at + 1, profile.toString());
        }
    }

    static void setProfile(PreparedStatement ps, int at, UUID profile) throws SQLException {
        if (profile == null) {
            ps.setNull(at, Types.CHAR);
        } else {
            ps.setString(at, profile.toString());
        }
    }

    private static UUID uuid(String stored) {
        return stored == null ? null : UUID.fromString(stored);
    }

    private static int side(TradeSide side) {
        return side == TradeSide.BUY ? 0 : 1;
    }

    private static TradeSide side(int stored) {
        return stored == 0 ? TradeSide.BUY : TradeSide.SELL;
    }
}
