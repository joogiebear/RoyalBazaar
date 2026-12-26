package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.market.TradeSide;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Random orders on a server that crashes at random moments: whatever happens, no item and no coin is made or lost.
 * More rounds: {@code -Droyalbazaar.crashes=500}.
 */
class OrderCrashTest {

    private static final int ROUNDS = Integer.getInteger("royalbazaar.crashes", 25);

    // rounds in which neither answer to a question put the coins right
    private int byHands;

    @TempDir
    Path dir;

    // half the rounds with profiles have one purse for both, and each round some saves, database steps or payments fail
    @ParameterizedTest
    @CsvSource({"false,0.01", "true,0.01", "false,1"})
    void nothingIsMadeOrLost(boolean withProfiles, double smallest) throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            long seed = 1000L * round + (withProfiles ? 1 : 0) + (smallest == 1 ? 2 : 0);
            Path folder = Files.createDirectory(dir.resolve("s" + seed));
            OrderWorld world = new OrderWorld(folder, withProfiles);
            world.sharedPurse = withProfiles && round % 2 == 0;
            world.smallest = smallest;
            world.lifetime = round % 4 == 0 ? Duration.ofSeconds(20) : null;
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
        List<UUID> profiles = new ArrayList<>(world.homes.keySet());
        if (world.withProfiles) {
            UUID second = UUID.randomUUID();
            world.homes.put(second, new OrderWorld.Home());
            profiles.add(second);
        }
        for (UUID profile : profiles) {
            world.profile = profile;
            world.purse().coins = 5000;
            world.give("plain", 100);
            world.give("named", 60);
            world.home().sack = 2000;
            world.home().disk = OrderWorld.snapshot(world.home());
            world.savePurse(world.purse());
        }
        long items = world.items();
        double coins = world.coins();
        world.join();
        for (int step = 0; step < 150; step++) {
            String did = act(world, random, profiles);
            if (!did.isEmpty()) {
                trace.add(step + ": " + did);
            }
        }
        world.failSaves = false;
        world.failDatabase = false;
        world.economyThrows = false;
        if (!world.online) {
            world.join();
        }
        world.drain();
        world.pass(30);
        for (UUID profile : profiles) {
            if (!Objects.equals(world.profile, profile)) {
                world.switchTo(profile);
            }
            world.pass(45);
            world.staff();
            world.pass(5);
        }
        double byHand = world.answerTrades(coins, items);
        world.pass(5);
        for (UUID profile : profiles) {
            world.switchTo(profile);
            world.pass(5);
        }
        assertEquals(List.of(), world.openTrades(), "every trade is settled");
        coins -= byHand;
        byHands += Math.abs(byHand) > 0.1 ? 1 : 0;
        trace.add("orders: " + world.stored());
        assertEquals(List.of(), world.database.orders().movesOfAnyProfile(world.id), "every hand-over is settled");
        assertEquals(items, world.items(), "items");
        assertEquals(coins, world.coins(), 0.02 + 40 * world.smallest * 0.02 + dust(world), "coins");
        for (UUID profile : profiles) {
            world.profile = profile;
            world.quit();
            world.join();
            world.drain();
            assertEquals("", world.home().note, "nothing is left in the note");
        }
        // and everything can still be taken out
        for (UUID profile : profiles) {
            if (!Objects.equals(world.profile, profile)) {
                world.switchTo(profile);
                world.drain();
            }
            for (int tries = 0; tries < 40; tries++) {
                for (Order order : world.database.orders().of(world.id, profile)) {
                    if (order.status() == Order.Status.OPEN) {
                        world.orders.cancel(world.player, order.id());
                    } else {
                        world.orders.collect(world.player, order.id());
                    }
                    world.drain();
                    world.pass(4);
                }
                for (int i = 4; i < OrderWorld.SLOTS; i++) {
                    if (world.home().slots[i] != null) {
                        world.home().slots[i] = null;       // make room
                    }
                }
            }
            assertEquals(List.of(), world.database.orders().of(world.id, profile), "every order can be emptied");
        }
    }

    // an ended order goes with less than one coin left in it
    private static double dust(OrderWorld world) {
        return 30 * world.smallest;
    }

    private static String act(OrderWorld world, Random random, List<UUID> profiles) throws Exception {
        int trouble = random.nextInt(100);
        if (trouble < 3) {
            world.failSaves = !world.failSaves;
            return "saves fail: " + world.failSaves;
        } else if (trouble < 5) {
            world.failDatabase = !world.failDatabase;
            return "database fails: " + world.failDatabase;
        } else if (trouble < 7) {
            world.economyThrows = !world.economyThrows;
            return "economy fails: " + world.economyThrows;
        } else if (trouble < 9 && world.online && profiles.size() > 1) {
            world.switchTo(profiles.get(world.profile.equals(profiles.getFirst()) ? 1 : 0));
            return "forced switch";
        } else if (trouble < 10) {
            boolean savesLand = random.nextBoolean();
            world.reload(savesLand);
            return "plugin reload " + savesLand;
        }
        int dice = random.nextInt(100);
        if (dice < 22) {
            OrderWorld.step(world.dbWork);
            return "";
        } else if (dice < 44) {
            // an economy that is away sometimes doesn't tell the balance either
            world.balanceThrows = world.economyThrows && random.nextInt(4) == 0;
            OrderWorld.step(world.mainWork);
            world.balanceThrows = false;
            return "";
        } else if (dice < 52) {
            OrderWorld.step(world.saveWork);
            return "";
        } else if (dice < 58) {
            world.second();
            return "second";
        } else if (dice < 60) {
            world.pass(5);
            return "5 quiet seconds";
        } else if (dice < 63) {
            world.price(3 + random.nextInt(20));
            world.fill();
            return "fill at " + world.item.mid();
        } else if (dice < 65) {
            world.crash();
            return "CRASH";
        } else if (dice < 66) {
            world.stopServer();
            return "stop";
        }
        if (!world.online) {
            world.join();
            return "join " + world.home().note + " purse " + world.purse().coins;
        }
        if (dice < 74 && random.nextBoolean()) {
            return world.trade(random);
        } else if (dice < 74) {
            TradeSide side = random.nextBoolean() ? TradeSide.BUY : TradeSide.SELL;
            int amount = 1 + random.nextInt(90);
            double price = 3 + random.nextInt(1500) / 100.0;
            world.orders.place(world.player, side, OrderWorld.WHEAT, amount, price);
            return "place " + side + " " + amount + " at " + price;
        } else if (dice < 90) {
            List<Order> orders = world.stored();
            if (orders.isEmpty()) {
                return "";
            }
            Order order = orders.get(random.nextInt(orders.size()));
            if (random.nextInt(3) == 0) {
                world.orders.cancel(world.player, order.id());
                return "cancel " + order;
            }
            world.orders.collect(world.player, order.id());
            return "collect " + order;
        } else if (dice < 92) {
            world.income(random.nextInt(1000) / 100.0 + 0.01);
            return "income";
        } else if (dice < 95) {
            OrderWorld.Home home = world.home();
            home.disk = OrderWorld.snapshot(home);
            return "autosave";
        } else if (dice < 97) {
            world.quit();
            return "quit";
        } else if (profiles.size() > 1 && !world.orders.holds(world.id) && !world.bazaar.trading(world.id)) {
            world.switchTo(profiles.get(world.profile.equals(profiles.getFirst()) ? 1 : 0));
            return "switch";
        }
        return "";
    }
}
