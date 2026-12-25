package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.market.PricingEngine;
import com.mystipixel.royalbazaar.market.TradeSide;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderServiceTest {

    @TempDir
    Path dir;
    private OrderWorld world;

    @BeforeEach
    void open() throws Exception {
        world = new OrderWorld(dir, false);
        world.home().coins = 1000;
        world.give("plain", 100);
        world.home().disk = OrderWorld.snapshot(world.home());
        world.savePurse(world.home());
        world.join();
        world.drain();
    }

    @AfterEach
    void close() {
        world.database.close();
    }

    private boolean done(CompletableFuture<Boolean> work) {
        world.drain();
        assertTrue(work.isDone());
        return work.join();
    }

    private boolean place(TradeSide side, int amount, double price) {
        return done(world.orders.place(world.player, side, OrderWorld.WHEAT, amount, price));
    }

    private Order only() throws Exception {
        return world.stored().getFirst();
    }

    @Test
    void aBuyOrderIsPaidUpFrontFillsAndIsCollected() throws Exception {
        assertTrue(place(TradeSide.BUY, 50, 8));
        assertEquals(600, world.home().coins, 1e-9);
        world.pass(4);
        assertEquals(Order.Status.OPEN, only().status());
        world.fill();
        assertEquals(0, only().filled(), "too expensive still");

        world.price(5);
        world.fill();
        assertEquals(Order.Status.FILLED, only().status());
        world.orders.announce(announcer());
        world.drain();
        assertTrue(world.told.contains("orders.told-filled"), world.told.toString());
        double cost = PricingEngine.buyCost(world.item.curve(), 5, 50);
        assertTrue(done(world.orders.collect(world.player, only().id())));
        assertEquals(150, world.held());
        assertEquals(1000 - cost, world.home().coins, 0.02);
        verify(world.heard).traded(eq(world.player), eq(TradeSide.BUY), eq(OrderWorld.WHEAT), eq(50L), doubleThat(c -> Math.abs(c - cost) < 1e-6));
        world.pass(4);
        assertEquals(List.of(), world.stored());
        assertEquals("", world.home().note);
    }

    private com.mystipixel.royalcommon.storage.DbExecutor announcer() {
        com.mystipixel.royalcommon.storage.DbExecutor reader = mock(com.mystipixel.royalcommon.storage.DbExecutor.class);
        when(reader.submit(anyString(), any(java.util.concurrent.Callable.class))).thenAnswer(i ->
                CompletableFuture.completedFuture(((java.util.concurrent.Callable<?>) i.getArgument(1)).call()));
        return reader;
    }

    @Test
    void aSellOrderPaysPartByPartAndGivesTheRestBack() throws Exception {
        assertTrue(place(TradeSide.SELL, 100, 9.5));
        assertEquals(0, world.held());
        world.fill();
        world.pass(4);
        int sold = only().filled();
        assertTrue(sold > 0 && sold < 100);
        assertTrue(done(world.orders.collect(world.player, only().id())), "coins of an open order can be collected");
        double first = world.home().coins;
        assertEquals(1000 + only().traded(), first, 0.02);
        world.pass(4);
        assertTrue(done(world.orders.cancel(world.player, only().id())));
        assertEquals(100 - sold, world.held());
        assertEquals(first, world.home().coins, 1e-9);
        world.pass(4);
        assertEquals(List.of(), world.stored());
    }

    @Test
    void whatDoesNotFitStaysInTheOrder() throws Exception {
        assertTrue(place(TradeSide.BUY, 60, 12));
        world.pass(4);
        world.price(5);
        world.fill();
        world.give("other", 6 * 64);
        int before = world.held();
        assertTrue(done(world.orders.collect(world.player, only().id())));
        int fitted = world.held() - before;
        assertTrue(fitted < 60 && fitted > 0, "fitted " + fitted);
        assertTrue(world.told.contains("orders.more-waiting"));
        world.pass(4);
        assertEquals(60 - fitted, only().items());
        assertFalse(done(world.orders.collect(world.player, only().id())), "still full");
        world.home().slots[7] = null;
        assertTrue(done(world.orders.collect(world.player, only().id())));
    }

    @Test
    void refusalsTakeNothing() throws Exception {
        assertFalse(place(TradeSide.BUY, 0, 5));
        assertFalse(place(TradeSide.BUY, 5, 0));
        assertFalse(place(TradeSide.BUY, 5, Double.NaN));
        assertFalse(place(TradeSide.BUY, 71_681, 5));
        assertFalse(place(TradeSide.BUY, 500, 5), "not enough coins");
        assertFalse(place(TradeSide.SELL, 101, 15), "not enough items");
        assertFalse(place(TradeSide.BUY, 5, 0.5), "below the floor");
        assertFalse(place(TradeSide.SELL, 5, 200), "above the ceiling");
        assertFalse(place(TradeSide.BUY, 5, 150), "more than it can ever cost");
        world.maxOpen = 1;
        assertTrue(place(TradeSide.BUY, 1, 5));
        world.pass(4);
        assertFalse(place(TradeSide.BUY, 1, 5));
        assertEquals(995, world.home().coins, 1e-9);
        assertEquals(100, world.held());
        assertEquals(1, world.stored().size());
        assertEquals("", world.home().note);
        assertFalse(done(world.orders.collect(world.player, 99)));
        assertFalse(done(world.orders.cancel(world.player, 99)));
    }

    @Test
    void anInventoryOrPurseThatChangedMeanwhileStopsTheOrder() throws Exception {
        CompletableFuture<Boolean> order = world.orders.place(world.player, TradeSide.SELL, OrderWorld.WHEAT, 100, 15);
        world.home().slots[0] = null;
        assertFalse(done(order));
        order = world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 10, 5);
        world.income(3);
        assertFalse(done(order));
        assertEquals(1003, world.home().coins, 1e-9);
        assertEquals(List.of(), world.stored());
        assertFalse(world.bazaar.trading(world.id), "and nothing stays locked");
        assertTrue(place(TradeSide.BUY, 10, 5));
    }

    @Test
    void typedNumbers() {
        assertEquals(3.5, OrderService.typed("3.5"));
        assertEquals(3.5, OrderService.typed(" 3,5 "));
        assertEquals(3.5, OrderService.typed("3,50"));
        assertEquals(10_000, OrderService.typed("10,000"));
        assertEquals(1_234_567.8, OrderService.typed("1,234,567.8"));
        assertEquals(1234.5, OrderService.typed("1.234,5"));
        for (String wrong : List.of("", "x", "1,2,3", "1,23.4", ",", "1,,5")) {
            assertTrue(Double.isNaN(OrderService.typed(wrong)), wrong);
        }
    }

    @Test
    void oneHandOverAtATime() throws Exception {
        CompletableFuture<Boolean> first = world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 10, 5);
        assertFalse(world.orders.place(world.player, TradeSide.BUY, OrderWorld.WHEAT, 10, 5).join());
        assertTrue(done(first));
        assertFalse(place(TradeSide.BUY, 10, 5), "until the economy has written the coins");
        world.pass(4);
        assertTrue(place(TradeSide.BUY, 10, 5));
    }

    @Test
    void anEconomyThatFailsLeavesTheOrderToStaff() throws Exception {
        world.economyThrows = true;
        assertFalse(place(TradeSide.BUY, 10, 5));
        world.economyThrows = false;
        assertTrue(only().checking());
        assertFalse(world.bazaar.trading(world.id));
        world.fill();
        assertEquals(0, only().filled());
        world.staff();
        assertEquals(List.of(), world.stored(), "it was never paid");
        assertEquals(1000, world.home().coins, 1e-9);
    }

    @Test
    void aDatabaseThatFailsIsTriedAgain() throws Exception {
        world.failDatabase = true;
        assertFalse(place(TradeSide.SELL, 10, 15));
        assertEquals(100, world.held());
        world.failDatabase = false;
        world.pass(12);
        assertTrue(place(TradeSide.SELL, 10, 15));
        world.failDatabase = true;
        world.pass(12);
        world.failDatabase = false;
        world.pass(12);
        assertEquals(Order.Status.OPEN, only().status());
        assertEquals("", world.home().note);
    }

    @Test
    void aFailedSaveIsTriedAgainBeforeTheOrderCounts() throws Exception {
        world.failSaves = true;
        assertTrue(place(TradeSide.SELL, 10, 15));
        world.pass(8);
        assertTrue(only().moving());

        world.failSaves = false;
        world.pass(8);
        assertFalse(only().moving());
    }

    @Test
    void anUnclearPurseAfterACrashIsLeftToStaff() throws Exception {
        assertTrue(place(TradeSide.BUY, 10, 5));
        world.savePurse(world.home());
        world.home().purseDisk = new OrderWorld.Purse(900, 0, world.home().purseDisk.moves());
        world.crash();
        world.join();
        world.drain();
        assertTrue(only().checking());
        assertTrue(world.told.getLast().contains("Staff have to check"));
        assertFalse(done(world.orders.collect(world.player, only().id())));
        world.staff();
        assertEquals(Order.Status.OPEN, only().status());
    }

    @Test
    void ordersStayWithTheirProfile() throws Exception {
        world.database.close();
        world = new OrderWorld(java.nio.file.Files.createDirectory(dir.resolve("profiles")), true);
        UUID first = world.profile;
        UUID second = UUID.randomUUID();
        world.homes.put(second, new OrderWorld.Home());
        world.home().coins = 100;
        world.join();
        world.drain();
        assertTrue(place(TradeSide.BUY, 10, 5));
        world.pass(4);
        long id = only().id();
        assertEquals(first, only().profile());
        world.switchTo(second);
        world.drain();
        assertFalse(done(world.orders.cancel(world.player, id)), "not from another profile");
        CompletableFuture<List<Order>> shown = world.orders.list(world.player);
        world.drain();
        assertEquals(List.of(), shown.join());
        // they leave the coop, and what was theirs goes to the profile they are on now
        world.homes.remove(first);
        Thread helper = Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 200 && world.dbWork.isEmpty(); i++) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    return;
                }
            }
            OrderWorld.step(world.dbWork);
        });
        world.orders.moved(world.id, first, world.id, second);
        helper.join();
        world.drain();
        assertEquals(second, only().profile());
        assertTrue(done(world.orders.cancel(world.player, id)));
        assertEquals(50, world.home().coins, 1e-9);
    }
}
