package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.config.PluginConfig;
import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.data.OrderMove;
import com.mystipixel.royalbazaar.hooks.EconGuardHook;
import com.mystipixel.royalbazaar.hooks.EcoHook;
import com.mystipixel.royalbazaar.hooks.VaultHook;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeMode;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.MainThread;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * One player on a server that can crash at any moment: the inventory with its note, the purse and the database are
 * each saved on their own, as on a real server. Database work and main-thread work run only when told to.
 */
final class OrderWorld {

    static final Logger LOG = Logger.getLogger("OrderWorld");
    static final String WHEAT = "minecraft:wheat";
    static final int SLOTS = 8;

    /** Inventory and note, saved in one write. */
    record Saved(Map<Integer, String> slots, String note, String tradeNote) {
    }

    /** A purse as the economy wrote it, with the hand-overs whose coins are in it. */
    record Purse(double coins, double income, Set<String> moves) {
    }

    /** What belongs to one profile (or to the player, without profiles). */
    static final class Home {
        ItemStack[] slots = new ItemStack[SLOTS];
        String note = "";
        String tradeNote = "";
        // kept by another plugin, in a database of its own
        long sack;
        Saved disk = new Saved(Map.of(), "", "");
        double coins;
        double income;
        final Set<String> moves = new HashSet<>();
        Purse purseDisk = new Purse(0, 0, Set.of());
        long purseChanged = -1;
    }

    final MarketItem item = new MarketItem(WHEAT, "farming", null, "Wheat", 10, 0.05, 1000, 0.02, 1, 100, TradeMode.BOTH);
    final BazaarDatabase database;
    final UUID id = UUID.randomUUID();
    final Player player = mock(Player.class, withSettings().stubOnly());
    final Map<UUID, Home> homes = new HashMap<>();
    final List<String> told = new ArrayList<>();
    final boolean withProfiles;
    UUID profile;
    boolean online;
    long now = System.currentTimeMillis();
    double smallest = 0.01;
    boolean failSaves;
    boolean failDatabase;
    boolean economyThrows;
    boolean balanceThrows;
    boolean economyRefuses;
    int maxOpen = 7;
    Duration lifetime = Duration.ofDays(7);
    String serverId = "one";
    /** one purse for all profiles, as with most economies */
    boolean sharedPurse;
    final Home wallet = new Home();
    /** the server the player is connected to */
    String at = "one";

    /** the economy writes every change at once */
    boolean instantEco;

    /** One of several servers on the same database, profiles and economy. */
    record Srv(OrderService orders, OrderEngine engine, BazaarService bazaar, Deque<Runnable> db, Deque<Runnable> main,
               Deque<Runnable> saves, Deque<Runnable> sacks, Server server) {
    }

    final Map<String, Srv> servers = new HashMap<>();

    /** Makes the fields point at that server, starting it if it is not there. */
    void use(String name) {
        servers.put(serverId, new Srv(orders, engine, bazaar, dbWork, mainWork, saveWork, sackWork, running));
        serverId = name;
        Srv srv = servers.get(name);
        if (srv == null) {
            boolean was = online;
            boot();
            online = was;
        } else {
            orders = srv.orders();
            engine = srv.engine();
            bazaar = srv.bazaar();
            dbWork = srv.db();
            mainWork = srv.main();
            saveWork = srv.saves();
            sackWork = srv.sacks();
            running = srv.server();
        }
    }

    /** The plugin is disabled and enabled again while the server runs. */
    void reload(boolean savesLand) {
        bazaar.close();
        orders.close();
        while (!dbWork.isEmpty() || !mainWork.isEmpty()) {
            step(dbWork);
            step(mainWork);
        }
        if (savesLand) {
            while (step(saveWork)) {
                // RoyalSkyblock goes on writing
            }
        }
        purses().forEach(this::savePurse);
        boolean was = online;
        boot();
        online = was;
        if (online) {
            orders.resumed(player);
            bazaar.deliverReturns(player);
        }
    }

    /** The player goes to another server: the one they leave writes their inventory, the other reads it. */
    void hop(String to) {
        use(at);
        while (step(saveWork)) {
            // earlier saves of this server land before its last one
        }
        if (failSaves) {
            restore(home());
        } else {
            home().disk = snapshot(home());
        }
        orders.left(id);
        online = false;
        use(to);
        at = to;
        online = true;
        orders.loaded(player);
        bazaar.deliverReturns(player);
    }

