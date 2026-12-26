package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.TradeStore;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** What becomes of a trade the server did not finish, by what of it was saved. */
class TradeRecordsTest {

    @TempDir
    Path dir;
    private OrderWorld world;
    private double coins;

    @BeforeEach
    void setup() throws SQLException {
        world = new OrderWorld(dir, true);
        world.home().coins = 5000;
        world.give("plain", 100);
        world.home().sack = 200;
        world.home().disk = OrderWorld.snapshot(world.home());
        world.savePurse(world.home());
        world.join();
        world.drain();
    }

    @AfterEach
    void close() {
        world.database.close();
    }

    // one step of the database, so the trade is stored but nothing has moved
    private void stored() {
        assertTrue(OrderWorld.step(world.dbWork));
    }

    private void back() {
        world.crash();
        world.join();
        world.pass(8);
    }

    private long trades() throws SQLException {
        return world.database.history(world.id, world.profile, 10, 0).size();
    }

    private void assertHas(int items, double purse, int trades) throws SQLException {
        assertEquals(items, world.held(), "items");
        assertEquals(purse, world.purse().coins, 1e-6, "coins");
        assertEquals(trades, trades(), "trades in the log");
        assertEquals(List.of(), world.openTrades());
    }

    private double cost() throws SQLException {
        return world.database.trades().open(world.id, world.profile).getFirst().coins();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aBuyIsSettledByTheInventory(boolean itemsSaved, boolean coinsSaved) throws SQLException {
        world.bazaar.buy(world.player, OrderWorld.WHEAT, 10);
        stored();
        double cost = cost();
        world.mainWork.removeFirst().run();
        assertEquals(110, world.held());
        save(itemsSaved, coinsSaved);
        back();
        assertHas(itemsSaved ? 110 : 100, itemsSaved ? 5000 - cost : 5000, itemsSaved ? 1 : 0);
        assertEquals(itemsSaved, world.item.mid() > 10.001);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aSaleIsSettledByTheInventory(boolean itemsSaved, boolean coinsSaved) throws SQLException {
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        stored();
        double paid = cost();
        world.mainWork.removeFirst().run();
        assertEquals(90, world.held());
        save(itemsSaved, coinsSaved);
        back();
        assertHas(itemsSaved ? 90 : 100, itemsSaved ? 5000 + paid : 5000, itemsSaved ? 1 : 0);
    }

    private void save(boolean items, boolean coins) {
        if (items) {
            world.home().disk = OrderWorld.snapshot(world.home());
        }
        if (coins) {
            world.savePurse(world.home());
        }
    }

    @Test
    void aTradeNothingMovedForIsTakenBack() throws SQLException {
        world.bazaar.buy(world.player, OrderWorld.WHEAT, 10);
        stored();
        back();
        assertHas(100, 5000, 0);
    }

    @Test
    void severalTradesAreSettledTogether() throws SQLException {
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        stored();
        double first = cost();
        world.mainWork.removeFirst().run();
        world.home().disk = OrderWorld.snapshot(world.home());
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 20);
        while (world.held() == 90) {
            OrderWorld.step(world.dbWork);
            OrderWorld.step(world.mainWork);
        }
        assertEquals(70, world.held());
        world.savePurse(world.home());
        back();
        assertHas(90, 5000 + first, 1);
    }

    @Test
    void aTradeThatIsSavedLeavesNoRecord() throws SQLException {
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        world.drain();
        assertFalse(world.openTrades().isEmpty(), "the economy may not have saved yet");
        world.pass(4);
        double purse = world.purse().coins;
        assertHas(90, purse, 1);
        back();
        assertHas(90, purse, 1);
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void staffSayWhetherAStorageGaveTheItems(boolean gave) throws SQLException {
        world.sellFromSack(50);
        stored();
        double paid = cost();
        world.mainWork.removeFirst().run();
        assertEquals(1, world.sackWork.size(), "asked");
        if (gave) {
            OrderWorld.step(world.sackWork);
        }
        back();
        TradeStore.Check question = world.database.trades().checks(world.id).getFirst();
        assertEquals(5000, world.purse().coins, 1e-9, "nobody knows yet");
        world.orders.settleByStaff(mock(CommandSender.class), question.id(), gave, false);
        world.pass(8);
        assertHas(100, gave ? 5000 + paid : 5000, gave ? 1 : 0);
    }

    @Test
    void whatAStorageGaveIsPaid() throws SQLException {
        world.sellFromSack(50);
        stored();
        double paid = cost();
        world.mainWork.removeFirst().run();
        OrderWorld.step(world.sackWork);
        while (world.database.trades().open(world.id, world.profile).getFirst().items() != TradeStore.Items.STORAGE_TOOK) {
            OrderWorld.step(world.mainWork);
            OrderWorld.step(world.dbWork);
        }
        back();
        assertHas(100, 5000 + paid, 1);
        assertEquals(150, world.home().sack);
        back();
        assertHas(100, 5000 + paid, 1);
    }

    @Test
    void aPurseThatChangedOtherwiseIsLeftToStaff() throws SQLException {
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        stored();
        double paid = cost();
        world.mainWork.removeFirst().run();
        world.home().disk = OrderWorld.snapshot(world.home());
        world.income(33);
        world.drain();
        world.savePurse(world.home());
        back();
        TradeStore.Check question = world.database.trades().checks(world.id).getFirst();
        assertEquals(0, question.ifDone(), 1e-9);
        assertEquals(paid, question.ifNot(), 1e-9);
        world.orders.settleByStaff(mock(CommandSender.class), question.id(), true, false);
        world.pass(8);
        assertHas(90, 5033 + paid, 1);
    }

    @Test
    void coinsPaidLaterAreOnRecordToo() throws SQLException {
        world.database.addReturns(world.id, List.of(
                com.mystipixel.royalbazaar.data.BazaarDatabase.PendingReturn.ofCoins(OrderWorld.WHEAT, 40, world.profile)));
        world.bazaar.deliverReturns(world.player);
        stored();
        assertEquals(1, world.openTrades().size());
        back();
        assertHas(100, 5040, 0);
        back();
        assertHas(100, 5040, 0);
    }

    @Test
    void coinsWaitForATradeThatIsGoingThrough() throws SQLException {
        world.database.addReturns(world.id, List.of(
                com.mystipixel.royalbazaar.data.BazaarDatabase.PendingReturn.ofCoins(OrderWorld.WHEAT, 40, world.profile)));
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        world.bazaar.deliverReturns(world.player);
        world.drain();
        double sold = world.purse().coins;
        world.pass(6);
        assertHas(90, sold + 40, 1);
    }

    @Test
    void anEconomyThatFailsLeavesAQuestion() throws SQLException {
        world.economyThrows = true;
        world.bazaar.buy(world.player, OrderWorld.WHEAT, 10);
        world.drain();
        TradeStore.Check question = world.database.trades().checks(world.id).getFirst();
        assertTrue(question.ifDone() > 0, "a buy that was paid is paid back");
        assertEquals(0, question.ifNot());
        assertEquals(100, world.held());
        assertEquals("", world.home().tradeNote);
        world.economyThrows = false;
        world.orders.settleByStaff(mock(CommandSender.class), question.id(), false, false);
        world.pass(8);
        assertHas(100, 5000, 0);
    }

    @Test
    void nothingIsTradedWhileEarlierTradesAreChecked() throws SQLException {
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        stored();
        world.crash();
        world.join();
        assertNotNull(world.bazaar.notReady(world.id));
        world.pass(8);
        assertNull(world.bazaar.notReady(world.id));
        UUID other = UUID.randomUUID();
        assertNull(world.bazaar.notReady(other));
    }

    @Test
    void aStorageThatRefusesNeverMovedThePrice() throws SQLException {
        world.home().sack = 5000;
        world.sellFromSack(5000);
        stored();
        world.mainWork.removeFirst().run();
        assertEquals(10, world.item.mid(), 1e-9);
        world.home().sack = 4999;
        world.drain();
        assertHas(100, 5000, 0);
        assertEquals(10, world.item.mid(), 1e-9);
    }

    @Test
    void itemsGoBackWhenThePriceMovesWhileTheStorageWorks() throws SQLException {
        world.sellFromSack(50);
        stored();
        world.mainWork.removeFirst().run();
        world.price(50);
        world.drain();
        assertHas(100, 5000, 0);
        assertEquals(200, world.home().sack);
    }

    @Test
    void aStorageSaleTheDatabaseDidNotTakeIsNotPaid() throws SQLException {
        world.sellFromSack(50);
        stored();
        world.mainWork.removeFirst().run();
        OrderWorld.step(world.sackWork);
        world.failDatabase = true;
        world.drain();
        assertEquals(5000, world.purse().coins);
        assertNotNull(world.bazaar.notReady(world.id), "until the trade is taken back");
        world.failDatabase = false;
        world.pass(8);
        assertEquals(200, world.home().sack);
        assertHas(100, 5000, 0);
        assertNull(world.bazaar.notReady(world.id));
    }

    @Test
    void nothingIsTradedOnUntilATradeIsTakenBack() throws SQLException {
        world.bazaar.buy(world.player, OrderWorld.WHEAT, 10);
        stored();
        world.home().coins = 1;
        world.failDatabase = true;
        world.drain();
        world.failDatabase = false;
        world.home().coins = 5000;
        world.savePurse(world.home());
        assertFalse(world.bazaar.sell(world.player, OrderWorld.WHEAT, 5).join().ok());
        back();
        assertHas(100, 5000, 0);
    }

    @Test
    void anEconomyThatDoesNotAnswerAtTheJoinIsAskedAgain() throws SQLException {
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        world.drain();
        double purse = world.purse().coins;
        world.savePurse(world.home());
        world.crash();
        world.balanceThrows = true;
        assertThrows(IllegalStateException.class, world::join, "the orders' part has no answer either");
        world.pass(3);
        world.balanceThrows = false;
        world.pass(10);
        assertNull(world.bazaar.notReady(world.id));
        for (TradeStore.Check question : world.database.trades().checks(world.id)) {
            world.orders.settleByStaff(mock(CommandSender.class), question.id(), true, false);
        }
        world.pass(8);
        assertHas(90, purse, 1);
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void anEconomyThatDoesNotAnswerInTheMiddleEndsTheTrade(boolean buy) throws SQLException {
        if (buy) {
            world.bazaar.buy(world.player, OrderWorld.WHEAT, 10);
            stored();
        } else {
            world.sellFromSack(50);
            stored();
            world.mainWork.removeFirst().run();
            OrderWorld.step(world.sackWork);
        }
        world.balanceThrows = true;
        world.drain();
        world.balanceThrows = false;
        world.drain();
        assertHas(100, 5000, 0);
        assertEquals(200, world.home().sack);
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 20);
        world.pass(8);
        assertEquals(80, world.held());
    }

    @Test
    void aTradeStillBeingSavedAtACleanStopNeedsNoAnswer() throws SQLException {
        world.use("two");
        world.use("one");
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        stored();
        world.mainWork.removeFirst().run();
        double purse = world.purse().coins;
        world.stopServer();
        world.use("two");
        world.at = "two";
        world.join();
        world.income(12);
        world.drain();
        world.hop("one");
        world.pass(8);
        assertHas(90, purse + 12, 1);
    }

    @Test
    void anotherServersOwnInventoryDecidesNothing() throws SQLException {
        world.database.close();
        world = new OrderWorld(dir.resolve("plain"), false);
        world.sharedPurse = true;
        world.instantEco = true;
        world.wallet.coins = 5000;
        world.savePurse(world.wallet);
        world.give("plain", 100);
        world.home().disk = OrderWorld.snapshot(world.home());
        world.use("two");
        world.use("one");
        world.at = "one";
        world.join();
        world.drain();
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        world.drain();
        double purse = world.purse().coins;
        OrderWorld.Home one = world.home();
        world.crashOnly("one");
        world.homes.put(null, new OrderWorld.Home());
        world.use("two");
        world.at = "two";
        world.join();
        world.drain();
        world.online = false;
        world.homes.put(null, one);
        world.use("one");
        world.at = "one";
        world.join();
        world.pass(8);
        TradeStore.Check question = world.database.trades().checks(world.id).getFirst();
        assertEquals(0, question.ifDone(), 1e-9, "the inventory has the sale");
        world.orders.settleByStaff(mock(CommandSender.class), question.id(), true, false);
        world.pass(8);
        assertHas(90, purse, 1);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void aLaterTradeOnAnotherServerDoesNotSpeakForAnEarlierOne(boolean buy, boolean saved) throws SQLException {
        world.use("two");
        world.use("one");
        world.failSaves = !saved;
        if (buy) {
            world.bazaar.buy(world.player, OrderWorld.WHEAT, 10);
        } else {
            world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        }
        world.drain();
        double after = saved ? world.purse().coins : 5000;
        world.hop("two");
        world.failSaves = false;
        world.drainEverywhere();
        double before = world.purse().coins;
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 5);
        world.drainEverywhere();
        double sold = world.purse().coins - before;
        assertTrue(sold > 0);
        world.hop("one");
        for (int i = 0; i < 8; i++) {
            world.secondEverywhere();
            world.drainEverywhere();
        }
        assertHas((!saved ? 100 : buy ? 110 : 90) - 5, after + sold, saved ? 2 : 1);
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void itemsAreBackInTheStorageOnlyOnceTheTradeIsOffTheRecord(boolean refused) throws SQLException {
        world.sellFromSack(50);
        stored();
        world.mainWork.removeFirst().run();
        OrderWorld.step(world.sackWork);
        world.mainWork.removeFirst().run();
        stored();
        double paid = cost();
        world.economyRefuses = refused;
        world.balanceThrows = !refused;
        world.failDatabase = true;
        world.mainWork.removeFirst().run();
        world.balanceThrows = false;
        world.stopServer();
        world.failDatabase = false;
        world.economyRefuses = false;
        world.join();
        world.pass(8);
        assertHas(100, 5000 + paid, 1);
        assertEquals(150, world.home().sack);
    }

    @Test
    void aTradeMadeWhileTheServerStopsNeedsNoAnswer() throws SQLException {
        world.use("two");
        world.use("one");
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        world.failSaves = true;
        world.stopServer();
        double purse = world.purse().coins;
        assertTrue(purse > 5000);
        world.failSaves = false;
        world.use("two");
        world.at = "two";
        world.join();
        world.income(12);
        world.drain();
        world.hop("one");
        world.pass(8);
        assertHas(90, purse + 12, 1);
    }

    @Test
    void whatIsOwedIsTakenOnceItIsThere() throws SQLException {
        world.database.addReturns(world.id, List.of(
                com.mystipixel.royalbazaar.data.BazaarDatabase.PendingReturn.ofCoins(OrderWorld.WHEAT, -70, world.profile)));
        world.home().coins = 50;
        world.bazaar.deliverReturns(world.player);
        world.pass(8);
        assertEquals(0, world.purse().coins, 1e-9);
        world.home().coins = 500;
        world.bazaar.deliverReturns(world.player);
        world.pass(8);
        assertHas(100, 480, 0);
    }

    @Test
    void aNoteFromBeforeANewDatabaseIsStartedOver() throws SQLException {
        world.home().tradeNote = "900";
        world.home().disk = OrderWorld.snapshot(world.home());
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        world.drain();
        assertEquals("", world.home().disk.tradeNote());
        assertHas(100, 5000, 0);
        world.bazaar.sell(world.player, OrderWorld.WHEAT, 10);
        world.pass(8);
        assertEquals(90, world.held());
    }
}
