package com.mystipixel.royalbazaar;

import com.mystipixel.royalbazaar.api.BazaarMarket;
import com.mystipixel.royalbazaar.api.BazaarApi;
import com.mystipixel.royalbazaar.api.BazaarPreTradeEvent;
import com.mystipixel.royalbazaar.api.BazaarTradeEvent;
import com.mystipixel.royalbazaar.command.BazaarCommand;
import com.mystipixel.royalbazaar.command.ProfileCommands;
import com.mystipixel.royalbazaar.config.PluginConfig;
import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.gui.AmountPrompt;
import com.mystipixel.royalbazaar.gui.BazaarGuiListener;
import com.mystipixel.royalbazaar.gui.EffectDispatcher;
import com.mystipixel.royalbazaar.gui.GuiManager;
import com.mystipixel.royalbazaar.gui.TextInput;
import com.mystipixel.royalbazaar.gui.menu.MenuManager;
import com.mystipixel.royalbazaar.gui.menu.MenuTemplate;
import com.mystipixel.royalbazaar.hooks.BazaarPlaceholderExpansion;
import com.mystipixel.royalbazaar.hooks.EconGuardHook;
import com.mystipixel.royalbazaar.hooks.LevelsHook;
import com.mystipixel.royalbazaar.hooks.LibreforgeTriggers;
import com.mystipixel.royalbazaar.hooks.EcoHook;
import com.mystipixel.royalbazaar.hooks.EcoShopHook;
import com.mystipixel.royalbazaar.hooks.SacksHook;
import com.mystipixel.royalbazaar.hooks.SkyblockGate;
import com.mystipixel.royalbazaar.hooks.SkyblockProfiles;
import com.mystipixel.royalbazaar.hooks.VaultHook;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.PriceGraph;
import com.mystipixel.royalbazaar.market.Sparkline;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.service.BazaarMarketService;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.LevelGate;
import com.mystipixel.royalbazaar.service.OrderEngine;
import com.mystipixel.royalbazaar.service.OrderListener;
import com.mystipixel.royalbazaar.service.OrderService;
import com.mystipixel.royalbazaar.service.ReturnsListener;
import com.mystipixel.royalbazaar.service.MarketEngine;
import com.mystipixel.royalbazaar.service.PriceRefresher;
import com.mystipixel.royalbazaar.util.ItemNames;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.hooks.MayorsModifiers;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.MainQueue;
import com.mystipixel.royalcommon.storage.ServerId;
import com.mystipixel.royalcommon.util.Startup;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.plugin.ServicePriority;
import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Locale;

import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import com.mystipixel.royalbazaar.gui.BazaarMenuHolder;
import com.mystipixel.royalbazaar.util.CommandAlias;

