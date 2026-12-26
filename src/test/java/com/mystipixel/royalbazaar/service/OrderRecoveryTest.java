package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.data.OrderMove;
import com.mystipixel.royalbazaar.market.TradeSide;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Crashes at moments that once made or lost something. */
class OrderRecoveryTest {

    @TempDir
    Path dir;

    @Test
    void coinsSpentOnAnotherProfileAfterTheCrashDoNotComeBack() throws Exception {
        OrderWorld world = new OrderWorld(dir, true);
        world.sharedPurse = true;
        UUID first = world.profile;
        UUID second = UUID.randomUUID();
        world.homes.put(second, new OrderWorld.Home());
        world.wallet.coins = 5000;
        world.savePurse(world.wallet);
        double coins = world.coins();
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 10, 5);
        world.drain();
        world.pass(5);
        Order order = world.stored().getFirst();
        assertEquals(Order.Status.OPEN, order.status());
        assertEquals(4950, world.wallet.coins, 1e-9);
        world.orders.cancel(world.player, order.id());
        world.drain();                                  // refund of 50 handed over, not yet 3 s old
        assertEquals(5000, world.wallet.coins, 1e-9);
        assertEquals(1, world.database.orders().movesOfAnyProfile(world.id).size());
        assertFalse(world.orders.holds(world.id));
        assertFalse(world.bazaar.trading(world.id));    // so a switch the player asks for is not held up
        world.switchTo(second);
        world.drain();
        world.second();
        world.second();                                 // the economy writes 5000
        assertEquals(5000, world.wallet.purseDisk.coins(), 1e-9);
        assertEquals(1, world.database.orders().movesOfAnyProfile(world.id).size(), "still open at the crash");
        world.crash();
        world.join();                                   // on the second profile
        world.drain();
        assertEquals(1, world.database.orders().movesOfAnyProfile(world.id).size(), "not looked at on another profile");
        world.income(-50);                              // pays 50 to a friend
        world.switchTo(first);
        world.drain();
        world.pass(5);
        assertTrue(world.stored().getFirst().checking(), "the purse proves nothing any more");
        order = world.stored().getFirst();
        world.staff();
        world.orders.collect(world.player, order.id());
        world.drain();
        world.pass(5);
        assertEquals(coins, world.coins(), 0.01);
        world.database.close();
    }

    @Test
    void anEconomyThatFailsRightBeforeACrashLosesNoItems() throws Exception {
        OrderWorld world = new OrderWorld(dir, false);
        world.home().coins = 1000;
        world.savePurse(world.home());
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 50, 10.3);
        world.drain();
        world.pass(5);
        world.fill();
        Order order = world.stored().getFirst();
        assertTrue(order.filled() > 0 && order.filled() < 50, "filled " + order.filled());
        int bought = order.filled();
        world.pass(5);
        world.economyThrows = true;
        world.orders.cancel(world.player, order.id());
        // everything but the last database step (the one leaveToStaff asks for)
        while (OrderWorld.step(world.mainWork) | (world.database.orders().movesOfAnyProfile(world.id).isEmpty() && OrderWorld.step(world.dbWork))) {
        }
        assertTrue(world.told.stream().anyMatch(t -> t.contains("Staff have to check")), world.told.toString());
        OrderMove open = world.database.orders().movesOfAnyProfile(world.id).getFirst();
        assertEquals(bought, open.items());
        assertFalse(open.held());
        assertEquals("", world.home().note);
        assertEquals(0, world.held());
        world.home().disk = OrderWorld.snapshot(world.home());     // autosave
        world.crash();
        world.economyThrows = false;
        world.join();
        world.drain();
        world.pass(5);
        world.staff();
        world.pass(5);
        for (Order left : world.stored()) {
            world.orders.collect(world.player, left.id());
            world.drain();
            world.pass(5);
        }
        assertEquals(bought, world.held());
        world.database.close();
    }

    @Test
    void staffElsewhereCannotUndoARunningHandOver() throws Exception {
        OrderWorld world = new OrderWorld(dir, true);
        world.home().coins = 1000;
        world.give("plain", 40);
        world.home().disk = OrderWorld.snapshot(world.home());
        world.savePurse(world.home());
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.SELL, OrderWorld.WHEAT, 40, 50);
        world.drain();
        world.pass(5);
        Order order = world.stored().getFirst();
        assertEquals(Order.Status.OPEN, order.status());
        world.failSaves = true;                         // RoyalSkyblock's database is slow or away
        world.orders.cancel(world.player, order.id());
        world.drain();
        assertEquals(40, world.held(), "the items are back with the player");
        world.pass(11 * 60);
        OrderMove open = world.database.orders().movesOfAnyProfile(world.id).getFirst();
        assertFalse(open.held());
        // server "one" keeps running
        OrderService one = world.orders;
        Deque<Runnable> oneDb = world.dbWork, oneMain = world.mainWork, oneSaves = world.saveWork;
        world.serverId = "two";
        world.boot();
        world.online = true;
        OrderService two = world.orders;
        two.settleByStaff(mock(CommandSender.class), open.id(), false, false);
        world.drain();
        assertEquals("orders.admin.other-server", world.told.getLast());
        assertTrue(world.stored().getFirst().moving());
        // server one's save gets through at last
        world.failSaves = false;
        world.orders = one;
        world.dbWork = oneDb;
        world.mainWork = oneMain;
        world.saveWork = oneSaves;
        world.pass(20);
        assertEquals(List.of(), world.database.orders().movesOfAnyProfile(world.id));
        world.home().slots = new org.bukkit.inventory.ItemStack[OrderWorld.SLOTS];   // sells or stores the 40
        world.orders.collect(world.player, order.id());
        world.drain();
        world.pass(5);
        assertEquals(0, world.held());
        world.database.close();
    }

    @Test
    void coinsAHairUnderACentCanBeCollected() throws Exception {
        OrderWorld world = new OrderWorld(dir, false);
        world.home().coins = 1000;
        world.savePurse(world.home());
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 10, 5);
        world.drain();
        world.pass(5);
        Order order = world.stored().getFirst();
        world.orders.cancel(world.player, order.id());
        try (Connection c = world.database.dataSource().getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE rb_orders SET held = 49.999999996 WHERE id = " + order.id());
        }
        world.drain();
        world.pass(5);
        for (int i = 0; i < 5; i++) {
            world.orders.collect(world.player, order.id());
            world.drain();
            world.pass(5);
        }
        assertEquals(List.of(), world.stored());
        assertEquals(1000, world.home().coins, 1e-6);
        world.database.close();
    }

    @Test
    void coinsStayOnRecordOverARelogUntilTheEconomyHasSavedThem() throws Exception {
        OrderWorld world = new OrderWorld(dir, false);
        world.home().coins = 1000;
        world.savePurse(world.home());
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 50, 10.3);
        world.drain();
        world.pass(5);
        world.fill();
        world.pass(5);
        double coins = world.coins();
        Order order = world.stored().getFirst();
        world.orders.cancel(world.player, order.id());
        while (OrderWorld.step(world.dbWork) | OrderWorld.step(world.mainWork)) {
            // the hand-over is made; RoyalSkyblock's (or the file's) save has not come back yet
        }
        assertEquals(5, world.held());
        assertEquals(1, world.database.orders().movesOfAnyProfile(world.id).size());
        world.quit();
        world.join();
        world.drain();                                   // no time has passed
        world.crash();
        world.join();
        world.drain();
        world.pass(10);
        world.staff();
        assertEquals(coins, world.coins(), 0.02);
        world.database.close();
    }

    @Test
    void coinsSpentRightBeforeTheCrashDoNotComeBack() throws Exception {
        OrderWorld world = new OrderWorld(dir, false);
        world.home().coins = 1000;
        world.savePurse(world.home());
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 10, 40);
        world.drain();
        world.pass(5);
        double coins = world.coins();
        world.orders.cancel(world.player, world.stored().getFirst().id());
        world.drain();
        world.income(-400);
        world.savePurse(world.home());
        world.crash();
        world.join();
        world.drain();
        assertTrue(world.stored().getFirst().checking(), "the purse is as before, but the note says it happened");
        world.staff();
        assertEquals(coins, world.coins(), 1e-6);
        assertEquals(List.of(), world.stored());
        world.database.close();
    }

    @Test
    void nothingIsPutIntoTheInventoryOfADeadPlayer() throws Exception {
        OrderWorld world = new OrderWorld(dir, false);
        world.give("plain", 40);
        world.home().disk = OrderWorld.snapshot(world.home());
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.SELL, OrderWorld.WHEAT, 40, 50);
        world.drain();
        world.pass(5);
        world.orders.cancel(world.player, world.stored().getFirst().id());
        when(world.player.isDead()).thenReturn(true);
        world.drain();
        assertEquals(0, world.held());
        assertEquals(40, world.stored().getFirst().items());
        when(world.player.isDead()).thenReturn(false);
        world.pass(5);
        world.orders.collect(world.player, world.stored().getFirst().id());
        world.drain();
        assertEquals(40, world.held());
        world.database.close();
    }

    @Test
    void aHandOverSeenFromTwoServersIsLeftToStaff() throws Exception {
        OrderWorld world = new OrderWorld(dir, false);
        world.home().coins = 1000;
        world.savePurse(world.home());
        world.join();
        world.drain();
        world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 10, 5);
        world.drain();
        world.pass(5);
        double coins = world.coins();
        world.home().disk = OrderWorld.snapshot(world.home());
        world.failSaves = true;
        world.orders.cancel(world.player, world.stored().getFirst().id());
        world.drain();                                  // the economy has the refund, the inventory's note is not saved
        world.savePurse(world.home());
        assertEquals(1, world.database.orders().movesOfAnyProfile(world.id).size());
        world.crashOnly("one");
        world.failSaves = false;
        world.use("two");
        world.at = "two";
        world.join();
        world.drain();
        world.income(-50);                            
        world.savePurse(world.home());
        world.hop("one");
        world.drain();
        world.pass(5);
        assertTrue(world.stored().getFirst().checking(), "the purse proves nothing any more");
        world.orders.settleByStaff(mock(org.bukkit.command.CommandSender.class),
                world.database.orders().movesOfAnyProfile(world.id).getFirst().id(), true, false);
        world.drain();
        assertEquals(coins, world.coins(), 0.01);
        world.database.close();
    }
}