    /** Only this server goes down. */
    void crashOnly(String name) {
        use(name);
        boolean was = online;
        boot();
        online = was;
        if (at.equals(name)) {
            online = false;
            homes.values().forEach(OrderWorld::restore);
        }
    }

    void secondEverywhere() {
        now += 1000;
        String back = serverId;
        for (String name : List.copyOf(servers.keySet())) {
            use(name);
            bazaar.watchPurses();
            bazaar.tick();
            orders.tick();
        }
        use(back);
    }

    void drainEverywhere() {
        String back = serverId;
        boolean ran = true;
        while (ran) {
            ran = false;
            for (String name : List.copyOf(servers.keySet())) {
                use(name);
                while (step(dbWork) | step(saveWork) | step(sackWork) | step(mainWork)) {
                    ran = true;
                }
            }
        }
        use(back);
    }

    Home purse() {
        return sharedPurse ? wallet : home();
    }

    java.util.Collection<Home> purses() {
        return sharedPurse ? List.of(wallet) : homes.values();
    }


    Deque<Runnable> dbWork = new ArrayDeque<>();
    Deque<Runnable> mainWork = new ArrayDeque<>();
    Deque<Runnable> saveWork = new ArrayDeque<>();
    Deque<Runnable> sackWork = new ArrayDeque<>();
    Server running;
    OrderService orders;
    OrderEngine engine;
    BazaarService bazaar;
    final TradeListener heard = mock(TradeListener.class);