import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class RoyalBazaarPlugin extends JavaPlugin {

    // identifies the plugin, not the server, so it isn't configurable
    private static final int BSTATS_PLUGIN_ID = 32734;
    private static final String MAYORS_SPREAD_KEY = "bazaar_spread";
    private static final String MAYORS_TAX_KEY = "bazaar_tax";

    private PluginConfig config;
    private com.mystipixel.royalbazaar.message.MessageManager messages;
    private VaultHook vault;
    private EcoHook eco;
    private EcoShopHook ecoShop;
    private LibreforgeTriggers triggers;
    private EconGuardHook guard;
    private MarketManager market;
    private BazaarDatabase database;
    private BazaarService service;
    private MenuManager menus;
    private GuiManager gui;
    private final ItemNames itemNames = new ItemNames();
    private TextInput textInput;

    private BukkitTask tickTask;
    private BukkitTask historyTask;
    private BukkitTask menuTask;
    private BazaarPlaceholderExpansion placeholderExpansion;
    private boolean fullyEnabled;

    private MainQueue mainQueue;
    private DbExecutor db;
    // the market engine's own, so its long reads of the history never hold up a trade
    private DbExecutor engineDb;
    private PriceRefresher prices;
    private MarketEngine engine;
    private OrderService orders;
    private SkyblockProfiles profiles;
    private OrderEngine orderEngine;
    private BukkitTask orderTask;
    private BukkitTask purseTask;
    private BukkitTask orderNewsTask;
    private String serverId;

    @Override
    public void onEnable() {
        try {
            this.config = new PluginConfig(this);
        } catch (BadYamlException e) {
            Startup.fail(this, "Could not read the config", e);
            return;
        }
        new com.mystipixel.royalbazaar.config.ConfigValidator(this, config).validate();
        this.messages = new com.mystipixel.royalbazaar.message.MessageManager(this, config.files(), config::currency);
        this.vault = new VaultHook(this);

        this.eco = new EcoHook();
        eco.setIgnoredDataNamespaces(config.ignoredDataNamespaces());
        MenuTemplate.EcoHookHolder.set(eco);
        if (eco.isPresent()) {
            getLogger().info("eco detected: custom item ids (ecoitem:...) enabled.");
        }
        this.guard = new EconGuardHook(getLogger());
        if (guard.isPresent()) {
            getLogger().info("EconGuard detected: trades are reported to it; flagged players are refused when"
                    + " EconGuard's enforcement.block-flagged-trades is on.");
        }

        if (PluginConfig.mayorsInstalled()) {
            getLogger().info("RoyalMayors detected: mayor perks can lower a player's spread to "
                    + config.minSpreadMultiplier() + " of the configured one (trading.min-spread-multiplier).");
        }

        this.ecoShop = new EcoShopHook(getDataFolder().getParentFile(), getLogger());
        // before the economy wait: eco plugins read configs that use the triggers soon after startup
        this.triggers = new LibreforgeTriggers(getLogger());
        getServer().getPluginManager().registerEvents(triggers, this);
        triggers.registerIfEnabled(getServer().getPluginManager().getPlugin(LibreforgeTriggers.LIBREFORGE));

        this.market = new MarketManager(getLogger());
        market.setSellTax(config.sellTax());
        market.load(config.loadCategories(), config.emaAlpha(), ecoShop);

        this.database = new BazaarDatabase(getDataFolder(), config.storageSection(), getLogger());
        try {
            this.serverId = ServerId.resolve(config.serverId(), getDataFolder().toPath());
            database.init();
            // before anyone can trade, so the first quotes come from the database; blocking is fine at startup
            database.seed(market.curves());
            market.apply(database.rows(market.ids()));
        } catch (Exception e) {
            Startup.fail(this, "Could not open the storage", e);
            return;
        }

        // the economy provider is a separate plugin and may register after we enable, so wait for it
        if (vault.isReady()) {
            finishEnable();
        } else {
            getLogger().warning("No Vault economy provider found yet. RoyalBazaar is waiting for one to"
                    + " register (install an economy plugin, e.g. EssentialsX). /bazaar is unavailable until then.");
            getServer().getPluginManager().registerEvents(new EconomyWaiter(), this);
            // in case the provider registered before our listener was active
            getServer().getScheduler().runTaskLater(this, this::tryLateEnable, 100L);
        }
    }

    // everything that needs a working economy; runs once, whenever the provider shows up
    private void finishEnable() {
        if (fullyEnabled) {
            return;
        }
        fullyEnabled = true;

        this.mainQueue = MainQueue.bukkit(this);
        this.db = new DbExecutor(getName(), mainQueue, getLogger());
        this.engineDb = new DbExecutor(getName() + "-Engine", mainQueue, getLogger());
        this.prices = new PriceRefresher(market, database, db);
        this.engine = new MarketEngine(database, engineSettings(), getLogger(),
                rows -> mainQueue.execute(() -> prices.acceptAll(rows)),
                stats -> mainQueue.execute(() -> applyStats(stats)));
        MayorsModifiers mayors = new MayorsModifiers(getLogger());
        this.service = new BazaarService(market, database, db, prices, vault, eco, guard, config, messages, getLogger(),
                player -> mayors.multiplier(player, MAYORS_SPREAD_KEY));
        LevelsHook levels = new LevelsHook(getLogger());
        LevelGate levelGate = new LevelGate(config::minLevel, levels::level, messages);
        service.gate((player, side, itemId) -> {
            if (!levelGate.allows(player)) {
                return false;
            }
            BazaarPreTradeEvent event = new BazaarPreTradeEvent(player, side == TradeSide.BUY, itemId);
            getServer().getPluginManager().callEvent(event);
            return !event.isCancelled();
        });
        service.taxModifier(player -> mayors.multiplier(player, MAYORS_TAX_KEY));
        service.slowReads(engineDb);
        SkyblockGate skyblockGate = new SkyblockGate(getLogger());
        getServer().getPluginManager().registerEvents(skyblockGate, this);
        skyblockGate.registerIfEnabled(getServer().getPluginManager().getPlugin(SkyblockGate.SKYBLOCK));
        this.profiles = new SkyblockProfiles(this, service, messages);
        service.profiles(profiles);
        service.notes(profiles.tradeNotes(), serverId);
        service.onTrade((player, profile, side, itemId, amount, total) -> {
            getServer().getPluginManager().callEvent(
                    new BazaarTradeEvent(player, side == TradeSide.BUY, itemId, amount, total, profile));
            // its effects reward whoever the player is now
            if (profiles.isOn(player.getUniqueId(), profile)) {
                triggers.fire(player, side, itemId, eco.resolve(itemId, 1), amount, total);
            }
        });
        this.orders = new OrderService(getServer(), service, market, database.orders(), db, vault, eco, guard, config,
                messages, getLogger(), profiles, profiles, new SkyblockSave(getLogger()), serverId);
        try {
            profiles.start(orders, database, db, serverId);
        } catch (SQLException | IOException e) {
            Startup.fail(this, "Could not prepare the storage for profiles", e);
            return;
        }
        getServer().getPluginManager().registerEvents(profiles, this);
        this.orderEngine = new OrderEngine(database, getLogger(), rows -> mainQueue.execute(() -> prices.acceptAll(rows)));
        getServer().getPluginManager().registerEvents(new OrderListener(orders), this);
        service.sacks(new SacksHook(id -> eco.create(id, 1), getLogger()));
        this.menus = new MenuManager(this, config.files(), config::currency);
        itemNames.reload(new File(getDataFolder(), "lang"), getLogger());
        this.gui = new GuiManager(menus, market, service, orders, eco, itemNames, messages);

        this.textInput = new TextInput(this, messages);
        getServer().getPluginManager().registerEvents(textInput, this);
        profiles.closeScreens(player -> {
            textInput.cancel(player);
            closeMenu(player);
        });
        AmountPrompt prompt = new AmountPrompt(service, orders, market, gui, messages, textInput);
        EffectDispatcher dispatcher = new EffectDispatcher(gui, service, orders, prompt, messages, market, textInput);
        dispatcher.mayOpen(levelGate::allows);
        getServer().getPluginManager().registerEvents(new BazaarGuiListener(gui, dispatcher), this);
        getServer().getPluginManager().registerEvents(new ReturnsListener(service), this);
        // after a reload or a late start, players already online are not joining again
        for (org.bukkit.entity.Player online : getServer().getOnlinePlayers()) {
            service.deliverReturns(online);
            orders.resumed(online);
        }

        BazaarMarketService admin = new BazaarMarketService(messages, market, service, gui, eco, this::reloadEverything);
        BazaarCommand command = new BazaarCommand(this, gui, market, service, orders, admin,
                new ProfileCommands(getServer(), profiles.scope(), database, db, messages, getLogger()));
        command.mayOpen(levelGate::allows);
        if (getCommand("bazaar") != null) {
            getCommand("bazaar").setExecutor(command);
            getCommand("bazaar").setTabCompleter(command);
            CommandAlias.registerAll(this, getCommand("bazaar"), config.yaml().getStringList("command-aliases"));
        }

        scheduleTasks();
        // registered last, once trading works; Bukkit drops it again when the plugin disables
        getServer().getServicesManager().register(BazaarApi.class, new BazaarApi(service, messages), this, ServicePriority.Normal);
        getServer().getServicesManager().register(BazaarMarket.class, admin, this, ServicePriority.Normal);

        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            this.placeholderExpansion = new BazaarPlaceholderExpansion(market, vault, getPluginMeta().getVersion(), service);
            placeholderExpansion.register();
            getLogger().info("Registered PlaceholderAPI expansion.");
        }

        refreshStats();
        setupMetrics();
        getLogger().info("RoyalBazaar enabled" + (database.isMysql()
                ? " as server '" + serverId + "'." : "."));
    }

    private MarketEngine.Settings engineSettings() {
        return new MarketEngine.Settings(market.curves(), config.tickIntervalMs(), config.historyIntervalMs(),
                config.historyRetentionDays(), config.fullHistoryDays());
    }

    // 7-day stats and the 24h baseline as the engine-lease holder last stored them, and 24h volume. Read on the
    // engine's thread, since adding up a day of trades would hold up the trades themselves
    private void refreshStats() {
        engineDb.submit("read history stats", () -> database.stats()).thenAcceptAsync(this::applyStats, mainQueue);
        List<PriceGraph> shown = Stream.of(PriceGraph.values())
                .filter(graph -> menus.mention("%" + graph.placeholder() + "%")).toList();
        if (!shown.isEmpty()) {
            long now = System.currentTimeMillis();
            engineDb.submit("read price graphs", () -> {
                Map<PriceGraph, Map<String, double[]>> out = new EnumMap<>(PriceGraph.class);
                for (PriceGraph graph : shown) {
                    out.put(graph, database.priceSteps(now - graph.steps() * graph.stepMs(), graph.stepMs(), graph.steps()));
                }
                return out;
            }).thenAcceptAsync(this::applyGraphs, mainQueue);
        }
        prices.refreshVolume(engineDb);
    }

    private void applyGraphs(Map<PriceGraph, Map<String, double[]>> graphs) {
        for (MarketItem item : market.all()) {
            Map<String, String> bars = new HashMap<>();
            graphs.forEach((graph, prices) -> {
                double[] steps = prices.get(item.curve().stateId());
                if (steps != null) {
                    bars.put(graph.placeholder(), Sparkline.of(steps));
                }
            });
            item.setGraphs(bars);
        }
    }

    private void applyStats(Map<String, double[]> stats) {
        for (MarketItem item : market.all()) {
            Curve curve = item.curve();
            double[] row = stats.get(curve.stateId());
            if (row != null) {
                item.setWeekStats(curve.fromStored(row[0]), curve.fromStored(row[1]), curve.fromStored(row[2]));
                item.setMidYesterday(curve.fromStored(row[3]));
            }
        }
    }

    private void tryLateEnable() {
        if (fullyEnabled) {
            return;
        }
        if (vault.isReady()) {
            finishEnable();
        } else {
            getLogger().severe("Still no Vault economy provider after waiting. Install an economy plugin"
                    + " (e.g. EssentialsX) and restart. RoyalBazaar is loaded but inactive.");
        }
    }

    private final class EconomyWaiter implements Listener {
        @EventHandler
        public void onServiceRegister(ServiceRegisterEvent event) {
            if (!fullyEnabled && event.getProvider().getService() == Economy.class && vault.isReady()) {
                getLogger().info("Vault economy provider detected. Finishing RoyalBazaar startup.");
                finishEnable();
            }
        }
    }

    @Override
    public void onDisable() {
        if (textInput != null) {
            textInput.shutdown();
        }
        if (gui != null) {
            gui.close();
        }
        cancelTasks();
        // menu icons are real item stacks; without our click listener an open menu is a free chest
        for (Player player : getServer().getOnlinePlayers()) {
            closeMenu(player);
        }
        if (placeholderExpansion != null) {
            placeholderExpansion.unregister();
        }
        if (service != null) {
            service.close();
        }
        if (orderEngine != null) {
            orderEngine.stop();
        }
        if (orders != null) {
            orders.close();
        }
        if (profiles != null) {
            profiles.stop();
        }
        if (prices != null) {
            prices.stop();
        }
        if (engine != null) {
            engine.stop();
        }
        if (engineDb != null) {
            engineDb.shutdown(Duration.ofSeconds(5));
        }
        // trades already started finish: refunds, payouts and their database steps
        if (db != null) {
            if (service != null) {
                service.finishStorageTakes(mainQueue::drain, Duration.ofSeconds(5));
            }
            mainQueue.finish(db, config.shutdownWait(database.isMysql()));
            if (service != null) {
                service.stopped();
                mainQueue.drain();
            }
        }
        if (database != null) {
            database.close();
        }
    }

    private static void closeMenu(Player player) {
        if (BazaarMenuHolder.isMenu(player.getOpenInventory().getTopInventory())) {
            player.closeInventory();
        }
    }

    private void scheduleTasks() {
        cancelTasks();
        long tick = config.tickIntervalTicks();
        this.tickTask = getServer().getScheduler().runTaskTimer(this, () -> market.tick(), tick, tick);

        long history = config.historyIntervalTicks();
        this.historyTask = getServer().getScheduler().runTaskTimer(this, this::refreshStats, history, history);

        long menus = config.menuRefreshTicks();
        if (menus > 0) {
            this.menuTask = getServer().getScheduler().runTaskTimer(this, gui::refreshPrices, menus, menus);
        }

        engine.update(engineSettings());
        engine.start(this, engineDb, serverId);
        startOrders();
        prices.stop();
        long refresh = config.refreshTicks();
        if (database.isMysql() && refresh > 0) {
            prices.start(this, refresh);
        }
    }

    // also with orders turned off: what was handed over just before is still followed up, and can be collected
    private void startOrders() {
        this.purseTask = getServer().getScheduler().runTaskTimer(this, service::watchPurses, 1L, 1L);
        this.orderTask = getServer().getScheduler().runTaskTimer(this, () -> {
            service.tick();
            orders.tick();
        }, 20L, 20L);
        if (!orders.enabled()) {
            orderEngine.stop();
            if (orders.problem() != null) {
                getLogger().warning(orders.problem());
            }
            return;
        }
        Map<String, OrderEngine.Listing> listings = new HashMap<>();
        for (MarketItem item : market.all()) {
            listings.put(item.id(), new OrderEngine.Listing(item.curve(), item.tradeMode()));
        }
        orderEngine.start(this, engineDb, serverId, listings, config.orderCheckInterval());
        long news = config.orderCheckInterval().toSeconds() * 20L;
        this.orderNewsTask = getServer().getScheduler().runTaskTimer(this, () -> orders.announce(engineDb), news, news);
    }

    private void cancelTasks() {
        if (purseTask != null) {
            purseTask.cancel();
        }
        if (orderTask != null) {
            orderTask.cancel();
        }
        if (orderNewsTask != null) {
            orderNewsTask.cancel();
        }
        if (tickTask != null) {
            tickTask.cancel();
        }
        if (historyTask != null) {
            historyTask.cancel();
        }
        if (menuTask != null) {
            menuTask.cancel();
            menuTask = null;
        }
    }

    public com.mystipixel.royalbazaar.message.MessageManager messages() {
        return messages;
    }

    /**
     * Reload config, categories and menus. Storage-backend changes still need a restart. Returns what is wrong
     * with each file that could not be read; the version from before stays in use for those.
     */
    public List<String> reloadEverything() {
        List<String> problems = new ArrayList<>();
        config.files().takeProblems();
        String configProblem = config.reload();
        if (configProblem != null) {
            problems.add(configProblem);
        } else {
            new com.mystipixel.royalbazaar.config.ConfigValidator(this, config).validateSettings();
        }
        messages.reload();
        eco.setIgnoredDataNamespaces(config.ignoredDataNamespaces());
        this.ecoShop = new EcoShopHook(getDataFolder().getParentFile(), getLogger());
        // surviving items keep their cached state until their rows are read again just below
        market.setSellTax(config.sellTax());
        market.load(config.loadCategories(), config.emaAlpha(), ecoShop);
        prices.reloadAll();
        menus.reload();
        itemNames.reload(new File(getDataFolder(), "lang"), getLogger());
        scheduleTasks();
        refreshStats();
        problems.addAll(config.files().takeProblems());
        return problems;
    }

    // opt out globally in plugins/bStats/config.yml
    private void setupMetrics() {
        Metrics metrics = new Metrics(this, BSTATS_PLUGIN_ID);
        metrics.addCustomChart(new SimplePie("storage_backend",
                () -> config.yaml().getString("storage.type", "SQLITE").toUpperCase(Locale.ROOT)));
        metrics.addCustomChart(new SimplePie("categories_configured",
                () -> String.valueOf(market == null ? 0 : market.categories().size())));
        metrics.addCustomChart(new SimplePie("default_category_set",
                () -> String.valueOf(!config.yaml().getString("default-category", "").isBlank())));
    }

}
