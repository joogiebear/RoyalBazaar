package com.mystipixel.royalbazaar.data;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SqliteDatabaseTest extends DatabaseScenarios {

    @Override
    void configureStorage(YamlConfiguration storage) {
        storage.set("type", "SQLITE");
        storage.set("sqlite-file", "shared.db");
    }

    @Test
    void anExistingDatabaseFromBeforeSharingKeepsItsPrices() throws Exception {
        String url = "jdbc:sqlite:" + dataFolder.resolve("old.db").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE rb_state (item_id VARCHAR(96) PRIMARY KEY, mid_price DOUBLE PRECISION"
                    + " NOT NULL, mid_yesterday DOUBLE PRECISION NOT NULL, updated_at BIGINT NOT NULL)");
            st.executeUpdate("INSERT INTO rb_state VALUES ('minecraft:wheat', 17.5, 16, 123)");
        }
        YamlConfiguration storage = new YamlConfiguration();
        storage.set("type", "SQLITE");
        storage.set("sqlite-file", "old.db");
        BazaarDatabase upgraded = new BazaarDatabase(dataFolder.toFile(), storage, LOG);
        upgraded.init();
        try {
            upgraded.seed(List.of(WHEAT));
            var row = row(upgraded, WHEAT);
            assertEquals(17.5, row.mid(), 1e-9);
            assertEquals(16, row.midYesterday(), 1e-9);
            assertFalse(row.frozen());
            assertEquals(0, row.version());
            assertTrue(upgraded.trade(WHEAT, com.mystipixel.royalbazaar.market.TradeSide.BUY, 1, 17.5, PLAYER, null, 18).ok());
        } finally {
            upgraded.close();
        }
    }

    @Test
    void aVersionOneDatabaseGetsTheHistoryIndexAndStatsTable() throws Exception {
        a.close();
        b.close();
        String url = "jdbc:sqlite:" + dataFolder.resolve("shared.db").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            st.executeUpdate("DROP INDEX idx_rb_history_ts");
            st.executeUpdate("DROP TABLE rb_stats");
            st.executeUpdate("UPDATE rb_schema_version SET version = 1");
        }
        a = open();
        b = open();
        assertTrue(hasIndex(a, "rb_history", "idx_rb_history_ts"));
        assertTrue(a.stats().isEmpty());
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT version FROM rb_schema_version")) {
            assertTrue(rs.next());
            assertEquals(BazaarDatabase.SCHEMA_VERSION, rs.getInt(1));
        }
    }

    @Test
    void aVersionThreeDatabaseKeepsItsReturns() throws Exception {
        java.util.UUID seller = java.util.UUID.randomUUID();
        a.close();
        b.close();
        String url = "jdbc:sqlite:" + dataFolder.resolve("shared.db").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE rb_returns DROP COLUMN profile");
            st.executeUpdate("UPDATE rb_schema_version SET version = 3");
            st.executeUpdate("INSERT INTO rb_returns (player, item_id, stack, ts) VALUES ('" + seller
                    + "', 'minecraft:wheat', x'01', 5)");
        }
        a = open();
        b = open();
        var kept = a.takeReturns(seller, null, stack -> { });
        assertEquals(1, kept.size());
        assertNull(kept.getFirst().profile());
    }

    @Test
    void aVersionFourDatabaseGetsTheOrderTables() throws Exception {
        a.close();
        b.close();
        String url = "jdbc:sqlite:" + dataFolder.resolve("shared.db").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            for (String table : List.of("rb_orders", "rb_order_items", "rb_order_moves")) {
                st.executeUpdate("DROP TABLE " + table);
            }
            st.executeUpdate("UPDATE rb_schema_version SET version = 4");
            st.executeUpdate("UPDATE rb_state SET mid_price = 12.5 WHERE item_id = 'minecraft:wheat'");
        }
        a = open();
        b = open();
        assertEquals(12.5, row(a, WHEAT).mid(), 1e-9);
        assertEquals(List.of(), b.orders().open());
        assertTrue(hasIndex(a, "rb_orders", "idx_rb_orders_status"));
    }

    @Test
    void aVersionSixDatabaseGetsTheTradeRecords() throws Exception {
        a.close();
        b.close();
        String url = "jdbc:sqlite:" + dataFolder.resolve("shared.db").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            st.executeUpdate("DROP TABLE rb_trade_moves");
            st.executeUpdate("DROP TABLE rb_trade_checks");
            st.executeUpdate("UPDATE rb_schema_version SET version = 6");
        }
        a = open();
        b = open();
        assertEquals(List.of(), b.trades().checks(PLAYER));
        assertTrue(hasIndex(a, "rb_trade_moves", "idx_rb_trade_moves_player"));
        a.addReturns(PLAYER, List.of(BazaarDatabase.PendingReturn.ofCoins("minecraft:wheat", 3, null)));
        assertEquals(3, a.takeReturns(PLAYER, null, new TradeStore.Begin("a", "run", 1, TradeStore.Items.STORAGE_TOOK),
                stack -> { }).coins());
    }

    @Test
    void startingCompactsAFileMostlyMadeOfPrunedHistory() throws Exception {
        a.close();
        b.close();
        String url = "jdbc:sqlite:" + dataFolder.resolve("shared.db").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            st.executeUpdate("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 20000)"
                    + " INSERT INTO rb_history SELECT 'minecraft:wheat', i, 10 FROM n");
            st.executeUpdate("DELETE FROM rb_history");
        }
        long[] pruned = pages(url);
        assertTrue(pruned[1] * 4 >= pruned[0], "the prune left most of the file free");

        a = open();
        java.nio.file.Path wal = dataFolder.resolve("shared.db-wal");
        assertTrue(!java.nio.file.Files.exists(wal) || java.nio.file.Files.size(wal) == 0,
                "the rebuilt copy does not stay behind in the WAL file");
        b = open();
        long[] compacted = pages(url);
        assertEquals(0, compacted[1]);
        assertTrue(compacted[0] < pruned[0] - pruned[1] + 10, "the free pages are gone from the file");
        assertEquals(10, row(a, WHEAT).mid(), 1e-9);
    }

    /** {@code {page_count, freelist_count}} of the file. */
    private static long[] pages(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            long[] out = new long[2];
            String[] names = {"page_count", "freelist_count"};
            for (int i = 0; i < 2; i++) {
                try (java.sql.ResultSet rs = st.executeQuery("PRAGMA " + names[i])) {
                    rs.next();
                    out[i] = rs.getLong(1);
                }
            }
            return out;
        }
    }
}
