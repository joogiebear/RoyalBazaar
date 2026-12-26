package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalbazaar.data.BazaarDatabase.TradeOutcome;
import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.PricingEngine;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeSide;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** Two servers sharing one database, each with its own pool, as two Paper servers would be. */
abstract class DatabaseScenarios {

    static final Logger LOG = Logger.getLogger("DatabaseScenarios");
    static final Curve WHEAT = new Curve("minecraft:wheat", 10, 0.05, 1000, 0.02, 1, 100);
    // spread so wide no quote in the concurrency test goes stale
    static final Curve LOOSE = new Curve("minecraft:carrot", 10, 1.0, 1000, 0.02, 1, 100);
    static final UUID PLAYER = UUID.randomUUID();

    @TempDir
    Path dataFolder;
    BazaarDatabase a;
    BazaarDatabase b;

    abstract void configureStorage(YamlConfiguration storage) throws Exception;

    BazaarDatabase open() throws Exception {
        YamlConfiguration storage = new YamlConfiguration();
        configureStorage(storage);
        BazaarDatabase database = new BazaarDatabase(dataFolder.toFile(), storage, LOG);
        database.init();
        return database;
    }

    @BeforeEach
    void start() throws Exception {
        a = open();
        b = open();
        a.seed(List.of(WHEAT, LOOSE));
        b.seed(List.of(WHEAT, LOOSE));
    }

    @AfterEach
    void stop() {
        a.close();
        b.close();
    }

    static StateRow row(BazaarDatabase database, Curve curve) throws SQLException {
        return database.rows(List.of(curve.id())).getFirst();
    }

