package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.PricingEngine;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.DuplicateServerCheck;
import com.mystipixel.royalcommon.storage.Lease;
import com.mystipixel.royalcommon.storage.SchemaVersion;
import com.mystipixel.royalcommon.storage.Tx;
import com.mystipixel.royalcommon.storage.TxRunner;
import com.mystipixel.royalcommon.storage.VersionPoller;
import org.bukkit.configuration.ConfigurationSection;

import javax.sql.DataSource;
import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Prices, history and the transaction log, in SQLite or MySQL. The {@code rb_state} row is the price of
 * record: every change is one transaction that locks the row and works from what it holds, so servers
 * sharing a database never overwrite each other. Every method blocks: call it on the database thread.
 */
public final class BazaarDatabase {

    static final int SCHEMA_VERSION = 7;
    static final String OLD_PROPERTIES = "useSSL=false";
    static final String DEFAULT_PROPERTIES = "useSSL=false&allowPublicKeyRetrieval=true";
    private static final long HOUR_MS = 60L * 60L * 1000L;
    private static final long THIN_CHUNK_MS = 6 * HOUR_MS;
    private static final int THIN_INSERT_ROWS = 200;
    // one for trades and one for the engine, whose statistics read a week of history; every transaction takes the
    // write lock up front and waits its turn for it
    private static final int SQLITE_CONNECTIONS = 2;

    private static final String SELECT_ROW = "SELECT item_id, mid_price, mid_yesterday, frozen, version, updated_at"
            + " FROM rb_state";
    private static final int CHUNK = 500;
    private static final long DAY_MS = 24L * 60L * 60L * 1000L;

    /** What a trade transaction did. {@code row} is the item's row after it, or as found when refused. */
    public record TradeOutcome(Status status, StateRow row, long logId) {

        public enum Status { OK, FROZEN, PRICE_MOVED, MISSING }

        public boolean ok() {
            return status == Status.OK;
        }
    }

    private final File dataFolder;
    private final ConfigurationSection config;
    private final Logger logger;

    private Database database;
    private DataSource pool;
    private TxRunner db;
    private OrderStore orders;
    private TradeStore trades;

    public BazaarDatabase(File dataFolder, ConfigurationSection storageConfig, Logger logger) {
        this.dataFolder = dataFolder;
        this.config = storageConfig;
        this.logger = logger;
    }

    // MySQL 8 refuses the login without allowPublicKeyRetrieval when SSL is off. A config that still has the
    // old shipped value gets it too (in memory only; the file is not rewritten).
    static void allowMysql8Login(ConfigurationSection storage) {
        if (OLD_PROPERTIES.equals(storage.getString("mysql.properties"))) {
            storage.set("mysql.properties", DEFAULT_PROPERTIES);
        }
    }

    public void init() throws SQLException {
        allowMysql8Login(config);
        this.database = Database.open(DatabaseSettings.from(config).poolName("RoyalBazaar").sqliteFile("bazaar.db")
                .mysqlDatabase("royalbazaar").mysqlProperties(DEFAULT_PROPERTIES)
                .sqlitePoolSize(SQLITE_CONNECTIONS).build(), dataFolder, logger);
        this.pool = database.dataSource();
        this.db = database.tx();
        this.orders = new OrderStore(db);
        this.trades = new TradeStore(db);
        try {
            migrate();
            if (!isMysql()) {
                compact();
            }
        } catch (SQLException | RuntimeException e) {
            database.close();
            throw e;
        }
    }

    // SQLite keeps the pages that pruned history and trades free, so the file never shrinks by itself: after a
    // shorter history-retention-days it stays as large as it ever was. Rewritten at start, before anything else
    // uses it, once at least a quarter of it is free. Optional: a failure (disk full, read-only folder, another
    // server holding the file) is logged and start-up goes on.
    private void compact() {
        try (Connection c = pool.getConnection(); Statement st = c.createStatement()) {
            long pages = pragma(st, "page_count");
            long free = pragma(st, "freelist_count");
            if (free == 0 || free * 4 < pages) {
                return;
            }
            st.executeUpdate("VACUUM");
            // in WAL mode the rebuilt file lands in bazaar.db-wal, which keeps its size until truncated
            st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            logger.info("Compacted the SQLite database: " + free * 100 / pages + "% of it was free space.");
        } catch (SQLException e) {
            logger.warning("Could not compact the SQLite database, it will be tried again at the next start: "
                    + e.getMessage());
        }
    }

    private static long pragma(Statement st, String name) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** Buy and sell orders. */
    public OrderStore orders() {
        return orders;
    }

    /** On MySQL several servers can share the database. */
    public boolean isMysql() {
        return db.dialect() == Dialect.MYSQL;
    }

    /** For moves of rows between profiles. */
    public TxRunner transactions() {
        return db;
    }

    public DataSource dataSource() {
        return pool;
    }

    public void close() {
        if (database != null) {
            database.close();
        }
    }

    /** A lease on this database, for the job only one server may run (reversion and snapshots). */
    public Lease lease(String serverId) {
        return new Lease(db, "rb", serverId);
    }

    /** Reports another running server that uses the same server id, as a copied server folder does. */
    public DuplicateServerCheck duplicateServerCheck(String serverId) throws SQLException {
        DuplicateServerCheck check = new DuplicateServerCheck(db, "rb", serverId, logger);
        check.createTable();
        return check;
    }

    public static VersionPoller.Query<String> versionQuery() {
        return VersionPoller.byColumn("rb_state", "item_id", "version", id -> id);
    }