    OrderWorld(Path dir, boolean withProfiles) throws SQLException {
        this.withProfiles = withProfiles;
        YamlConfiguration storage = new YamlConfiguration();
        storage.set("type", "SQLITE");
        database = new BazaarDatabase(dir.toFile(), storage, LOG);
        database.init();
        database.seed(List.of(item.curve()));
        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("Tester");
        PlayerInventory inventory = mock(PlayerInventory.class, withSettings().stubOnly());
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getStorageContents()).thenAnswer(i -> home().slots.clone());
        doAnswer(i -> {
            home().slots = ((ItemStack[]) i.getArgument(0)).clone();
            return null;
        }).when(inventory).setStorageContents(any());
        when(inventory.addItem(any(ItemStack[].class))).thenAnswer(i -> {
            for (Object given : i.getArguments()) {
                add((ItemStack) given);
            }
            return new HashMap<Integer, ItemStack>();
        });
        when(player.getServer()).thenAnswer(i -> running);
        profile = withProfiles ? UUID.randomUUID() : null;
        homes.put(profile, new Home());
        boot();
    }

    Home home() {
        return homes.get(profile);
    }

    /** A fresh start of the server on what was saved. */
    void boot() {
        Deque<Runnable> db = dbWork = new ArrayDeque<>();
        Deque<Runnable> main = mainWork = new ArrayDeque<>();
        Deque<Runnable> saves = saveWork = new ArrayDeque<>();
        sackWork = new ArrayDeque<>();
        online = false;
        String me = serverId;
        Server server = running = mock(Server.class, withSettings().stubOnly());
        when(server.getPlayer(any(UUID.class))).thenAnswer(i -> online && me.equals(at) && id.equals(i.getArgument(0)) ? player : null);
        MainThread mainThread = main::add;
        DbExecutor executor = mock(DbExecutor.class, withSettings().stubOnly());
        when(executor.mainThread()).thenReturn(mainThread);
        when(executor.submit(anyString(), any(Callable.class))).thenAnswer(i -> {
            Callable<?> work = i.getArgument(1);
            CompletableFuture<Object> done = new CompletableFuture<>();
            db.add(() -> {
                try {
                    if (failDatabase) {
                        throw new SQLException("The database is away");
                    }
                    done.complete(work.call());
                } catch (Exception e) {
                    done.completeExceptionally(e);
                }
            });
            return done;
        });
        VaultHook vault = mock(VaultHook.class, withSettings().stubOnly());
        when(vault.smallestCoin()).thenAnswer(i -> smallest);
        when(vault.charge(anyDouble())).thenAnswer(i -> Math.ceil((double) i.getArgument(0) / smallest - 1e-6) * smallest);
        when(vault.payout(anyDouble())).thenAnswer(i -> Math.floor((double) i.getArgument(0) / smallest + 1e-6) * smallest);
        when(vault.balance(any())).thenAnswer(i -> {
            if (balanceThrows) {
                throw new IllegalStateException("The economy is away");
            }
            return purse().coins;
        });
        when(vault.formatTotal(anyDouble())).thenAnswer(i -> String.valueOf((double) i.getArgument(0)));
        when(vault.has(any(), anyDouble())).thenAnswer(i -> purse().coins >= (double) i.getArgument(1));
        when(vault.withdraw(any(), anyDouble())).thenAnswer(i -> {
            if (economyRefuses || purse().coins < (double) i.getArgument(1)) {
                return false;
            }
            pay(-(double) i.getArgument(1));
            return true;
        });
        when(vault.deposit(any(), anyDouble())).thenAnswer(i -> {
            if (economyRefuses) {
                return false;
            }
            pay(i.getArgument(1));
            return true;
        });
        EcoHook eco = mock(EcoHook.class, withSettings().stubOnly());
        when(eco.matches(anyString(), any())).thenAnswer(i -> i.getArgument(1) != null);
        when(eco.countHeld(any(), anyString())).thenAnswer(i -> held());
        when(eco.create(anyString(), anyInt())).thenAnswer(i -> stack("plain", i.getArgument(1)));
        EconGuardHook guard = mock(EconGuardHook.class, withSettings().stubOnly());
        when(guard.allow(any(), any(), anyString(), anyLong(), anyDouble())).thenReturn(true);
        MessageManager messages = mock(MessageManager.class, withSettings().stubOnly());
        when(messages.get(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(messages.format(anyString(), anyString(), anyMap())).thenAnswer(i -> i.getArgument(1));
        doAnswer(i -> {
            Map<String, String> values = i.getArgument(3);
            told.add(i.getArgument(1) + (values.containsKey("reason") ? " " + values.get("reason") : ""));
            return null;
        }).when(messages).send(any(CommandSender.class), anyString(), anyString(), anyMap());
        PluginConfig config = mock(PluginConfig.class, withSettings().stubOnly());
        when(config.ordersEnabled()).thenReturn(true);
        when(config.inventoryFullPolicy()).thenReturn("partial");
        when(config.maxOpenOrders()).thenAnswer(i -> maxOpen);
        when(config.orderLifetime()).thenAnswer(i -> lifetime);
        when(config.maxOrderAmount()).thenReturn(71_680);
        MarketManager market = mock(MarketManager.class, withSettings().stubOnly());
        when(market.get(WHEAT)).thenReturn(item);
        Profiles profiles = withProfiles ? new Profiles() {
            @Override
            public boolean used() {
                return true;
            }

            @Override
            public UUID active(UUID who) {
                return online && me.equals(at) ? profile : null;
            }
        } : Profiles.NONE;
        SavedNotes notes = new SavedNotes() {
            @Override
            public boolean supported() {
                return true;
            }

            @Override
            public String read(UUID who) {
                return online && me.equals(at) ? home().note : null;
            }

            @Override
            public boolean write(UUID who, String note) {
                if (!(online && me.equals(at))) {
                    return false;
                }
                home().note = note;
                return true;
            }
        };
        SkyblockSave saver = mock(SkyblockSave.class, withSettings().stubOnly());
        when(saver.canConfirm()).thenReturn(true);
        when(saver.saveNowAsync(any())).thenAnswer(i -> {
            CompletableFuture<Boolean> done = new CompletableFuture<>();
            if (!online || !me.equals(at) || failSaves) {
                done.complete(false);
                return done;
            }
            Home saved = home();
            Saved state = snapshot(saved);
            saves.add(() -> {
                saved.disk = state;
                main.add(() -> done.complete(true));
            });
            return done;
        });
        PriceRefresher prices = mock(PriceRefresher.class, withSettings().stubOnly());
        doAnswer(i -> {
            if (i.getArgument(0) != null) {
                item.apply(i.getArgument(0));
            }
            return null;
        }).when(prices).accept(any());
        Logger silent = Logger.getLogger("OrderWorld.trades");
        silent.setLevel(Level.OFF);
        bazaar = new BazaarService(market, database, executor, prices, vault, eco, guard, config, messages, silent,
                who -> 1.0, saver, () -> now);
        bazaar.profiles(profiles);
        bazaar.notes(new SavedNotes() {
            @Override
            public boolean supported() {
                return true;
            }

            @Override
            public String read(UUID who) {
                return online && me.equals(at) ? home().tradeNote : null;
            }

            @Override
            public boolean write(UUID who, String note) {
                if (!(online && me.equals(at))) {
                    return false;
                }
                home().tradeNote = note;
                return true;
            }
        }, serverId);
        bazaar.onTrade(heard);
        OrderService.StackCodec codec = new OrderService.StackCodec() {
            @Override
            public byte[] write(ItemStack stack) {
                return kind(stack).getBytes(StandardCharsets.UTF_8);
            }

            @Override
            public ItemStack read(byte[] stored) {
                return stack(new String(stored, StandardCharsets.UTF_8), 1);
            }
        };
        Logger quiet = Logger.getLogger("OrderWorld.quiet");
        quiet.setLevel(Level.OFF);
        orders = new OrderService(server, bazaar, market, database.orders(), executor, vault, eco, guard, config, messages,
                quiet, profiles, notes, saver, serverId, codec, () -> now);
        engine = new OrderEngine(database, LOG, rows -> { });
    }

    private void pay(double coins) {
        Home home = home();
        // the coins of a hand-over move after its id is in the note
        List<String> marked = Arrays.stream(home.note.split(",")).filter(m -> !m.isBlank()).toList();
        if (economyThrows) {
            throw new IllegalStateException("The economy is away");
        }
        purse().coins += coins;
        if (!marked.isEmpty()) {
            purse().moves.add(marked.getLast());
        }
        dirty(purse());
    }

    private void dirty(Home home) {
        if (instantEco) {
            savePurse(home);
            return;
        }
        if (home.purseChanged < 0) {
            home.purseChanged = now;
        }
    }

    /** Another plugin pays the player. */
    void income(double coins) {
        purse().coins += coins;
        purse().income += coins;
        dirty(purse());
        bazaar.watchPurses();       // the next tick
    }

    void savePurse(Home home) {
        home.purseDisk = new Purse(home.coins, home.income, Set.copyOf(home.moves));
        home.purseChanged = -1;
    }

    static Saved snapshot(Home home) {
        Map<Integer, String> slots = new HashMap<>();
        for (int i = 0; i < SLOTS; i++) {
            if (home.slots[i] != null) {
                slots.put(i, kind(home.slots[i]) + ":" + home.slots[i].getAmount());
            }
        }
        return new Saved(slots, home.note, home.tradeNote);
    }

    static void restore(Home home) {
        home.slots = new ItemStack[SLOTS];
        home.disk.slots().forEach((slot, what) ->
                home.slots[slot] = stack(what.split(":")[0], Integer.parseInt(what.split(":")[1])));
        home.note = home.disk.note();
        home.tradeNote = home.disk.tradeNote();
    }

    /** The server goes down without saving anything more. */
    void crash() {
        boot();
        homes.values().forEach(OrderWorld::restore);
        purses().forEach(home -> {
            home.coins = home.purseDisk.coins();
            home.income = home.purseDisk.income();
            home.moves.clear();
            home.moves.addAll(home.purseDisk.moves());
            home.purseChanged = -1;
        });
    }

    /** /stop: the plugin finishes its database work, then the server saves everything. */
    void stopServer() {
        bazaar.close();
        orders.close();
        while (!dbWork.isEmpty() || !mainWork.isEmpty()) {
            step(dbWork);
            step(mainWork);
        }
        homes.values().forEach(home -> home.disk = snapshot(home));
        purses().forEach(this::savePurse);
        crash();
    }

    void join() {
        online = true;
        orders.loaded(player);
        bazaar.deliverReturns(player);
    }

    void quit() {
        home().disk = snapshot(home());
        orders.left(id);
        online = false;
    }

    void switchTo(UUID other) {
        home().disk = snapshot(home());
        profile = other;
        orders.loaded(player);
        bazaar.deliverReturns(player);
    }

    /** The player left a coop: what they had on it goes to the profile they are on now, as ProfileScope does it. */
    void payOut(UUID from, UUID to) {
        orders.changingHands(id, from);
        var things = new com.mystipixel.royalbazaar.data.ProfileThings(database, orders.run(), serverId, LOG);
        dbWork.add(() -> {
            try {
                database.transactions().inTransaction(tx -> {
                    things.move(tx, com.mystipixel.royalcommon.profile.ProfileKey.of(id, from),
                            com.mystipixel.royalcommon.profile.ProfileKey.of(id, to),
                            com.mystipixel.royalcommon.profile.ProfileRows.Why.COOP_PAYOUT);
                    return null;
                });
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    static boolean step(Deque<Runnable> work) {
        Runnable next = work.poll();
        if (next != null) {
            next.run();
        }
        return next != null;
    }

    /** Runs what is waiting until nothing is. */
    void drain() {
        while (step(dbWork) | step(saveWork) | step(sackWork) | step(mainWork)) {
            // until nothing is left
        }
    }

    /** Lets time pass, second by second. */
    void pass(int seconds) {
        for (int i = 0; i < seconds; i++) {
            second();
            drain();
        }
    }

    /** One second: the economy writes its file within 3 seconds of a change. */
    void second() {
        now += 1000;
        for (Home home : purses()) {
            if (home.purseChanged >= 0 && now - home.purseChanged >= 2000) {
                savePurse(home);
            }
        }
        bazaar.watchPurses();
        bazaar.tick();
        orders.tick();
    }

    void price(double mid) throws SQLException {
        StateRow row = database.setMid(WHEAT, mid);
        item.apply(row);
    }

    void fill() throws SQLException {
        engine.pass(Map.of(WHEAT, new OrderEngine.Listing(item.curve(), TradeMode.BOTH)), now, () -> false);
    }

    /** Staff settle what the plugin left to them, knowing how it really ended. */
    void staff() throws SQLException {
        for (OrderMove move : database.orders().movesOfAnyProfile(id)) {
            if (move.held()) {
                orders.settleByStaff(mock(CommandSender.class), move.id(), (sharedPurse ? wallet : homes.get(move.profile())).moves.contains(move.id()), false);
                drain();
            }
        }
    }

    private void add(ItemStack given) {
        int left = given.getAmount();
        for (ItemStack slot : home().slots) {
            if (slot != null && left > 0 && kind(slot).equals(kind(given)) && slot.getAmount() < 64) {
                int more = Math.min(left, 64 - slot.getAmount());
                slot.setAmount(slot.getAmount() + more);
                left -= more;
            }
        }
        for (int i = 0; i < SLOTS && left > 0; i++) {
            if (home().slots[i] == null) {
                home().slots[i] = stack(kind(given), Math.min(64, left));
                left -= home().slots[i].getAmount();
            }
        }
        if (left > 0) {
            throw new IllegalStateException("No room for " + left);
        }
    }

    List<String> openTrades() throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = database.dataSource().getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT id, side, quantity, coins FROM rb_trade_moves")) {
            while (rs.next()) {
                out.add(rs.getLong(1) + " " + rs.getInt(2) + " " + rs.getLong(3) + " " + rs.getDouble(4));
            }
        }
        for (var check : database.trades().checks(id)) {
            out.add(check.toString());
        }
        return out;
    }

    /** One instant trade: a buy, a sale, or a sale from the sack. */
    String trade(java.util.Random random) {
        int kind = random.nextInt(3);
        int amount = 1 + random.nextInt(60);
        if (kind == 0) {
            bazaar.buy(player, WHEAT, amount);
            return "buy " + amount;
        } else if (kind == 1) {
            bazaar.sell(player, WHEAT, amount);
            return "sell " + amount;
        }
        sellFromSack(amount);
        return "sell from sack " + amount;
    }

    /** Sells from the sack of the profile they are on. */
    CompletableFuture<com.mystipixel.royalbazaar.market.TradeResult> sellFromSack(long amount) {
        Home from = home();
        Deque<Runnable> sacks = sackWork;
        return bazaar.sellFrom(player, WHEAT, amount, n -> {
            CompletableFuture<Boolean> done = new CompletableFuture<>();
            sacks.add(() -> {
                boolean there = from.sack >= n;
                from.sack -= there ? n : 0;
                done.complete(there);
            });
            return done;
        }, n -> from.sack += n);
    }

    /**
     * Staff answer what the plugin asks about trades, knowing how many coins are missing. Returns what neither answer
     * covers, so what they would have to correct by hand.
     */
    double answerTrades(double coins, long items) throws SQLException {
        List<com.mystipixel.royalbazaar.data.TradeStore.Check> checks = database.trades().checks(id);
        if (checks.isEmpty()) {
            return 0;
        }
        double missing = coins - coins();
        long tooMany = items() - items;
        double best = Double.MAX_VALUE;
        double worst = Double.MAX_VALUE;
        int answers = 0;
        for (int mask = 0; mask < 1 << checks.size(); mask++) {
            double sum = 0;
            long gone = 0;
            for (int i = 0; i < checks.size(); i++) {
                var check = checks.get(i);
                sum += (mask >> i & 1) == 1 ? check.ifDone() : check.ifNot();
                if ((mask >> i & 1) == 0 && check.trade() != null) {
                    double[] logged = logged(check.trade());
                    gone += (long) logged[0];
                    sum += logged[1];
                }
            }
            double off = Math.abs(missing - sum) + 10_000 * Math.abs(tooMany - gone);
            if (off < worst) {
                worst = off;
                best = missing - sum;
                answers = mask;
            }
        }
        for (int i = 0; i < checks.size(); i++) {
            orders.settleByStaff(mock(CommandSender.class), checks.get(i).id(), (answers >> i & 1) == 1, false);
        }
        return best;
    }

    void give(String kind, int amount) {
        for (int i = 0; i < SLOTS && amount > 0; i++) {
            if (home().slots[i] == null) {
                int part = Math.min(64, amount);
                home().slots[i] = stack(kind, part);
                amount -= part;
            }
        }
    }

    int held(Home home, String kind) {
        return Arrays.stream(home.slots).filter(s -> s != null && (kind == null || kind(s).equals(kind)))
                .mapToInt(ItemStack::getAmount).sum();
    }

    int held() {
        return held(home(), null);
    }

    List<Order> stored() throws SQLException {
        return database.orders().ofAnyProfile(id);
    }

    /** Every item there is, in inventories and orders, with what the bazaar bought or sold taken back out. */
    long items() throws SQLException {
        long all = homes.values().stream().mapToLong(home -> held(home, null) + home.sack).sum() + (long) ledger("quantity");
        for (Order order : stored()) {
            all += order.side() == com.mystipixel.royalbazaar.market.TradeSide.BUY ? order.itemsReady()
                    : order.qty() - order.filled() - order.returned();
        }
        return all;
    }

    /** The same for coins. */
    double coins() throws SQLException {
        double all = purses().stream().mapToDouble(home -> home.coins - home.income).sum() - ledger("total");
        for (Order order : stored()) {
            all += order.coinsReady() + (order.status().ended() ? 0 : Math.max(0, order.held() - order.traded()));
        }
        return all;
    }

    private double[] logged(long trade) throws SQLException {
        try (Connection c = database.dataSource().getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT quantity, total FROM rb_transactions WHERE id = " + trade)) {
            return rs.next() ? new double[]{rs.getLong(1), rs.getDouble(2)} : new double[2];
        }
    }

    // sold minus bought
    private double ledger(String column) throws SQLException {
        try (Connection c = database.dataSource().getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM rb_transactions")) {
            double sum = 0;
            while (rs.next()) {
                boolean sell = rs.getInt("side") == 1;
                sum += (sell ? 1 : -1) * rs.getDouble(column);
            }
            return sum;
        }
    }

    static String kind(ItemStack stack) {
        return stack.toString();
    }

    static ItemStack stack(String kind, int amount) {
        ItemStack stack = mock(ItemStack.class, withSettings().stubOnly());
        int[] count = {amount};
        when(stack.toString()).thenReturn(kind);
        when(stack.getAmount()).thenAnswer(i -> count[0]);
        doAnswer(i -> {
            count[0] = i.getArgument(0);
            return null;
        }).when(stack).setAmount(anyInt());
        when(stack.getMaxStackSize()).thenReturn(64);
        when(stack.isEmpty()).thenAnswer(i -> count[0] <= 0);
        when(stack.isSimilar(any())).thenAnswer(i -> i.getArgument(0) != null && i.getArgument(0).toString().equals(kind));
        when(stack.clone()).thenAnswer(i -> stack(kind, count[0]));
        return stack;
    }
}
