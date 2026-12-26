package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.data.OrderMove;
import com.mystipixel.royalbazaar.market.TradeSide;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Two servers on one database, one set of profiles and one economy that writes at once. */
class OrderTwoServersTest {

    private static final int ROUNDS = Integer.getInteger("royalbazaar.crashes", 25);
    private static final List<String> NAMES = List.of("one", "two");

    // rounds in which neither answer to a question put the coins right
    private int byHands;

    @TempDir
    Path dir;

    @Test
    void nothingIsMadeOrLost() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            long seed = 7000L + round;
            Path folder = Files.createDirectory(dir.resolve("s" + seed));
            OrderWorld world = new OrderWorld(folder, true);
            world.sharedPurse = true;
            world.instantEco = true;
            List<String> trace = new ArrayList<>();
            try {
                play(world, new Random(seed), trace);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage() + "\n" + String.join("\n", trace), e);
            } finally {
                world.database.close();
            }
        }
        assertTrue(byHands <= 1 + ROUNDS / 50, "staff had to work out the coins themselves in " + byHands + " rounds");
    }

    private void play(OrderWorld world, Random random, List<String> trace) throws Exception {
        world.wallet.coins = 5000;
        world.savePurse(world.wallet);
        world.give("plain", 100);
        world.give("named", 60);
        world.home().sack = 2000;
        world.home().disk = OrderWorld.snapshot(world.home());
        world.use("two");
        world.use("one");
        long items = world.items();
        double coins = world.coins();
        world.at = "one";
        world.join();
        for (int step = 0; step < 200; step++) {
            String did = act(world, random);
            if (!did.isEmpty()) {
                trace.add(step + ": " + did);
            }
        }
        world.failSaves = false;
        for (int lap = 0; lap < 2; lap++) {
            for (String name : NAMES) {
                if (!world.online) {
                    world.use(name);
                    world.at = name;
                    world.join();
                } else if (!world.at.equals(name)) {
                    world.hop(name);
                }
                for (int i = 0; i < 45; i++) {
                    world.secondEverywhere();
                    world.drainEverywhere();
                }
                world.use(name);
                for (OrderMove move : world.database.orders().movesOfAnyProfile(world.id)) {
                    if (move.held()) {
                        world.orders.settleByStaff(mock(CommandSender.class), move.id(), world.wallet.moves.contains(move.id()),
                                false);
                        world.drainEverywhere();
                    }
                }
                for (int i = 0; i < 5; i++) {
                    world.secondEverywhere();
                    world.drainEverywhere();
                }
            }
        }
        double byHand = world.answerTrades(coins, items);
        for (String name : NAMES) {
            world.hop(name);
            for (int i = 0; i < 5; i++) {
                world.secondEverywhere();
                world.drainEverywhere();
            }
        }
        assertEquals(List.of(), world.openTrades(), "every trade is settled");
        coins -= byHand;
        byHands += Math.abs(byHand) > 0.1 ? 1 : 0;
        trace.add("orders: " + world.stored());
        assertEquals(List.of(), world.database.orders().movesOfAnyProfile(world.id), "every hand-over is settled");
        assertEquals(items, world.items(), "items");
        assertEquals(coins, world.coins(), 0.02 + 40 * world.smallest * 0.02 + 30 * world.smallest, "coins");
    }

    private static String act(OrderWorld world, Random random) throws Exception {
        if (random.nextInt(60) == 0) {
            world.failSaves = !world.failSaves;
            return "saves fail: " + world.failSaves;
        }
        int dice = random.nextInt(100);
        String any = NAMES.get(random.nextInt(2));
        if (dice < 44) {
            world.use(any);
            OrderWorld.step(dice < 20 ? world.dbWork : dice < 38 ? world.mainWork : dice < 41 ? world.saveWork : world.sackWork);
            world.use(world.at);
            return "";
        } else if (dice < 52) {
            world.secondEverywhere();
            return "second";
        } else if (dice < 54) {
            for (int i = 0; i < 5; i++) {
                world.secondEverywhere();
                world.drainEverywhere();
            }
            return "5 quiet seconds";
        } else if (dice < 58) {
            world.price(3 + random.nextInt(20));
            world.use("one");
            world.fill();
            world.use(world.at);
            return "fill at " + world.item.mid();
        } else if (dice < 60) {
            world.crashOnly(any);
            world.use(world.at);
            return "CRASH " + any;
        }
        world.use(world.at);
        if (!world.online) {
            world.at = any;
            world.use(any);
            world.join();
            return "join " + any + " note " + world.home().note + " purse " + world.wallet.coins;
        }
        if (dice < 70 && random.nextBoolean()) {
            return world.trade(random);
        } else if (dice < 70) {
            TradeSide side = random.nextBoolean() ? TradeSide.BUY : TradeSide.SELL;
            int amount = 1 + random.nextInt(90);
            double price = 3 + random.nextInt(1500) / 100.0;
            world.orders.place(world.player, side, OrderWorld.WHEAT, amount, price);
            return "place " + side + " " + amount + " at " + price;
        } else if (dice < 86) {
            List<Order> orders = world.stored();
            if (orders.isEmpty()) {
                return "";
            }
            Order order = orders.get(random.nextInt(orders.size()));
            if (random.nextInt(3) == 0) {
                world.orders.cancel(world.player, order.id());
                return "cancel " + order.id();
            }
            world.orders.collect(world.player, order.id());
            return "collect " + order.id();
        } else if (dice < 88) {
            world.income(random.nextInt(1000) / 100.0 + 0.01);
            return "income";
        } else if (dice < 91) {
            world.home().disk = OrderWorld.snapshot(world.home());
            return "autosave";
        } else {
            String to = world.at.equals("one") ? "two" : "one";
            world.hop(to);
            return "hop to " + to;
        }
    }
}