    // each step checks before it changes anything: on MySQL a server that dies half way runs it again
    private void migrate() throws SQLException {
        int before = new SchemaVersion(db, "rb").ensure(SCHEMA_VERSION, (c, dialect, from, to) -> {
            if (from < 1) {
                createTables(c, dialect);
                addColumn(c, dialect, "rb_state", "frozen", dialect == Dialect.MYSQL ? "TINYINT NOT NULL DEFAULT 0" : "INTEGER NOT NULL DEFAULT 0");
                addColumn(c, dialect, "rb_state", "version", dialect == Dialect.MYSQL ? "BIGINT NOT NULL DEFAULT 0" : "INTEGER NOT NULL DEFAULT 0");
                createIndexIfMissing(c, dialect, "idx_rb_tx_ts", "rb_transactions", "ts");
            }
            if (from < 2) {
                // covering, so the snapshot prune and the stats queries read only the index
                createIndexIfMissing(c, dialect, "idx_rb_history_ts", "rb_history", "ts, item_id, mid_price");
                try (Statement st = c.createStatement()) {
                    st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_stats ("
                            + "item_id VARCHAR(96) PRIMARY KEY,"
                            + "week_then DOUBLE PRECISION NOT NULL,"
                            + "week_low DOUBLE PRECISION NOT NULL,"
                            + "week_high DOUBLE PRECISION NOT NULL,"
                            + "day_then DOUBLE PRECISION NOT NULL)");
                }
            }
            if (from < 3) {
                // items a refused sale could not hand back because the seller had left; given on their next join
                String autoIncrement = dialect == Dialect.MYSQL ? "AUTO_INCREMENT" : "AUTOINCREMENT";
                try (Statement st = c.createStatement()) {
                    st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_returns ("
                            + "id INTEGER PRIMARY KEY " + autoIncrement + ","
                            + "player CHAR(36) NOT NULL,"
                            + "item_id VARCHAR(96) NOT NULL,"
                            + "stack " + (dialect == Dialect.MYSQL ? "MEDIUMBLOB" : "BLOB") + " NOT NULL,"
                            + "ts BIGINT NOT NULL)");
                }
                createIndexIfMissing(c, dialect, "idx_rb_returns_player", "rb_returns", "player");
            }
            if (from < 4) {
                addColumn(c, dialect, "rb_returns", "profile", "CHAR(36)");
            }
            if (from < 5) {
                OrderStore.createTables(c, dialect);
            }
            if (from < 6) {
                addColumn(c, dialect, "rb_transactions", "profile", "CHAR(36)");
                // coins kept for a player instead of a stack
                addColumn(c, dialect, "rb_returns", "coins", "DOUBLE PRECISION NOT NULL DEFAULT 0");
                addColumn(c, dialect, "rb_returns", "ref", "CHAR(36)");
                addColumn(c, dialect, "rb_order_moves", "elsewhere", "INTEGER NOT NULL DEFAULT 0");
            }
            if (from < 7) {
                TradeStore.createTables(c, dialect);
            }
        });
        if (before < SCHEMA_VERSION) {
            logger.info("Database schema migrated from version " + before + " to " + SCHEMA_VERSION + ".");
        }
        lease("").createTable();
    }

    private void createTables(Connection c, Dialect dialect) throws SQLException {
        String autoIncrement = dialect == Dialect.MYSQL ? "AUTO_INCREMENT" : "AUTOINCREMENT";
        try (Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_state ("
                    + "item_id VARCHAR(96) PRIMARY KEY,"
                    + "mid_price DOUBLE PRECISION NOT NULL,"
                    + "mid_yesterday DOUBLE PRECISION NOT NULL,"
                    + "updated_at BIGINT NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_history ("
                    + "item_id VARCHAR(96) NOT NULL,"
                    + "ts BIGINT NOT NULL,"
                    + "mid_price DOUBLE PRECISION NOT NULL,"
                    + "PRIMARY KEY (item_id, ts))");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rb_transactions ("
                    + "id INTEGER PRIMARY KEY " + autoIncrement + ","
                    + "ts BIGINT NOT NULL,"
                    + "player CHAR(36) NOT NULL,"
                    + "item_id VARCHAR(96) NOT NULL,"
                    + "side TINYINT NOT NULL,"
                    + "quantity INT NOT NULL,"
                    + "unit_mid DOUBLE PRECISION NOT NULL,"
                    + "total DOUBLE PRECISION NOT NULL)");
        }
        createIndexIfMissing(c, dialect, "idx_rb_tx_player", "rb_transactions", "player, ts");
        createIndexIfMissing(c, dialect, "idx_rb_tx_item", "rb_transactions", "item_id, ts");
    }