    static long count(BazaarDatabase database, String table) throws SQLException {
        try (Connection c = database.dataSource().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void keptReturnsAreHandedOverOnceAcrossServers() throws Exception {
        UUID seller = UUID.randomUUID();
        a.addReturns(seller, List.of(new BazaarDatabase.PendingReturn("minecraft:wheat", new byte[]{1, 2, 3}, null),
                new BazaarDatabase.PendingReturn("minecraft:wheat", new byte[]{4}, null)));
        assertThrows(IllegalStateException.class, () -> b.takeReturns(seller, null, stack -> {
            throw new IllegalStateException("not logged");
        }));
        List<String> seen = new ArrayList<>();
        List<BazaarDatabase.PendingReturn> first = b.takeReturns(seller, null, stack -> seen.add(stack.itemId()));
        assertEquals(List.of("minecraft:wheat", "minecraft:wheat"), seen, "kept until every stack was seen");
        assertEquals(2, first.size());
        assertArrayEquals(new byte[]{1, 2, 3}, first.get(0).stack());
        assertEquals(0, a.takeReturns(seller, null, stack -> { }).size(), "taken once, by one server");
        assertEquals(0, a.takeReturns(PLAYER, null, stack -> { }).size());
    }

    @Test
    void keptReturnsWaitForTheProfileTheyCameFrom() throws Exception {
        UUID seller = UUID.randomUUID();
        UUID mine = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID heir = UUID.randomUUID();
        a.addReturns(seller, List.of(new BazaarDatabase.PendingReturn("minecraft:wheat", new byte[]{1}, mine),
                new BazaarDatabase.PendingReturn("minecraft:coal", new byte[]{2}, null)));
        assertEquals(List.of(), ids(b.takeReturns(seller, other, stack -> { })));
        assertEquals(List.of("minecraft:coal"), ids(b.takeReturns(seller, null, stack -> { })), "only what has no profile");
        List<BazaarDatabase.PendingReturn> back = b.takeReturns(seller, mine, stack -> { });
        assertEquals(List.of("minecraft:wheat"), ids(back));
        assertEquals(mine, back.getFirst().profile());

        a.addReturns(seller, List.of(back.getFirst(), BazaarDatabase.PendingReturn.ofCoins("minecraft:wheat", 12.5, mine)));
        move(ProfileKey.of(seller, mine), ProfileKey.of(heir, other), ProfileRows.Why.COOP_CLAIM);
        move(ProfileKey.of(seller, mine), ProfileKey.of(heir, other), ProfileRows.Why.COOP_CLAIM);
        assertEquals(List.of(), ids(b.takeReturns(seller, mine, stack -> { })));
        List<BazaarDatabase.PendingReturn> moved = b.takeReturns(heir, other, stack -> { });
        assertEquals(List.of("minecraft:wheat", "minecraft:wheat"), ids(moved));
        assertEquals(12.5, moved.get(1).coins(), 1e-9);
    }

    private static final ProfileThings NOBODYS = new ProfileThings(null, "run", "a", java.util.logging.Logger.getLogger("test"));

    private void move(ProfileKey from, ProfileKey to, ProfileRows.Why why) throws SQLException {
        a.transactions().inTransaction(tx -> {
            NOBODYS.move(tx, from, to, why);
            return null;
        });
    }

    private void delete(UUID player, UUID profile) throws SQLException {
        a.transactions().inTransaction(tx -> {
            NOBODYS.delete(tx, ProfileKey.of(player, profile));
            return null;
        });
    }

    @Test
    void whatHasNoProfileMovesToOneAndBack() throws SQLException {
        UUID player = UUID.randomUUID();
        UUID profile = UUID.randomUUID();
        ProfileKey none = new ProfileKey(player, null);
        ProfileKey own = ProfileKey.of(player, profile);
        ProfileThings things = new ProfileThings(a, "run", "a", java.util.logging.Logger.getLogger("test"));
        try (Connection c = a.dataSource().getConnection()) {
            assertFalse(things.anyProfileRows(c));
            assertFalse(things.hasRows(c, none));
        }
        long id = buyOrder(player, null, "m1", 11, 5);
        a.addReturns(player, List.of(new BazaarDatabase.PendingReturn("minecraft:coal", new byte[]{2}, null)));
        try (Connection c = a.dataSource().getConnection()) {
            assertFalse(things.anyProfileRows(c));
            assertTrue(things.hasRows(c, none));
            assertFalse(things.hasRows(c, own));
            assertEquals(List.of(player), things.playersWithOldRows(c, 10));
        }
        move(none, own, ProfileRows.Why.OLD_DATA);
        assertEquals(profile, a.orders().order(id).profile());
        assertEquals(List.of(profile), a.profilesWithThings(player));
        try (Connection c = a.dataSource().getConnection()) {
            assertTrue(things.anyProfileRows(c));
            assertFalse(things.hasRows(c, none));
            assertTrue(things.hasRows(c, own));
            assertEquals(List.of(), things.playersWithOldRows(c, 10));
        }
        move(own, none, ProfileRows.Why.HAND_BACK);
        assertNull(a.orders().order(id).profile());
        assertEquals(List.of("minecraft:coal"), ids(a.takeReturns(player, null, stack -> { })));
    }

    @Test
    void tradesAreListedForTheProfileTheyWereMadeOn() throws SQLException {
        UUID player = UUID.randomUUID();
        UUID coop = UUID.randomUUID();
        UUID own = UUID.randomUUID();
        a.trade(WHEAT, TradeSide.BUY, 1, row(a, WHEAT).mid(), player, null, 10);
        a.trade(WHEAT, TradeSide.BUY, 2, row(a, WHEAT).mid(), player, coop, 20);
        a.trade(WHEAT, TradeSide.BUY, 3, row(a, WHEAT).mid(), player, own, 30);
        assertEquals(3, a.history(player, null, 10, 0).size(), "staff see all");
        assertEquals(List.of(3L, 1L), a.history(player, own, 10, 0).stream().map(BazaarDatabase.LoggedTrade::quantity).toList(),
                "and those from before profiles were logged");
        move(ProfileKey.of(player, coop), ProfileKey.of(player, own), ProfileRows.Why.COOP_PAYOUT);
        assertEquals(3, a.history(player, own, 10, 0).size());
        delete(player, own);
        assertEquals(3, a.history(player, null, 10, 0).size(), "the volumes still count them");
    }

    private static List<String> ids(List<BazaarDatabase.PendingReturn> stacks) {
        return stacks.stream().map(BazaarDatabase.PendingReturn::itemId).toList();
    }

    @Test
    void seedingTwiceKeepsTheFirstRow() throws SQLException {
        a.setMid(WHEAT.id(), 20);
        b.seed(List.of(WHEAT));
        assertEquals(20, row(b, WHEAT).mid(), 1e-9);
    }

    @Test
    void aTradeOnOneServerIsTheStartingPointForTheNext() throws SQLException {
        TradeOutcome first = a.trade(WHEAT, TradeSide.BUY, 64, 10, PLAYER, null, 700);
        assertTrue(first.ok());
        assertEquals(PricingEngine.midAfterBuy(WHEAT, 10, 64), first.row().mid(), 1e-9);
        assertEquals(1, first.row().version());
        TradeOutcome second = b.trade(WHEAT, TradeSide.SELL, 64, first.row().mid(), PLAYER, null, 600);
        assertTrue(second.ok());
        assertEquals(10, second.row().mid(), 1e-9, "buying then selling the same amount lands back at the start");
        assertEquals(2, row(a, WHEAT).version());
        assertEquals(2, count(a, "rb_transactions"));
        long[] volume = b.volumeSince(0).get(WHEAT.id());
        assertArrayEquals(new long[]{64, 64}, volume);
    }

    @Test
    void aQuoteThePriceHasMovedPastIsRefusedAndNothingIsWritten() throws SQLException {
        a.setMid(WHEAT.id(), 12);
        TradeOutcome refused = b.trade(WHEAT, TradeSide.BUY, 1, 10, PLAYER, null, 10);
        assertEquals(TradeOutcome.Status.PRICE_MOVED, refused.status());
        assertEquals(12, refused.row().mid(), 1e-9, "the refusal carries the fresh price");
        assertEquals(0, count(a, "rb_transactions"));
        assertEquals(12, row(a, WHEAT).mid(), 1e-9);
    }

    @Test
    void aQuoteWithinHalfTheSpreadStillTrades() throws SQLException {
        a.setMid(WHEAT.id(), 10.2);           // 2% away, half the spread is 2.5%
        assertTrue(b.trade(WHEAT, TradeSide.BUY, 1, 10, PLAYER, null, 10).ok());
    }

    @Test
    void aFreezeOnOneServerStopsTradesOnTheOther() throws SQLException {
        StateRow frozen = a.setFrozen(WHEAT.id(), true);
        assertTrue(frozen.frozen());
        TradeOutcome refused = b.trade(WHEAT, TradeSide.SELL, 1, 10, PLAYER, null, 10);
        assertEquals(TradeOutcome.Status.FROZEN, refused.status());
        assertTrue(row(b, WHEAT).frozen());
        a.setMid(WHEAT.id(), 40);
        assertTrue(a.revert(List.of(WHEAT)).isEmpty(), "a frozen price holds still");
        b.setFrozen(WHEAT.id(), false);
        assertTrue(a.trade(WHEAT, TradeSide.SELL, 1, 40, PLAYER, null, 40).ok());
    }

    @Test
    void anUnknownItemIsReportedMissing() throws SQLException {
        Curve unknown = new Curve("minecraft:dirt", 1, 0.05, 1000, 0.02, 0.1, 10);
        assertEquals(TradeOutcome.Status.MISSING, a.trade(unknown, TradeSide.BUY, 1, 1, PLAYER, null, 1).status());
    }

    @Test
    void undoPutsThePriceBackAndDropsTheLogRow() throws SQLException {
        TradeOutcome trade = a.trade(WHEAT, TradeSide.SELL, 500, 10, PLAYER, null, 3000);
        StateRow back = b.undo(WHEAT, TradeSide.SELL, 500, trade.logId());
        assertEquals(10, back.mid(), 1e-9);
        assertEquals(2, back.version());
        assertEquals(0, count(a, "rb_transactions"));
    }

    @Test
    void reversionMovesTowardBaseAndBumpsTheVersion() throws SQLException {
        a.setMid(WHEAT.id(), 20);
        List<StateRow> written = b.revert(List.of(WHEAT));
        assertEquals(1, written.size());
        StateRow reverted = written.getFirst();
        assertEquals(PricingEngine.revert(WHEAT, 20), reverted.mid(), 1e-9);
        assertTrue(reverted.mid() < 20);
        assertEquals(reverted.version(), row(a, WHEAT).version());
        assertEquals(reverted.mid(), row(a, WHEAT).mid(), 1e-9);
    }

    @Test
    void pricesAtBaseAreNotRewrittenEveryStep() throws SQLException {
        assertTrue(a.revert(List.of(WHEAT, LOOSE)).isEmpty(), "nothing to revert at the starting price");
        a.setMid(WHEAT.id(), 10.0005);           // a hair above base
        List<StateRow> written = a.revert(List.of(WHEAT, LOOSE));
        assertEquals(1, written.size());
        assertEquals(10, written.getFirst().mid(), "lands on base instead of creeping toward it");
        assertTrue(a.revert(List.of(WHEAT, LOOSE)).isEmpty());
    }

    @Test
    void aSnapshotIsWrittenOncePerIntervalWhicheverServerAsks() throws SQLException {
        List<String> ids = List.of(WHEAT.id(), LOOSE.id());
        assertTrue(a.snapshotIfDue(ids, 1_000_000, 60_000));
        assertFalse(b.snapshotIfDue(ids, 1_030_000, 60_000));
        assertEquals(2, count(a, "rb_history"));
        assertTrue(b.snapshotIfDue(ids, 1_060_000, 60_000));
        b.prune(1_000_001, () -> false);
        assertEquals(2, count(a, "rb_history"), "the older snapshot is pruned");
        assertEquals(10, b.earliestMidSince(0).get(WHEAT.id()), 1e-9);
    }

    @Test
    void pruningAlsoTrimsTheTradeLog() throws SQLException {
        a.trade(WHEAT, TradeSide.BUY, 1, 10, PLAYER, null, 10);
        a.prune(1, () -> false);
        assertEquals(1, count(a, "rb_transactions"), "kept while inside retention");
        a.prune(System.currentTimeMillis() + 1, () -> true);
        assertEquals(1, count(a, "rb_transactions"), "nothing is deleted once the server is stopping");
        a.prune(System.currentTimeMillis() + 1, () -> false);
        assertEquals(0, count(a, "rb_transactions"));
    }

    @Test
    void historyStatsWrittenByOneServerAreReadByTheOther() throws SQLException {
        List<String> ids = List.of(WHEAT.id(), LOOSE.id());
        a.snapshotIfDue(ids, 1_000_000, 60_000);
        a.setMid(WHEAT.id(), 14);
        a.snapshotIfDue(ids, 1_060_000, 60_000);
        a.setMid(WHEAT.id(), 12);
        a.snapshotIfDue(ids, 1_120_000, 60_000);
        Map<String, double[]> written = a.writeStats(1_000_000, 1_060_000);
        assertArrayEquals(new double[]{10, 10, 14, 14}, written.get(WHEAT.id()), 1e-9);
        assertArrayEquals(written.get(WHEAT.id()), b.stats().get(WHEAT.id()), 1e-9);
        a.writeStats(1_060_000, 1_120_000);
        assertArrayEquals(new double[]{14, 12, 14, 12}, b.stats().get(WHEAT.id()), 1e-9, "replaced, not added to");
        assertEquals(2, b.stats().size());
    }

    @Test
    void historyIsIndexedByTimestamp() throws SQLException {
        assertTrue(hasIndex(a, "rb_history", "idx_rb_history_ts"));
    }

    static boolean hasIndex(BazaarDatabase database, String table, String index) throws SQLException {
        try (Connection c = database.dataSource().getConnection();
             ResultSet rs = c.getMetaData().getIndexInfo(c.getCatalog(), null, table, false, true)) {
            while (rs.next()) {
                if (index.equalsIgnoreCase(rs.getString("INDEX_NAME"))) {
                    return true;
                }
            }
            return false;
        }
    }

    @Test
    void tradesFromBothServersAtOnceAreAllApplied() throws Exception {
        int perServer = 40;
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> done = new ArrayList<>();
            for (BazaarDatabase server : List.of(a, b)) {
                done.add(threads.submit(() -> {
                    go.await();
                    int ok = 0;
                    for (int i = 0; i < perServer; i++) {
                        double quoted = row(server, LOOSE).mid();
                        if (server.trade(LOOSE, TradeSide.BUY, 1, quoted, PLAYER, null, quoted).ok()) {
                            ok++;
                        }
                    }
                    return ok;
                }));
            }
            go.countDown();
            for (Future<Integer> result : done) {
                assertEquals(perServer, result.get(120, TimeUnit.SECONDS));
            }
        } finally {
            threads.shutdownNow();
        }
        StateRow end = row(a, LOOSE);
        assertEquals(2L * perServer, end.version(), "no trade overwrote another");
        assertEquals(10 * Math.exp(2.0 * perServer / LOOSE.elasticity()), end.mid(), 1e-6);
        assertEquals(2L * perServer, count(a, "rb_transactions"));
    }

    @Test
    void pruningWorksThroughManyDaysAndGapsButKeepsWhatIsNewer() throws SQLException {
        long day = 24L * 60 * 60 * 1000;
        List<String> ids = List.of(WHEAT.id());
        for (long d : new long[]{1, 2, 3, 40, 41, 100, 101}) {
            assertTrue(a.snapshotIfDue(ids, d * day, 60_000));
        }
        assertTrue(a.snapshotIfDue(ids, 102 * day, 60_000));
        a.prune(100 * day, () -> false);
        assertEquals(3, count(a, "rb_history"));
    }

    @Test
    void oldHistoryIsThinnedToOnePointAnHourAndTheWeekKeepsItsExtremes() throws SQLException {
        long hour = 60L * 60 * 1000;
        long start = 1_000 * 24 * hour;
        // 12 snapshots an hour: 10, 11, ... with a dip in the 6th and a peak in the 9th of every hour, two items
        try (Connection c = a.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement("INSERT INTO rb_history VALUES (?,?,?)")) {
            c.setAutoCommit(false);
            for (String id : List.of(WHEAT.id(), LOOSE.id())) {
                for (int i = 0; i < 12 * 48; i++) {
                    if (i / 12 >= 20 && i / 12 < 30) {
                        continue;                       // the server was off
                    }
                    ps.setString(1, id);
                    ps.setLong(2, start + i * hour / 12);
                    ps.setDouble(3, i % 12 == 5 ? 4 : i % 12 == 8 ? 30 : 10);
                    ps.addBatch();
                }
            }
            ps.executeBatch();
            c.commit();
        }
        Map<String, double[]> before = a.weekStats(start);
        Map<String, double[]> graph = a.priceSteps(start, 24 * hour, 2);
        long until = start + 40 * hour;
        assertEquals(start, a.thinHistory(0, until, true, () -> true), "stopped before the first piece");
        assertEquals(until, a.thinHistory(0, until, true, () -> false));
        assertEquals(2 * (30 * 3 + 8 * 12), count(a, "rb_history"));
        assertEquals(until, b.thinHistory(0, until, true, () -> false), "nothing left to do");
        assertEquals(2 * (30 * 3 + 8 * 12), count(a, "rb_history"));
        assertArrayEquals(graph.get(WHEAT.id()), a.priceSteps(start, 24 * hour, 2).get(WHEAT.id()), "the same graph");
        before.forEach((id, week) -> assertArrayEquals(week, assertDoesNotThrow(() -> a.weekStats(start)).get(id)));

        assertEquals(until, a.thinHistory(0, until, false, () -> false));
        assertEquals(2 * (30 + 8 * 12), count(a, "rb_history"));
        assertEquals(10, a.earliestMidSince(start).get(WHEAT.id()));
        assertArrayEquals(graph.get(WHEAT.id()), a.priceSteps(start, 24 * hour, 2).get(WHEAT.id()));
    }

    @Test
    void theMoneyFlowAddsUpBothSidesOverEveryServer() throws SQLException {
        long before = System.currentTimeMillis();
        a.trade(WHEAT, TradeSide.SELL, 20, 10, PLAYER, null, 190);
        b.trade(WHEAT, TradeSide.BUY, 5, row(b, WHEAT).mid(), PLAYER, null, 50);
        a.trade(LOOSE, TradeSide.BUY, 1, 10, PLAYER, null, 15);
        Map<String, BazaarDatabase.Flow> flow = a.flowSince(before);
        assertEquals(new BazaarDatabase.Flow(5, 50, 20, 190), flow.get(WHEAT.id()));
        assertEquals(140, flow.get(WHEAT.id()).net());
        assertEquals(-15, flow.get(LOOSE.id()).net());
        assertTrue(a.flowSince(System.currentTimeMillis() + 1000).isEmpty());
    }

    @Test
    void tradesOfALinkedItemMoveTheSharedPriceAndAreLoggedUnderTheirOwnName() throws SQLException {
        Curve bale = new Curve("minecraft:hay_block", 90, 0.05, WHEAT.elasticity() / 9, 0.02, 9, 900, 0,
                new Curve.Link(WHEAT.id(), 9));
        TradeOutcome sold = a.trade(bale, TradeSide.SELL, 2, 90, PLAYER, null, 170);
        assertTrue(sold.ok());
        assertEquals(WHEAT.id(), sold.row().id());
        assertEquals(PricingEngine.midAfterSell(WHEAT, 10, 18), row(b, WHEAT).mid(), 1e-9);
        assertEquals(170, a.flowSince(0).get("minecraft:hay_block").paidToPlayers());

        a.undo(bale, TradeSide.SELL, 2, sold.logId());
        assertEquals(10, row(b, WHEAT).mid(), 1e-9);
        assertEquals(TradeOutcome.Status.PRICE_MOVED, a.trade(bale, TradeSide.BUY, 1, 10, PLAYER, null, 10).status(),
                "a quote in wheat prices is not a quote for bales");
    }

    @Test
    void aPlayersTradesComeNewestFirstAndInPages() throws SQLException {
        a.trade(WHEAT, TradeSide.BUY, 1, 10, PLAYER, null, 11);
        b.trade(LOOSE, TradeSide.SELL, 2, 10, PLAYER, null, 12);
        a.trade(WHEAT, TradeSide.BUY, 9, row(a, WHEAT).mid(), UUID.randomUUID(), null, 99);
        List<BazaarDatabase.LoggedTrade> trades = a.history(PLAYER, null, 10, 0);
        assertEquals(List.of(LOOSE.id(), WHEAT.id()), trades.stream().map(BazaarDatabase.LoggedTrade::itemId).toList());
        assertEquals(TradeSide.SELL, trades.getFirst().side());
        assertEquals(12, trades.getFirst().total());
        assertEquals(List.of(trades.get(1)), a.history(PLAYER, null, 10, 1));
        assertEquals(1, a.history(PLAYER, null, 1, 0).size());
    }

    @Test
    void priceStepsAverageEachSpanAndLeaveEmptyOnesAtZero() throws SQLException {
        List<String> ids = List.of(WHEAT.id());
        a.snapshotIfDue(ids, 1_000, 0);
        a.setMid(WHEAT.id(), 20);
        a.snapshotIfDue(ids, 1_500, 0);
        a.snapshotIfDue(ids, 3_200, 0);
        a.snapshotIfDue(ids, 9_000, 0);
        assertArrayEquals(new double[]{15, 0, 20, 0}, a.priceSteps(1_000, 1_000, 4).get(WHEAT.id()), 1e-9);
    }

    // ---- buy and sell orders

    private static OrderStore.NewMove move(String id, int items, double coins) {
        return new OrderStore.NewMove(id, "one", "run", items, coins, 500);
    }

    private long buyOrder(UUID player, UUID profile, String move, double price, int qty) throws SQLException {
        long id = a.orders().place(new OrderStore.NewOrder(player, profile, WHEAT.id(), TradeSide.BUY, price, qty,
                price * qty, 0), List.of(), move(move, 0, price * qty), 7);
        assertTrue(a.orders().settle(move, true, true, 0.01));
        return id;
    }

    private long sellOrder(UUID player, UUID profile, String move, double price, int... lots) throws SQLException {
        List<OrderStore.Lot> stacks = new ArrayList<>();
        int qty = 0;
        for (int lot : lots) {
            stacks.add(new OrderStore.Lot(new byte[]{(byte) stacks.size()}, lot));
            qty += lot;
        }
        long id = a.orders().place(new OrderStore.NewOrder(player, profile, WHEAT.id(), TradeSide.SELL, price, qty, 0, 0),
                stacks, move(move, qty, 0), 7);
        assertTrue(a.orders().settle(move, true, true, 0.01));
        return id;
    }

    @Test
    void anOrderOpensOnceItsHandOverIsSettledAndIsGoneWhenItNeverHappened() throws SQLException {
        UUID player = UUID.randomUUID();
        OrderStore.NewOrder order = new OrderStore.NewOrder(player, null, WHEAT.id(), TradeSide.BUY, 11, 5, 55, 0);
        long id = a.orders().place(order, List.of(), move("m1", 0, 55), 7);
        assertEquals(Order.Status.PLACING, b.orders().order(id).status());
        assertTrue(b.orders().order(id).moving());
        assertEquals(List.of(), b.orders().open(), "not paid for yet");
        assertNull(b.orders().cancel(id, player, null));
        assertTrue(b.orders().settle("m1", null, true, 0.01));
        assertTrue(b.orders().settle("m1", null, false, 0.01), "settling again changes nothing");
        assertEquals(Order.Status.OPEN, a.orders().order(id).status());

        long never = a.orders().place(order, List.of(), move("m2", 0, 55), 7);
        assertTrue(a.orders().settle("m2", null, false, 0.01));
        assertNull(a.orders().order(never));
        assertEquals(-1, a.orders().place(order, List.of(), move("m3", 0, 55), 1), "no more than the limit");
        assertNull(a.orders().move("m3"));
        assertTrue(a.orders().place(new OrderStore.NewOrder(player, UUID.randomUUID(), WHEAT.id(), TradeSide.BUY, 11, 5,
                55, 0), List.of(), move("m4", 0, 55), 1) > 0, "each profile has its own limit");
    }

    @Test
    void ordersFillToTheirLimitAndMoveThePrice() throws SQLException {
        UUID player = UUID.randomUUID();
        long id = buyOrder(player, null, "m1", 11, 500);
        StateRow after = b.orders().fill(WHEAT, List.of(id), List.of()).row();
        Order order = a.orders().order(id);
        assertEquals(Order.Status.OPEN, order.status());
        assertTrue(order.filled() > 0 && order.filled() < 500);
        assertEquals(order.filled(), order.itemsReady());
        assertEquals(PricingEngine.buyCost(WHEAT, 10, order.filled()), order.traded(), 1e-6);
        assertEquals(PricingEngine.midAfterBuy(WHEAT, 10, order.filled()), after.mid(), 1e-9);
        assertEquals(after.mid(), row(a, WHEAT).mid(), 1e-9);
        long version = row(a, WHEAT).version();
        assertNull(a.orders().fill(WHEAT, List.of(id), List.of()).row(), "the price is past the limit now");
        assertEquals(version, row(a, WHEAT).version());

        a.setMid(WHEAT.id(), 5);
        a.orders().fill(WHEAT, List.of(id), List.of());
        order = a.orders().order(id);
        assertEquals(Order.Status.FILLED, order.status());
        assertEquals(500, order.items());
        assertEquals(5500 - order.traded(), order.coinsReady(), 1e-6, "what it cost less is theirs");
        assertEquals(1, count(a, "rb_transactions"), "fills within an hour share a line in the log");
        assertEquals(id, a.orders().untold().getFirst().id());
        assertTrue(a.orders().tell(id));
        assertFalse(b.orders().tell(id));
    }

    @Test
    void frozenItemsAndEndedOrdersDoNotFill() throws SQLException {
        UUID player = UUID.randomUUID();
        long id = buyOrder(player, null, "m1", 50, 10);
        a.setFrozen(WHEAT.id(), true);
        assertNull(b.orders().fill(WHEAT, List.of(id), List.of()).row());
        a.setFrozen(WHEAT.id(), false);
        assertNull(b.orders().cancel(id, UUID.randomUUID(), null), "someone else's");
        assertNull(b.orders().cancel(id, player, UUID.randomUUID()), "another profile's");
        assertEquals(500, b.orders().cancel(id, player, null).coinsReady(), 1e-9);
        assertNull(a.orders().fill(WHEAT, List.of(id), List.of()).row());
    }

    @Test
    void aCancelledSellOrderHandsBackItsUnsoldItemsInOrder() throws SQLException {
        UUID player = UUID.randomUUID();
        long id = sellOrder(player, null, "m1", 9.5, 10, 10, 200);
        a.orders().fill(WHEAT, List.of(), List.of(id));
        int sold = a.orders().order(id).filled();
        assertTrue(sold > 10 && sold < 100, "sold " + sold);
        assertEquals(0, a.orders().order(id).items(), "still on offer");
        Order ended = a.orders().cancel(id, player, null);
        assertEquals(220 - sold, ended.items());
        List<OrderStore.Lot> rest = a.orders().lots(id, sold, 1000);
        assertEquals(220 - sold, rest.stream().mapToInt(OrderStore.Lot::amount).sum());
        assertEquals(2, rest.getLast().stack()[0]);

        assertNotNull(b.orders().collect(id, player, null, move("m2", 30, ended.coinsReady())));
        assertNull(a.orders().collect(id, player, null, move("m3", 1, 0)), "one hand-over at a time");
        assertFalse(a.orders().settle("m2", null, true, 0.01), "the items are not certain yet");
        assertEquals(0, a.orders().move("m2").coins(), 1e-9);
        assertTrue(a.orders().settle("m2", false, null, 0.01));
        assertEquals(220 - sold, a.orders().order(id).items(), "they never left the order");
        assertEquals(0, a.orders().order(id).coinsReady(), 1e-9, "the coins did");
        assertNotNull(a.orders().collect(id, player, null, move("m4", 220 - sold, 0)));
        assertTrue(a.orders().settle("m4", true, null, 0.01));
        assertNull(a.orders().order(id), "an empty order goes");
        assertEquals(0, count(a, "rb_order_items"));
    }

    @Test
    void whatAnOrderTradedDoesNotCountAsATradeOfThePlayerAfterAHandOver() throws SQLException {
        UUID player = UUID.randomUUID();
        long id = buyOrder(player, null, "m1", 50, 10);
        long other = a.orders().place(new OrderStore.NewOrder(player, null, WHEAT.id(), TradeSide.BUY, 1.5, 5, 7.5, 0),
                List.of(), move("m2", 0, 7.5), 7);
        assertTrue(other > 0);
        a.orders().fill(WHEAT, List.of(id), List.of());
        assertFalse(a.orders().move("m2").tradedSince());
        assertTrue(a.trade(WHEAT, TradeSide.BUY, 1, row(a, WHEAT).mid(), player, null, 100).ok());
        assertTrue(a.orders().move("m2").tradedSince());
    }

    @Test
    void ordersFollowFormerMembersAndGoWithADeletedProfile() throws SQLException {
        UUID coop = UUID.randomUUID();
        UUID own = UUID.randomUUID();
        UUID leaver = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        long moved = buyOrder(leaver, coop, "m1", 11, 5);
        long stays = buyOrder(owner, coop, "m2", 11, 5);
        a.orders().collect(moved, leaver, coop, move("m9", 0, 0));
        move(ProfileKey.of(leaver, coop), ProfileKey.of(leaver, own), ProfileRows.Why.COOP_PAYOUT);
        assertEquals(own, a.orders().order(moved).profile());
        assertTrue(a.orders().move("m9").held());
        assertFalse(a.orders().give(moved, owner, coop), "a hand-over of it is open");
        assertTrue(a.orders().settle("m9", true, true, 0.01));

        long kept = buyOrder(leaver, coop, "m3", 11, 5);
        a.addReturns(owner, List.of(new BazaarDatabase.PendingReturn("minecraft:coal", new byte[]{2}, coop)));
        delete(owner, coop);
        assertEquals(List.of(), a.takeReturns(owner, coop, stack -> { }));
        assertNull(a.orders().order(stays));
        assertNotNull(a.orders().order(kept));
        delete(leaver, coop);
        assertNull(a.orders().order(kept));
        assertTrue(a.orders().give(moved, owner, null));
        assertEquals(owner, a.orders().order(moved).player());
        assertNull(a.orders().order(moved).profile());
    }

    @Test
    void anOrderEndsWhenItsTimeIsUp() throws SQLException {
        UUID player = UUID.randomUUID();
        long id = a.orders().place(new OrderStore.NewOrder(player, null, WHEAT.id(), TradeSide.BUY, 5, 4, 20, 1000),
                List.of(), move("m1", 0, 20), 7);
        assertFalse(a.orders().expire(id, 2000), "not open yet");
        a.orders().settle("m1", null, true, 0.01);
        assertFalse(a.orders().expire(id, 999));
        assertTrue(a.orders().expire(id, 1000));
        assertFalse(b.orders().expire(id, 1000));
        assertEquals(20, a.orders().order(id).coinsReady(), 1e-9);
    }

    @Test
    void fillsTradesCancelsAndCollectsFromBothServersAtOnceAddUp() throws Exception {
        UUID player = UUID.randomUUID();
        List<Long> buys = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            buys.add(buyOrder(player, null, "b" + i, 40, 60));
        }
        // the cancels could otherwise all come before the first fill
        a.orders().fill(WHEAT, buys.subList(0, 1), List.of());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> all = new ArrayList<>();
            for (BazaarDatabase server : List.of(a, b)) {
                all.add(pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < 15; i++) {
                        server.setMid(WHEAT.id(), 10 + i);
                        server.orders().fill(WHEAT, buys, List.of());
                    }
                    return null;
                }));
                all.add(pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < 30; i++) {
                        long id = buys.get(i % buys.size());
                        Order order = server.orders().order(id);
                        String move = (server == a ? "x" : "y") + i;
                        if (order != null && order.itemsReady() > 0 && server.orders().collect(id, player, null,
                                move(move, order.itemsReady(), 0)) != null) {
                            server.orders().settle(move, true, null, 0.01);
                            collected.addAndGet(order.itemsReady());
                        } else if (i > 20) {
                            server.orders().cancel(id, player, null);
                        }
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> one : all) {
                one.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        int bought = 0;
        try (Connection c = a.dataSource().getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(SUM(quantity), 0) FROM rb_transactions")) {
            rs.next();
            bought = rs.getInt(1);
        }
        int waiting = a.orders().of(player, null).stream().mapToInt(Order::itemsReady).sum();
        assertEquals(bought, waiting + collected.get());
        assertTrue(bought > 0);
    }

    private final java.util.concurrent.atomic.AtomicInteger collected = new java.util.concurrent.atomic.AtomicInteger();

    @Test
    void returnsStoredOnASecondAttemptAreThereOnce() throws SQLException {
        UUID player = UUID.randomUUID();
        List<BazaarDatabase.PendingReturn> rows = List.of(BazaarDatabase.PendingReturn.ofCoins("minecraft:wheat", 5, null),
                new BazaarDatabase.PendingReturn("minecraft:wheat", new byte[]{1}, null));
        String ref = UUID.randomUUID().toString();
        a.addReturns(player, rows, ref);
        b.addReturns(player, rows, ref);
        assertEquals(2, a.takeReturns(player, null, stack -> { }).size());
    }

    @Test
    void aHandOverOnAnotherServerIsSeen() throws SQLException {
        UUID player = UUID.randomUUID();
        long id = buyOrder(player, null, "e1", 11, 5);
        a.orders().cancel(id, player, null);
        a.orders().collect(id, player, null, move("e2", 0, 7));
        long since = System.currentTimeMillis() - 60_000;
        assertFalse(a.orders().movingElsewhere("one", player, since));
        assertTrue(b.orders().movingElsewhere("two", player, since));
        assertFalse(b.orders().movingElsewhere("two", player, System.currentTimeMillis() + 60_000));
        a.orders().seenOn("one", player);
        assertFalse(a.orders().move("e2").elsewhere());
        b.orders().seenOn("two", player);
        assertTrue(a.orders().move("e2").elsewhere());
        a.orders().hold("e2");
        assertFalse(b.orders().movingElsewhere("two", player, since), "staff have it already");
    }
}