    private void addColumn(Connection c, Dialect dialect, String table, String column, String definition)
            throws SQLException {
        String sql = dialect == Dialect.MYSQL
                ? "SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE()"
                        + " AND table_name = '" + table + "' AND column_name = ?"
                : "SELECT 1 FROM pragma_table_info('" + table + "') WHERE name = ? COLLATE NOCASE";
        if (exists(c, sql, column)) {
            return;
        }
        try (Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    // MySQL has no CREATE INDEX IF NOT EXISTS, so look first. Only in the current database: with
    // databaseTerm=SCHEMA the JDBC metadata lookup spans every database on the server
    static void createIndexIfMissing(Connection c, Dialect dialect, String name, String table, String columns)
            throws SQLException {
        String sql = dialect == Dialect.MYSQL
                ? "SELECT 1 FROM information_schema.statistics WHERE table_schema = DATABASE()"
                        + " AND index_name = ? AND table_name = ?"
                : "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ? COLLATE NOCASE AND tbl_name = ?";
        if (exists(c, sql, name, table)) {
            return;
        }
        try (Statement s = c.createStatement()) {
            s.executeUpdate("CREATE INDEX " + name + " ON " + table + " (" + columns + ")");
        }
    }

    private static boolean exists(Connection c, String sql, String... values) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                ps.setString(i + 1, values[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Creates a row at the item's starting price for every item that has none yet. */
    public void seed(Collection<Curve> curves) throws SQLException {
        String sql = db.dialect().insertIgnore() + " INTO rb_state (item_id, mid_price, mid_yesterday, updated_at,"
                + " frozen, version) VALUES (?,?,?,?,0,0)";
        long now = System.currentTimeMillis();
        db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(sql)) {
                for (Curve curve : curves) {
                    ps.setString(1, curve.id());
                    ps.setDouble(2, curve.startingMid());
                    ps.setDouble(3, curve.startingMid());
                    ps.setLong(4, now);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
    }

    /** The rows of the given items; items without a row are left out. */
    public List<StateRow> rows(Collection<String> ids) throws SQLException {
        List<StateRow> out = new ArrayList<>();
        List<String> all = new ArrayList<>(ids);
        try (Connection c = pool.getConnection()) {
            for (int from = 0; from < all.size(); from += CHUNK) {
                List<String> chunk = all.subList(from, Math.min(all.size(), from + CHUNK));
                String sql = SELECT_ROW + " WHERE item_id IN ("
                        + String.join(",", Collections.nCopies(chunk.size(), "?")) + ")";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setString(i + 1, chunk.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(readRow(rs));
                        }
                    }
                }
            }
        }
        return out;
    }

    private static StateRow readRow(ResultSet rs) throws SQLException {
        return new StateRow(rs.getString("item_id"), rs.getDouble("mid_price"), rs.getDouble("mid_yesterday"),
                rs.getInt("frozen") != 0, rs.getLong("version"), rs.getLong("updated_at"));
    }

    static StateRow lockedRow(Tx tx, String id) throws SQLException {
        if (!tx.lock("rb_state", "item_id", id)) {
            return null;
        }
        // a plain read could show what the row was before the wait for the lock
        try (PreparedStatement ps = tx.connection().prepareStatement(SELECT_ROW + " WHERE item_id = ?"
                + tx.dialect().forUpdate())) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readRow(rs) : null;
            }
        }
    }

    static StateRow writeMid(Tx tx, StateRow row, double mid, long now) throws SQLException {
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "UPDATE rb_state SET mid_price = ?, updated_at = ?, version = version + 1 WHERE item_id = ?")) {
            ps.setDouble(1, mid);
            ps.setLong(2, now);
            ps.setString(3, row.id());
            ps.executeUpdate();
        }
        return new StateRow(row.id(), mid, row.midYesterday(), row.frozen(), row.version() + 1, now);
    }

    /**
     * Applies a trade's market impact and logs it, priced from the row as it is now. The caller moves the
     * money and items at {@code quotedMid}; the trade is refused when the price has since moved by
     * more than half the spread, which keeps a stale quote from ever beating the spread. {@code curve} is the
     * one the trade was quoted on, so its spread is the player's own after any mayor perk. {@code profile} is the
     * one the player trades on, or null.
     */
    public TradeOutcome trade(Curve curve, TradeSide side, long qty, double quotedMid, UUID player, UUID profile,
                              double total) throws SQLException {
        return trade(curve, side, qty, quotedMid, player, profile, total, null);
    }

    /**
     * As above, and writes down in the same transaction that its items and coins are still to be moved. With items a
     * storage is yet to give, the price stays until {@link #took}.
     */
    public TradeOutcome trade(Curve curve, TradeSide side, long qty, double quotedMid, UUID player, UUID profile,
                              double total, TradeStore.Begin begin) throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> {
            StateRow row = lockedRow(tx, curve.stateId());
            TradeOutcome refused = refused(row, curve, quotedMid);
            if (refused != null) {
                return refused;
            }
            boolean later = begin != null && begin.items() == TradeStore.Items.STORAGE_ASKED;
            double after = after(row, curve, side, qty);
            StateRow written = later ? row : writeMid(tx, row, curve.toStored(after), now);
            long logId = log(tx, player, profile, curve.id(), side, qty, after, total, now);
            if (begin != null) {
                TradeStore.insert(tx, logId, player, profile, curve.id(), side, qty, total, begin, curve.stateId(),
                        written.mid() / row.mid(), now);
            }
            return new TradeOutcome(TradeOutcome.Status.OK, written, logId);
        });
    }

    /**
     * The storage has given the items of a trade: now it moves the price, unless that has gone away from the quote
     * meanwhile. Then the trade stays on record as it was.
     */
    public TradeOutcome took(Curve curve, TradeSide side, long qty, double quotedMid, long id, double purse)
            throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> {
            StateRow row = lockedRow(tx, curve.stateId());
            TradeOutcome refused = refused(row, curve, quotedMid);
            if (refused != null) {
                return refused;
            }
            if (tx.lockAll("rb_trade_moves", "id", List.of(id)).isEmpty()) {
                return new TradeOutcome(TradeOutcome.Status.MISSING, row, 0);
            }
            double after = after(row, curve, side, qty);
            StateRow written = writeMid(tx, row, curve.toStored(after), now);
            TradeStore.took(tx, id, purse, written.mid() / row.mid(), now);
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE rb_transactions SET unit_mid = ? WHERE id = ?")) {
                ps.setDouble(1, after);
                ps.setLong(2, id);
                ps.executeUpdate();
            }
            return new TradeOutcome(TradeOutcome.Status.OK, written, id);
        });
    }

    private static TradeOutcome refused(StateRow row, Curve curve, double quotedMid) {
        if (row == null) {
            return new TradeOutcome(TradeOutcome.Status.MISSING, null, 0);
        }
        if (row.frozen()) {
            return new TradeOutcome(TradeOutcome.Status.FROZEN, row, 0);
        }
        double fresh = curve.clamp(curve.fromStored(row.mid()));
        return Math.abs(fresh - quotedMid) > tolerance(curve, quotedMid)
                ? new TradeOutcome(TradeOutcome.Status.PRICE_MOVED, row, 0) : null;
    }

    private static double after(StateRow row, Curve curve, TradeSide side, long qty) {
        double fresh = curve.clamp(curve.fromStored(row.mid()));
        return side == TradeSide.BUY ? PricingEngine.midAfterBuy(curve, fresh, qty)
                : PricingEngine.midAfterSell(curve, fresh, qty);
    }

    static double tolerance(Curve curve, double quotedMid) {
        return Math.max(quotedMid * curve.spread() / 2.0, quotedMid * 1e-9);
    }

    /**
     * Takes back a trade that was not carried out: undoes exactly what it did to the price, which is less than its
     * quantity says where the price met its floor or ceiling, and deletes its record and log row. Does nothing more
     * when those are gone already.
     */
    public StateRow undo(Curve curve, long logId) throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> undo(tx, curve, logId, now));
    }

    private static StateRow undo(Tx tx, Curve curve, long logId, long now) throws SQLException {
        StateRow row = lockedRow(tx, curve.stateId());
        Double factor = TradeStore.factor(tx, logId);
        TradeStore.delete(tx, List.of(logId));
        try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_transactions WHERE id = ?")) {
            ps.setLong(1, logId);
            ps.executeUpdate();
        }
        if (row == null || factor == null || factor == 1) {
            return row;
        }
        return writeMid(tx, row, curve.toStored(curve.clamp(curve.fromStored(row.mid() / factor))), now);
    }

    /** A trade that turned out not to have happened. {@code curve} is null when the item is no longer listed. */
    public record Undone(Curve curve, long id) {
    }

    /** Coins without the noise of adding and subtracting doubles. */
    public static double clean(double coins) {
        return java.math.BigDecimal.valueOf(coins).setScale(6, java.math.RoundingMode.HALF_EVEN).doubleValue();
    }

    /**
     * Ends trades that were cut off: takes back those that did not happen, keeps {@code coins} for the player (below
     * zero they are taken), and leaves the questions for staff. Returns the prices that changed. All or nothing: null,
     * with nothing done, when one of them has been ended already.
     */
    public List<StateRow> settleTrades(UUID player, UUID profile, Collection<Long> ids, Collection<Undone> undone, double coins,
                                List<TradeStore.Check> checks) throws SQLException {
        long now = System.currentTimeMillis();
        List<Undone> inOrder = undone.stream().filter(trade -> trade.curve() != null)
                .sorted(java.util.Comparator.comparing(trade -> trade.curve().stateId())).toList();
        return db.inTransaction(tx -> {
            // the prices first, in one order, as every trade locks them
            for (String item : inOrder.stream().map(trade -> trade.curve().stateId()).distinct().toList()) {
                lockedRow(tx, item);
            }
            Set<Long> there = tx.lockAll("rb_trade_moves", "id", ids);
            if (there.size() < ids.size()) {
                return null;
            }
            Map<String, StateRow> prices = new LinkedHashMap<>();
            for (Undone trade : inOrder) {
                StateRow row = undo(tx, trade.curve(), trade.id(), now);
                if (row != null) {
                    prices.put(row.id(), row);
                }
            }
            // no longer listed, so there is no price to move back
            for (Undone trade : undone) {
                if (trade.curve() == null) {
                    try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_transactions WHERE id = ?")) {
                        ps.setLong(1, trade.id());
                        ps.executeUpdate();
                    }
                }
            }
            TradeStore.delete(tx, ids);
            if (coins != 0) {
                insertReturns(tx, player, List.of(PendingReturn.ofCoins(TradeStore.KEPT, coins, profile)), UUID.randomUUID().toString());
            }
            for (TradeStore.Check check : checks) {
                TradeStore.ask(tx, check);
            }
            return List.copyOf(prices.values());
        });
    }

    /** Trades that are not known to be saved yet. */
    public TradeStore trades() {
        return trades;
    }

    static long log(Tx tx, UUID player, UUID profile, String itemId, TradeSide side, long qty, double unitMid,
                    double total, long ts) throws SQLException {
        String sql = "INSERT INTO rb_transactions (ts, player, item_id, side, quantity, unit_mid, total, profile)"
                + " VALUES (?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = tx.connection().prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, ts);
            ps.setString(2, player.toString());
            ps.setString(3, itemId);
            ps.setInt(4, side == TradeSide.BUY ? 0 : 1);
            ps.setLong(5, qty);
            ps.setDouble(6, unitMid);
            ps.setDouble(7, total);
            ps.setString(8, profile == null ? null : profile.toString());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0;
            }
        }
    }

    /**
     * One stack, or an amount of coins, waiting for a player who left or changed profile during a trade. Coins below
     * zero are still to be taken from them.
     * {@code profile} is the profile the trade began on, or null when that is not known or there are none.
     */
    public record PendingReturn(String itemId, byte[] stack, UUID profile, double coins) {

        private static final byte[] NO_STACK = {};

        public PendingReturn(String itemId, byte[] stack, UUID profile) {
            this(itemId, stack, profile, 0);
        }

        public static PendingReturn ofCoins(String itemId, double coins, UUID profile) {
            return new PendingReturn(itemId, NO_STACK, profile, coins);
        }
    }

    /** Keeps stacks and coins for a player who is not there to take them. */
    public void addReturns(UUID player, List<PendingReturn> stacks) throws SQLException {
        addReturns(player, stacks, UUID.randomUUID().toString());
    }

    /** As above; does nothing when the database already has rows with this {@code ref}. */
    public void addReturns(UUID player, List<PendingReturn> stacks, String ref) throws SQLException {
        addReturns(player, stacks, ref, null);
    }

    /** As above, and ends the trade they come from. */
    public void addReturns(UUID player, List<PendingReturn> stacks, String ref, Long trade) throws SQLException {
        db.inTransaction(tx -> {
            if (exists(tx.connection(), "SELECT 1 FROM rb_returns WHERE ref = ?", ref)) {
                return null;
            }
            // no longer on record: another server has given up on this one and settled it
            if (trade != null && TradeStore.delete(tx, List.of(trade)) == 0) {
                return null;
            }
            insertReturns(tx, player, stacks, ref);
            return null;
        });
    }

    static void insertReturns(Tx tx, UUID player, List<PendingReturn> stacks, String ref) throws SQLException {
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = tx.connection().prepareStatement(
                "INSERT INTO rb_returns (player, item_id, stack, ts, profile, coins, ref) VALUES (?,?,?,?,?,?,?)")) {
            for (PendingReturn stack : stacks) {
                ps.setString(1, player.toString());
                ps.setString(2, stack.itemId());
                ps.setBytes(3, stack.stack());
                ps.setLong(4, now);
                ps.setString(5, stack.profile() == null ? null : stack.profile().toString());
                ps.setDouble(6, stack.coins());
                ps.setString(7, ref);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /**
     * Removes and returns what is kept for a player on one profile, in one transaction, so with servers sharing
     * the database only one of them hands it over. {@code beforeRemoval} sees each stack before the removal
     * commits. Null takes what belongs to no profile.
     */
    public List<PendingReturn> takeReturns(UUID player, UUID profile, Consumer<PendingReturn> beforeRemoval)
            throws SQLException {
        return takeReturns(player, profile, null, beforeRemoval).rows();
    }

    /**
     * What was taken from the returns; {@code record} is the number their coins are on record with, or 0, and
     * {@code owes} whether some are left to be taken from the player.
     */
    public record Taken(List<PendingReturn> rows, double coins, long record, boolean owes) {
    }

    /**
     * As above, and writes the coins down with the open trades until they have been paid. Of coins the player owes,
     * what is not in their purse stays.
     */
    public Taken takeReturns(UUID player, UUID profile, TradeStore.Begin begin, Consumer<PendingReturn> beforeRemoval)
            throws SQLException {
        return db.inTransaction(tx -> {
            List<PendingReturn> out = new ArrayList<>();
            List<Long> ids = new ArrayList<>();
            String lock = db.dialect().forUpdate();
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT id, item_id, stack, coins FROM rb_returns WHERE player = ?"
                            + (profile == null ? " AND profile IS NULL" : " AND profile = ?") + " ORDER BY id" + lock)) {
                ps.setString(1, player.toString());
                if (profile != null) {
                    ps.setString(2, profile.toString());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getLong(1));
                        out.add(new PendingReturn(rs.getString(2), rs.getBytes(3), profile, rs.getDouble(4)));
                    }
                }
            }
            out.forEach(beforeRemoval);
            if (!ids.isEmpty()) {
                try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_returns WHERE id = ?")) {
                    for (long id : ids) {
                        ps.setLong(1, id);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            double all = clean(out.stream().mapToDouble(PendingReturn::coins).sum());
            double coins = begin == null ? all : Math.max(all, -Math.max(0, begin.purse()));
            double left = clean(all - coins);
            if (left < 0) {
                insertReturns(tx, player, List.of(PendingReturn.ofCoins(TradeStore.KEPT, left, profile)),
                        UUID.randomUUID().toString());
            }
            if (begin == null || coins == 0) {
                return new Taken(out, coins, 0, left < 0);
            }
            long now = System.currentTimeMillis();
            TradeSide side = coins < 0 ? TradeSide.BUY : TradeSide.SELL;
            // open trades are numbered as the log is, so that they stay in order
            long record = log(tx, player, profile, TradeStore.KEPT, side, 0, 0, 0, now);
            try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM rb_transactions WHERE id = ?")) {
                ps.setLong(1, record);
                ps.executeUpdate();
            }
            TradeStore.insert(tx, record, player, profile, TradeStore.KEPT, side, 0, Math.abs(coins), begin,
                    TradeStore.KEPT, 1, now);
            return new Taken(out, coins, record, left < 0);
        });
    }

    /** Admin set or reset. {@code mid} must already be clamped. */
    public StateRow setMid(String id, double mid) throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> {
            StateRow row = lockedRow(tx, id);
            if (row == null) {
                return null;
            }
            // whatever trades did to the price before is gone with it
            TradeStore.wearOff(tx, Map.of(id, 0.0));
            return writeMid(tx, row, mid, now);
        });
    }

    public StateRow setFrozen(String id, boolean frozen) throws SQLException {
        long now = System.currentTimeMillis();
        return db.inTransaction(tx -> {
            StateRow row = lockedRow(tx, id);
            if (row == null) {
                return null;
            }
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE rb_state SET frozen = ?, updated_at = ?, version = version + 1 WHERE item_id = ?")) {
                ps.setInt(1, frozen ? 1 : 0);
                ps.setLong(2, now);
                ps.setString(3, id);
                ps.executeUpdate();
            }
            return new StateRow(id, row.mid(), row.midYesterday(), frozen, row.version() + 1, now);
        });
    }

    /**
     * One reversion step for every unfrozen item. A row a trade changed since it was read is skipped
     * (compare-and-set on its version); the next step reverts it. Returns the rows written.
     */
    public List<StateRow> revert(Collection<Curve> curves) throws SQLException {
        Map<String, Curve> byId = new HashMap<>();
        for (Curve curve : curves) {
            byId.put(curve.id(), curve);
        }
        List<StateRow> current = rows(byId.keySet());
        long now = System.currentTimeMillis();
        List<StateRow> planned = new ArrayList<>();
        for (StateRow row : current) {
            Curve curve = byId.get(row.id());
            if (row.frozen()) {
                continue;
            }
            double next = PricingEngine.revert(curve, curve.clamp(row.mid()));
            if (next != row.mid()) {
                planned.add(new StateRow(row.id(), next, row.midYesterday(), false, row.version() + 1, now));
            }
        }
        if (planned.isEmpty()) {
            return List.of();
        }
        return db.inTransaction(tx -> {
            List<StateRow> written = new ArrayList<>();
            try (PreparedStatement ps = tx.connection().prepareStatement("UPDATE rb_state SET mid_price = ?,"
                    + " updated_at = ?, version = version + 1 WHERE item_id = ? AND version = ? AND frozen = 0")) {
                // one at a time, not batched: a batch can report SUCCESS_NO_INFO (rewriteBatchedStatements),
                // which can't tell a row a trade changed in the meantime from one this step wrote
                for (StateRow row : planned) {
                    ps.setDouble(1, row.mid());
                    ps.setLong(2, now);
                    ps.setString(3, row.id());
                    ps.setLong(4, row.version() - 1);
                    if (ps.executeUpdate() > 0) {
                        written.add(row);
                    }
                }
            }
            TradeStore.wearOff(tx, written.stream().collect(java.util.stream.Collectors.toMap(StateRow::id,
                    row -> 1 - byId.get(row.id()).reversionRate())));
            return written;
        });
    }

    /**
     * Writes a price snapshot of every listed item when the newest one is at least {@code intervalMs} old,
     * then prunes history and the trade log older than {@code pruneBefore} (0 keeps everything). Returns
     * whether it wrote one.
     */
    public boolean snapshotIfDue(Collection<String> ids, long now, long intervalMs)
            throws SQLException {
        if (ids.isEmpty()) {
            return false;
        }
        // every snapshot covers every item, so one item's newest is the snapshot's; this reads the key
        // instead of scanning the whole table
        try (Connection c = pool.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT MAX(ts) FROM rb_history WHERE item_id = ?")) {
            ps.setString(1, ids.iterator().next());
            try (ResultSet rs = ps.executeQuery()) {
                long newest = rs.next() ? rs.getLong(1) : 0;
                if (newest > 0 && now - newest < intervalMs) {
                    return false;
                }
            }
        }
        List<StateRow> current = rows(ids);
        String sql = db.dialect().insertIgnore() + " INTO rb_history (item_id, ts, mid_price) VALUES (?,?,?)";
        db.inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(sql)) {
                for (StateRow row : current) {
                    ps.setString(1, row.id());
                    ps.setLong(2, now);
                    ps.setDouble(3, row.mid());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
        return true;
    }

    /**
     * Deletes snapshots and logged trades from before {@code before}, until {@code stop} says otherwise; what is
     * left then goes next time.
     */
    public void prune(long before, BooleanSupplier stop) throws SQLException {
        prune("rb_history", before, stop);
        // the trade log only feeds the 24h volume; idx_rb_tx_ts keeps this a range delete
        prune("rb_transactions", before, stop);
    }

    // A day at a time, oldest first, each in its own transaction: after history-retention-days is lowered there
    // can be millions of rows to go, and trades wait while one transaction deletes.
    private void prune(String table, long before, BooleanSupplier stop) throws SQLException {
        long oldest;
        try (Connection c = pool.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT MIN(ts) FROM " + table)) {
            oldest = rs.next() ? rs.getLong(1) : 0;
            if (rs.wasNull()) {
                return;
            }
        }
        while (oldest < before && !stop.getAsBoolean()) {
            long until = Math.min(before, oldest + DAY_MS);
            Long next = db.inTransaction(tx -> {
                try (PreparedStatement ps = tx.connection().prepareStatement("DELETE FROM " + table + " WHERE ts < ?")) {
                    ps.setLong(1, until);
                    ps.executeUpdate();
                }
                // skips days without rows
                try (Statement st = tx.connection().createStatement();
                     ResultSet rs = st.executeQuery("SELECT MIN(ts) FROM " + table)) {
                    long ts = rs.next() ? rs.getLong(1) : 0;
                    return rs.wasNull() ? null : ts;
                }
            });
            if (next == null) {
                return;
            }
            oldest = next;
        }
    }

    /**
     * {@code {midThen, low, high}} per item with a snapshot since {@code sinceTs}. With retention shorter
     * than the window, midThen is the oldest snapshot kept.
     */
    public Map<String, double[]> weekStats(long sinceTs) throws SQLException {
        Map<String, double[]> out = new HashMap<>();
        String range = "SELECT item_id, MIN(mid_price) lo, MAX(mid_price) hi "
                + "FROM rb_history" + byTimestamp() + " WHERE ts >= ? GROUP BY item_id";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(range)) {
            ps.setLong(1, sinceTs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("item_id"),
                            new double[]{0.0, rs.getDouble("lo"), rs.getDouble("hi")});
                }
            }
        }
        for (Map.Entry<String, Double> then : earliestMidSince(sinceTs).entrySet()) {
            double[] row = out.get(then.getKey());
            if (row != null) {
                row[0] = then.getValue();
            }
        }
        return out;
    }

    // for GROUP BY item_id the planner may walk the primary key in item order and read the whole table
    // (SQLite does without ANALYZE stats); the timestamp index reads only the window
    private String byTimestamp() {
        return db.dialect() == Dialect.MYSQL ? " FORCE INDEX (idx_rb_history_ts)" : " INDEXED BY idx_rb_history_ts";
    }

    /** Each item's mid at its earliest snapshot at or after {@code sinceTs}; items without one are absent. */
    public Map<String, Double> earliestMidSince(long sinceTs) throws SQLException {
        Map<String, Double> out = new HashMap<>();
        // PK (item_id, ts) makes the join unambiguous
        String sql = "SELECT h.item_id, h.mid_price FROM rb_history h "
                + "JOIN (SELECT item_id, MIN(ts) mts FROM rb_history" + byTimestamp()
                + " WHERE ts >= ? GROUP BY item_id) x "
                + "ON x.item_id = h.item_id AND x.mts = h.ts";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, sinceTs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("item_id"), rs.getDouble("mid_price"));
                }
            }
        }
        return out;
    }

    /**
     * Works out every item's 7-day and 24-hour figures from rb_history and stores them for {@link #stats},
     * so only one server has to read the history. Returns what it stored.
     */
    public Map<String, double[]> writeStats(long weekAgo, long dayAgo) throws SQLException {
        Map<String, double[]> week = weekStats(weekAgo);
        Map<String, Double> day = earliestMidSince(dayAgo);
        Map<String, double[]> out = new HashMap<>();
        week.forEach((id, w) -> out.put(id, new double[]{w[0], w[1], w[2], day.getOrDefault(id, 0.0)}));
        db.inTransaction(tx -> {
            try (Statement st = tx.connection().createStatement()) {
                st.executeUpdate("DELETE FROM rb_stats");
            }
            try (PreparedStatement ps = tx.connection().prepareStatement("INSERT INTO rb_stats"
                    + " (item_id, week_then, week_low, week_high, day_then) VALUES (?,?,?,?,?)")) {
                for (Map.Entry<String, double[]> row : out.entrySet()) {
                    ps.setString(1, row.getKey());
                    for (int i = 0; i < 4; i++) {
                        ps.setDouble(i + 2, row.getValue()[i]);
                    }
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
        return out;
    }

    /** {@code {midThen, low, high, midDayAgo}} per item as {@link #writeStats} last stored them; 0 when unknown. */
    public Map<String, double[]> stats() throws SQLException {
        Map<String, double[]> out = new HashMap<>();
        String sql = "SELECT item_id, week_then, week_low, week_high, day_then FROM rb_stats";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.put(rs.getString(1),
                        new double[]{rs.getDouble(2), rs.getDouble(3), rs.getDouble(4), rs.getDouble(5)});
            }
        }
        return out;
    }

    /** {@code {bought, sold}} per item over every server since {@code sinceTs}. */
    public Map<String, long[]> volumeSince(long sinceTs) throws SQLException {
        Map<String, long[]> out = new HashMap<>();
        String sql = "SELECT item_id, side, SUM(quantity) FROM rb_transactions WHERE ts >= ? GROUP BY item_id, side";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, sinceTs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long[] totals = out.computeIfAbsent(rs.getString(1), k -> new long[2]);
                    totals[rs.getInt(2) == 0 ? 0 : 1] += rs.getLong(3);
                }
            }
        }
        return out;
    }

    /** What players traded of one item: units and coins each way. */
    public record Flow(long bought, double paidByPlayers, long sold, double paidToPlayers) {

        public static final Flow NONE = new Flow(0, 0, 0, 0);

        /** Coins the item brought into the economy; negative when it took more out. */
        public double net() {
            return paidToPlayers - paidByPlayers;
        }

        public Flow plus(Flow other) {
            return new Flow(bought + other.bought, paidByPlayers + other.paidByPlayers, sold + other.sold,
                    paidToPlayers + other.paidToPlayers);
        }
    }

    /** {@link Flow} per item over every server since {@code sinceTs}. */
    public Map<String, Flow> flowSince(long sinceTs) throws SQLException {
        Map<String, Flow> out = new HashMap<>();
        String sql = "SELECT item_id, side, SUM(quantity), SUM(total) FROM rb_transactions WHERE ts >= ?"
                + " GROUP BY item_id, side";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, sinceTs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Flow side = rs.getInt(2) == 0 ? new Flow(rs.getLong(3), rs.getDouble(4), 0, 0)
                            : new Flow(0, 0, rs.getLong(3), rs.getDouble(4));
                    out.merge(rs.getString(1), side, Flow::plus);
                }
            }
        }
        return out;
    }

    /**
     * Profiles, whoever's or only this player's, that orders or kept things belong to. {@code most} caps the list.
     */
    public List<UUID> profilesWithThings(Connection c, UUID player, int most) throws SQLException {
        String who = " WHERE profile IS NOT NULL" + (player == null ? "" : " AND player = ?");
        try (PreparedStatement ps = c.prepareStatement("SELECT profile FROM rb_orders" + who
                + " UNION SELECT profile FROM rb_returns" + who + " LIMIT " + most)) {
            if (player != null) {
                ps.setString(1, player.toString());
                ps.setString(2, player.toString());
            }
            List<UUID> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(UUID.fromString(rs.getString(1)));
                }
            }
            return out;
        }
    }

    public List<UUID> profilesWithThings(UUID player) throws SQLException {
        try (Connection c = pool.getConnection()) {
            return profilesWithThings(c, player, 100);
        }
    }

    /** One logged trade. */
    public record LoggedTrade(long ts, String itemId, TradeSide side, long quantity, double total) {
    }

    /**
     * A player's trades over every server, newest first, as far back as the trade log is kept. With a profile only
     * those made on it, and those from before trades were logged with one.
     */
    public List<LoggedTrade> history(UUID player, UUID profile, int limit, int offset) throws SQLException {
        List<LoggedTrade> out = new ArrayList<>();
        String sql = "SELECT ts, item_id, side, quantity, total FROM rb_transactions WHERE player = ?"
                + (profile == null ? "" : " AND (profile = ? OR profile IS NULL)") + " ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int at = 1;
            ps.setString(at++, player.toString());
            if (profile != null) {
                ps.setString(at++, profile.toString());
            }
            ps.setInt(at++, limit);
            ps.setInt(at, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new LoggedTrade(rs.getLong(1), rs.getString(2),
                            rs.getInt(3) == 0 ? TradeSide.BUY : TradeSide.SELL, rs.getLong(4), rs.getDouble(5)));
                }
            }
        }
        return out;
    }

    /**
     * Thins the price history from {@code from} up to {@code before}: of each item's snapshots in an hour the first
     * stays and, with {@code keepExtremes}, the lowest and the highest. Goes a quarter of a day per transaction so
     * trades get in between. Returns where it got to when {@code stop} ended it, otherwise {@code before}.
     */
    public long thinHistory(long from, long before, boolean keepExtremes, BooleanSupplier stop) throws SQLException {
        long at = oldestSnapshot(from);
        while (at < before) {
            if (stop.getAsBoolean()) {
                return at;
            }
            long start = at;
            long until = Math.min(before, start - start % HOUR_MS + THIN_CHUNK_MS);
            db.inTransaction(tx -> {
                thinChunk(tx.connection(), start, until, keepExtremes);
                return null;
            });
            at = oldestSnapshot(until);      // skips a gap in the history
        }
        return before;
    }

    // the oldest snapshot from this time on, or Long.MAX_VALUE
    private long oldestSnapshot(long from) throws SQLException {
        try (Connection c = pool.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT MIN(ts) FROM rb_history WHERE ts >= ?")) {
            ps.setLong(1, from);
            try (ResultSet rs = ps.executeQuery()) {
                long ts = rs.next() ? rs.getLong(1) : 0;
                return rs.wasNull() ? Long.MAX_VALUE : ts;
            }
        }
    }

    // writes the few rows that stay again instead of naming the many that go
    private void thinChunk(Connection c, long from, long until, boolean keepExtremes) throws SQLException {
        Map<String, Hour> hours = new LinkedHashMap<>();
        int rows = 0;
        try (PreparedStatement ps = c.prepareStatement("SELECT item_id, ts, mid_price FROM rb_history" + byTimestamp()
                + " WHERE ts >= ? AND ts < ? ORDER BY ts")) {
            ps.setLong(1, from);
            ps.setLong(2, until);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows++;
                    Snapshot next = new Snapshot(rs.getString(1), rs.getLong(2), rs.getDouble(3));
                    hours.merge(next.itemId() + ' ' + next.ts() / HOUR_MS, new Hour(next, next, next), Hour::with);
                }
            }
        }
        Set<Snapshot> stay = new LinkedHashSet<>();
        for (Hour hour : hours.values()) {
            stay.add(hour.first());
            if (keepExtremes) {
                // a price that only repeats the first adds nothing
                if (hour.low().mid() < hour.first().mid()) {
                    stay.add(hour.low());
                }
                if (hour.high().mid() > hour.first().mid()) {
                    stay.add(hour.high());
                }
            }
        }
        if (stay.size() == rows) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM rb_history WHERE ts >= ? AND ts < ?")) {
            ps.setLong(1, from);
            ps.setLong(2, until);
            ps.executeUpdate();
        }
        List<Snapshot> left = List.copyOf(stay);
        for (int i = 0; i < left.size(); i += THIN_INSERT_ROWS) {
            List<Snapshot> some = left.subList(i, Math.min(left.size(), i + THIN_INSERT_ROWS));
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO rb_history (item_id, ts, mid_price) VALUES "
                    + String.join(",", Collections.nCopies(some.size(), "(?,?,?)")))) {
                int at = 1;
                for (Snapshot row : some) {
                    ps.setString(at++, row.itemId());
                    ps.setLong(at++, row.ts());
                    ps.setDouble(at++, row.mid());
                }
                ps.executeUpdate();
            }
        }
    }

    private record Snapshot(String itemId, long ts, double mid) {
    }

    private record Hour(Snapshot first, Snapshot low, Snapshot high) {
        Hour with(Hour later) {
            return new Hour(first, later.low.mid < low.mid ? later.low : low, later.high.mid > high.mid ? later.high : high);
        }
    }

    /**
     * Each item's average mid in each of the {@code steps} spans of {@code stepMs} from {@code sinceTs} on; 0 for
     * a span without a snapshot. Spans of more than an hour count the first snapshot of each hour, so a price counts
     * the same before and after {@link #thinHistory}.
     */
    public Map<String, double[]> priceSteps(long sinceTs, long stepMs, int steps) throws SQLException {
        Map<String, double[]> out = new HashMap<>();
        String divide = db.dialect() == Dialect.MYSQL ? " DIV " : " / ";
        String range = " FROM rb_history" + byTimestamp() + " WHERE ts >= ? AND ts < ?";
        String from = stepMs <= HOUR_MS ? range : " FROM rb_history h JOIN (SELECT item_id AS id, MIN(ts) AS first" + range
                + " GROUP BY item_id, ts" + divide + HOUR_MS + ") x ON h.item_id = x.id AND h.ts = x.first";
        String sql = "SELECT item_id, (ts - " + sinceTs + ")" + divide + stepMs + " AS step, AVG(mid_price)" + from
                + " GROUP BY item_id, step";
        try (Connection c = pool.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, sinceTs);
            ps.setLong(2, sinceTs + stepMs * steps);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.computeIfAbsent(rs.getString(1), id -> new double[steps])[rs.getInt(2)] = rs.getDouble(3);
                }
            }
        }
        return out;
    }
}
