package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.config.CategoryConfig;
import com.mystipixel.royalbazaar.config.PluginConfig;
import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.BazaarDatabase.TradeOutcome;
import com.mystipixel.royalbazaar.data.TradeStore;
import com.mystipixel.royalbazaar.hooks.EconGuardHook;
import com.mystipixel.royalbazaar.hooks.EcoHook;
import com.mystipixel.royalbazaar.hooks.VaultHook;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.PriceGraph;
import com.mystipixel.royalbazaar.market.PricingEngine;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeMode;
import com.mystipixel.royalbazaar.market.TradeResult;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalcommon.storage.BusyGuard;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The buy/sell flow. Starts on the main thread and completes there a tick or two later. Order: resolve,
 * quote, EconGuard veto, funds/items check, apply the market impact in one database transaction, then move
 * money and items in one tick. If they can't move any more by then (the player left, changed profile, spent the
 * money or moved the items), the trade is taken back out of the market. {@link TradeRecords} keeps it on record
 * until both are saved. Items from another plugin's storage are removed after the transaction, before the payment.
 */
public final class BazaarService {

    private final MarketManager market;
    private final BazaarDatabase database;
    private final DbExecutor db;
    private final PriceRefresher prices;
    private final VaultHook vault;
    private final EcoHook eco;
    private final EconGuardHook guard;
    private final PluginConfig config;
    private final MessageManager messages;
    private final Logger logger;
    // RoyalMayors' bazaar_spread multiplier for a player, 1.0 without it; read on the main thread only
    private final ToDoubleFunction<UUID> spreadModifier;
    private TradeListener tradeListener = TradeListener.NONE;
    // RoyalMayors' bazaar_tax multiplier, as spreadModifier
    private ToDoubleFunction<UUID> taxModifier = player -> 1.0;
    // reads that take too long to run between trades
    private DbExecutor slowReads;
    private volatile TradeGate gate = TradeGate.OPEN;
    private Profiles profiles = Profiles.NONE;
    private Sacks sacks = Sacks.NONE;
    private final SkyblockSave saver;
    private final TradeRecords records;
    // one trade (or sell-all run) per player at a time, so a double click can't spend the same quote twice
    private final BusyGuard<UUID> busy = new BusyGuard<>();
    private static final long OWED_RETRY_MS = 60_000;
    // players who didn't have all the coins they owe, and when to look again
    private record Owing(Player player, long at) {
    }

    private final Map<UUID, Owing> owing = new HashMap<>();
    // players who get their returns once their trade slot is free
    private final Map<UUID, Player> toDeliver = new HashMap<>();
    private volatile boolean closed;
    // removals other plugins' storages haven't answered yet; main thread, also the lock for stopped
    private final Set<StorageTake> storageTakes = new HashSet<>();
    private boolean stopped;
    private long keepRetryMillis = 5_000;
    // main thread
    private final List<Unkept> unkept = new ArrayList<>();
    private long storageTimeoutMillis = 30_000;

    public BazaarService(MarketManager market, BazaarDatabase database, DbExecutor db, PriceRefresher prices,
                         VaultHook vault, EcoHook eco, EconGuardHook guard, PluginConfig config,
                         MessageManager messages, Logger logger) {
        this(market, database, db, prices, vault, eco, guard, config, messages, logger, player -> 1.0);
    }

    public BazaarService(MarketManager market, BazaarDatabase database, DbExecutor db, PriceRefresher prices,
                         VaultHook vault, EcoHook eco, EconGuardHook guard, PluginConfig config,
                         MessageManager messages, Logger logger, ToDoubleFunction<UUID> spreadModifier) {
        this(market, database, db, prices, vault, eco, guard, config, messages, logger, spreadModifier,
                new SkyblockSave(logger));
    }

    public BazaarService(MarketManager market, BazaarDatabase database, DbExecutor db, PriceRefresher prices,
                         VaultHook vault, EcoHook eco, EconGuardHook guard, PluginConfig config,
                         MessageManager messages, Logger logger, ToDoubleFunction<UUID> spreadModifier,
                         SkyblockSave saver) {
        this(market, database, db, prices, vault, eco, guard, config, messages, logger, spreadModifier, saver,
                System::currentTimeMillis);
    }

    BazaarService(MarketManager market, BazaarDatabase database, DbExecutor db, PriceRefresher prices,
                  VaultHook vault, EcoHook eco, EconGuardHook guard, PluginConfig config, MessageManager messages,
                  Logger logger, ToDoubleFunction<UUID> spreadModifier, SkyblockSave saver, LongSupplier clock) {
        this.market = market;
        this.database = database;
        this.db = db;
        this.slowReads = db;
        this.prices = prices;
        this.vault = vault;
        this.eco = eco;
        this.guard = guard;
        this.config = config;
        this.messages = messages;
        this.logger = logger;
        this.spreadModifier = spreadModifier;
        this.saver = saver;
        this.records = new TradeRecords(database, db, market, vault, saver, logger, prices::accept, this::deliverReturns,
                clock);
    }

    public PluginConfig config() {
        return config;
    }

    /** What every trade asks before it starts, after the bazaar-closing check. Set once in onEnable. */
    public void gate(TradeGate gate) {
        this.gate = gate == null ? TradeGate.OPEN : gate;
    }

    /** Where a player's profile is read from. Set once in onEnable. */
    public void profiles(Profiles source) {
        this.profiles = source;
        records.profiles(source);
    }

    /** Where a trade's number is kept with the inventory, and this server's name. Set once in onEnable. */
    public void notes(SavedNotes notes, String serverId) {
        records.notes(notes, serverId);
    }

    /** This start of the server, as the records of trades and order hand-overs name it. */
    String run() {
        return records.run();
    }

    /**
     * The player has an inventory: they joined, or changed profile. Settles trades the server did not finish. Call
     * before anything else can change their purse; {@code unsaved} when they were online before the plugin started.
     */
    void loaded(Player player, boolean unsaved) {
        records.loaded(player, unsaved);
    }

    /** A former coop member's things are about to go elsewhere, their inventory included. */
    void changingHands(UUID player, UUID profile) {
        records.changingHands(player, profile);
    }

    /**
     * Staff answer a question about a trade: whether it happened. Database thread. Returns whose trade it was, who may
     * then have something to be delivered, or null when there is no such question.
     */
    UUID decide(String id, boolean done) throws SQLException {
        TradeStore.Check check = database.trades().decide(id, done);
        return check == null ? null : check.player();
    }

    /** What staff have to decide about a player's trades. Completes on the main thread. */
    public CompletableFuture<List<TradeStore.Check>> checks(UUID player) {
        return db.submit("read open trades of " + player, () -> database.trades().checks(player))
                .whenCompleteAsync((found, failure) -> { }, db.mainThread());
    }

    /** Every tick, on the main thread. */
    public void watchPurses() {
        records.watch();
    }

    /** What a sell-all can sell besides the inventory. Set once in onEnable. */
    public void sacks(Sacks source) {
        this.sacks = source;
    }

    /** Where a sell-all takes from unless the button says otherwise. */
    public SellSource sellAllSource() {
        return config.sellAllIncludesSacks() ? SellSource.BOTH : SellSource.INVENTORY;
    }

    /** Why the player can't trade, order or collect at this moment, or null: which profile they are on isn't known. */
    String notReady(UUID player) {
        if (!profiles.notReady(player)) {
            return !records.busy(player) ? null
                    : messages.get("trade.reasons.settling", "Your last trades are still being checked. Try again in a moment.");
        }
        return profiles.closed(player)
                ? messages.get("trade.reasons.profiles-closed", "The bazaar is closed right now. Please tell the server staff.")
                : messages.get("trade.reasons.profile-loading", "Your profile is still loading. Try again in a moment.");
    }

    /** Whether a trade of this player is still going through. */
    public boolean trading(UUID player) {
        return busy.isBusy(player);
    }

    // for orders, which share the player's one trade slot, the gate and the trade event with trades

    boolean enter(UUID player) {
        return busy.tryEnter(player);
    }

    void exit(UUID player) {
        busy.exit(player);
    }

    /** Whoever refuses has told the player. */
    boolean mayTrade(Player player, TradeSide side, String itemId) {
        return gate.allows(player, side, itemId);
    }

    void tell(Player player, UUID profile, TradeSide side, String itemId, long qty, double total) {
        try {
            tradeListener.traded(player, profile, side, itemId, qty, total);
        } catch (RuntimeException | LinkageError e) {
            // the trade is done; a listener's mistake must not make it look failed
            logger.log(Level.WARNING, "Telling other plugins about a bazaar trade failed", e);
        }
    }

    /** What a player's sell tax is multiplied by, read on the main thread. Set once in onEnable. */
    public void taxModifier(ToDoubleFunction<UUID> modifier) {
        this.taxModifier = modifier;
    }

    /** Runs reports on another database thread than the trades. Set once in onEnable. */
    public void slowReads(DbExecutor reader) {
        this.slowReads = reader;
    }

    /** Units and coins per item since {@code sinceTs}, over every server. Completes on the main thread. */
    public CompletableFuture<Map<String, BazaarDatabase.Flow>> flowSince(long sinceTs) {
        return slowReads.submit("read money flow", () -> database.flowSince(sinceTs))
                .whenCompleteAsync((flow, failure) -> { }, db.mainThread());
    }

    /** The player's newest trades on every profile, for staff. Completes on the main thread. */
    public CompletableFuture<List<BazaarDatabase.LoggedTrade>> history(UUID player, int limit, int offset) {
        return history(player, null, limit, offset);
    }

    /**
     * The player's own newest trades on the profile they are on. Completes on the main thread; with null, after
     * telling the player, when that isn't known, and silently when they have left it by then.
     */
    public CompletableFuture<List<BazaarDatabase.LoggedTrade>> ownHistory(Player player, int limit) {
        UUID id = player.getUniqueId();
        String wait = notReady(id);
        if (wait != null) {
            messages.send(player, "trade.failed", "&c{reason}", Map.of("reason", wait));
            return CompletableFuture.completedFuture(null);
        }
        UUID profile = profiles.active(id);
        return history(id, profile, limit, 0).thenApply(trades -> profiles.isOn(id, profile) ? trades : null);
    }

    private CompletableFuture<List<BazaarDatabase.LoggedTrade>> history(UUID player, UUID profile, int limit, int offset) {
        return slowReads.submit("read trades of " + player, () -> database.history(player, profile, limit, offset))
                .whenCompleteAsync((trades, failure) -> { }, db.mainThread());
    }

    /** What to call an item id in a list of old trades; the item may no longer be sold here. */
    public String displayName(String itemId) {
        MarketItem item = market.get(itemId);
        return item == null ? itemId : displayNameFor(item);
    }

    /** "Bought" or "Sold". */
    public String sideName(TradeSide side) {
        return side == TradeSide.BUY ? messages.get("history.bought", "&aBought") : messages.get("history.sold", "&eSold");
    }

    /** How long ago {@code ts} was, in the largest unit that fits. */
    public String ago(long ts) {
        long minutes = Math.max(0, System.currentTimeMillis() - ts) / 60_000;
        if (minutes < 60) {
            return messages.format("history.minutes-ago", "{n}m ago", Map.of("n", String.valueOf(minutes)));
        }
        if (minutes < 60 * 24) {
            return messages.format("history.hours-ago", "{n}h ago", Map.of("n", String.valueOf(minutes / 60)));
        }
        return messages.format("history.days-ago", "{n}d ago", Map.of("n", String.valueOf(minutes / 60 / 24)));
    }

    /** Told about every trade that went through. Set once in onEnable. */
    public void onTrade(TradeListener listener) {
        this.tradeListener = listener == null ? TradeListener.NONE : listener;
    }

    // for tests
    void storageTimeout(Duration timeout) {
        storageTimeoutMillis = timeout.toMillis();
    }

    /** Refuses new trades; trades already started still finish. For onDisable. */
    public void close() {
        closed = true;
        retryKeeping(job -> true);
        records.close();
    }

    /**
     * The refusal for trading {@code itemId} in a direction its {@code trade_mode} turns off, or null
     * when that direction is open or the item isn't listed. {@link #buy} and {@link #sell} check this
     * themselves; menus call it to refuse before opening a prompt.
     */
    public TradeResult tradeModeRefusal(String itemId, TradeSide side) {
        MarketItem item = itemId == null ? null : market.get(itemId);
        return item == null ? null : tradeModeRefusal(item, side);
    }

    private TradeResult tradeModeRefusal(MarketItem item, TradeSide side) {
        if (item.tradeMode().allows(side)) {
            return null;
        }
        String reason = side == TradeSide.BUY
                ? messages.get("trade.reasons.buy-disabled", "This item can't be bought here, only sold.")
                : messages.get("trade.reasons.sell-disabled", "This item can't be sold here, only bought.");
        return TradeResult.fail(TradeResult.Status.DISABLED, side, item.id(), reason);
    }

    /**
     * The curve {@code player} trades {@code item} on: the item's own, with the spread and sell tax a mayor perk
     * gives them. Main thread; the trade carries this curve to the database thread, so the multiplier is the one
     * read when the trade was quoted. Without RoyalMayors this is {@code item.curve()} itself.
     */
    private Curve curveFor(MarketItem item, Player player) {
        if (player == null) {
            return item.curve();
        }
        return item.curveFor(spreadModifier.applyAsDouble(player.getUniqueId()),
                item.curve().sellTax() > 0 ? taxModifier.applyAsDouble(player.getUniqueId()) : 1.0);
    }

    /** Shown in place of a price for a direction the item can't be traded in. */
    public String unavailablePrice() {
        return messages.get("price-unavailable", "-");
    }

    /**
     * Extra conditions on a buy. {@code markup} multiplies the price (the extra goes to nobody);
     * {@code maxCost} refuses the buy as a moved price when the charge would be higher, before rounding up to the
     * economy's smallest unit; {@code exact} refuses
     * rather than fill part of the order or drop items when the inventory can't hold them all.
     */
    public record BuyTerms(double markup, double maxCost, boolean exact) {

        public static final BuyTerms PLAIN = new BuyTerms(1.0, Double.POSITIVE_INFINITY, false);
    }

    /** Completes on the main thread. */
    public CompletableFuture<TradeResult> buy(Player player, String itemId, long amount) {
        return buy(player, itemId, amount, BuyTerms.PLAIN);
    }

    /** Completes on the main thread. */
    public CompletableFuture<TradeResult> buy(Player player, String itemId, long amount, BuyTerms terms) {
        return guarded(player, TradeSide.BUY, itemId, () -> startBuy(player, itemId, amount, terms));
    }

    /**
     * What buying {@code amount} of {@code itemId} costs right now, before any markup, or -1 when a buy
     * would be refused before money moves: unlisted, buy turned off, frozen, unresolvable or over the
     * order limit. Funds and inventory space aren't checked.
     */
    public double buyQuote(String itemId, long amount) {
        MarketItem item = itemId == null ? null : market.get(itemId);
        if (item == null || amount <= 0 || amount > Integer.MAX_VALUE || !item.tradeMode().allows(TradeSide.BUY)
                || item.frozen() || eco.resolve(itemId, 1) == null) {
            return -1;
        }
        long maxOrder = config.maxOrder();
        if (maxOrder > 0 && amount > maxOrder) {
            return -1;
        }
        return vault.charge(PricingEngine.buyCost(item, amount));
    }

    /**
     * What selling {@code amount} of {@code itemId} pays right now, or -1 when a sell would be refused before
     * items move: unlisted, sell turned off or frozen. What the player holds isn't checked.
     */
    public double sellQuote(String itemId, long amount) {
        MarketItem item = itemId == null ? null : market.get(itemId);
        if (item == null || amount <= 0 || !item.tradeMode().allows(TradeSide.SELL) || item.frozen()) {
            return -1;
        }
        return vault.payout(PricingEngine.sellProceeds(item, amount));
    }

    /** How many of {@code itemId} the player carries, counted as a sell counts them. */
    public int held(Player player, String itemId) {
        return eco.countHeld(player, itemId);
    }

    /** How many more of {@code itemId} fit in the player's inventory; 0 when the item can't be built. */
    public long room(Player player, String itemId) {
        ItemStack prototype = eco.create(itemId, 1);
        return prototype == null ? 0 : spaceFor(player, prototype, Integer.MAX_VALUE);
    }

    /** The listed item {@code stack} is one of, or null. Scans every listing, so don't call it per tick. */
    public String listingOf(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        for (MarketItem item : market.all()) {
            if (eco.matches(item.id(), stack)) {
                return item.id();
            }
        }
        return null;
    }

    public double balance(Player player) {
        return vault.balance(player);
    }

    public String formatPrice(double amount) {
        return vault.formatPrice(amount);
    }

    /** What a trade charges or pays, to the cent. */
    public String formatTotal(double amount) {
        return vault.formatTotal(amount);
    }

    /** Completes on the main thread. */
    public CompletableFuture<TradeResult> sell(Player player, String itemId, long amount) {
        return guarded(player, TradeSide.SELL, itemId, () -> startSell(player, itemId, amount, 0));
    }

    private CompletableFuture<TradeResult> guarded(Player player, TradeSide side, String itemId,
                                                   Supplier<CompletableFuture<TradeResult>> start) {
        TradeResult refused = refuseStart(player, side, itemId);
        if (refused != null) {
            return CompletableFuture.completedFuture(refused);
        }
        UUID id = player.getUniqueId();
        CompletableFuture<TradeResult> trade;
        try {
            trade = start.get();
        } catch (RuntimeException e) {
            busy.exit(id);
            throw e;
        }
        return trade.handle((result, failure) -> {
            busy.exit(id);
            if (failure == null) {
                return result;
            }
            // money or items may already have moved: log it for a by-hand check and tell the player
            logger.log(Level.SEVERE, "Bazaar " + side + " of " + itemId + " by " + player.getName() + " (" + id
                    + ") failed part way; check their balance and inventory.", failure);
            return TradeResult.fail(TradeResult.Status.ERROR, side, itemId,
                    messages.get("trade.reasons.generic", "Trade failed."));
        });
    }

    // the player's current handle: one who left and rejoined during the database round trip has a new one,
    // and the old one's inventory is never saved. Null when they are offline.
    private static Player live(Player player) {
        return player.getServer().getPlayer(player.getUniqueId());
    }

    // as live, but also null when they are no longer on the profile a trade began on: that one's inventory and
    // purse are out of reach until they are back on it
    private Player live(Player player, UUID profile) {
        Player now = live(player);
        return now != null && profiles.isOn(now.getUniqueId(), profile) ? now : null;
    }

    // as above, for handing over items: what a dead player is given is gone once they respawn
    private Player receiving(Player player, UUID profile) {
        Player now = live(player, profile);
        return now == null || now.isDead() ? null : now;
    }

    // null when the player may start a trade, which then holds their busy slot
    private TradeResult refuseStart(Player player, TradeSide side, String itemId) {
        if (closed) {
            return TradeResult.fail(TradeResult.Status.ERROR, side, itemId,
                    messages.get("trade.reasons.closed", "The bazaar is closing. Please try again shortly."));
        }
        String wait = notReady(player.getUniqueId());
        if (wait != null) {
            return TradeResult.fail(TradeResult.Status.ERROR, side, itemId, wait);
        }
        if (player.isDead()) {
            return TradeResult.fail(TradeResult.Status.ERROR, side, itemId,
                    messages.get("trade.reasons.dead", "You can't trade while you are dead."));
        }
        if (!gate.allows(player, side, itemId)) {
            return TradeResult.fail(TradeResult.Status.CANCELLED, side, itemId, "");
        }
        if (!busy.tryEnter(player.getUniqueId())) {
            return TradeResult.fail(TradeResult.Status.BUSY, side, itemId,
                    messages.get("trade.reasons.busy", "Your last trade is still going through."));
        }
        return null;
    }

    private CompletableFuture<TradeResult> startBuy(Player player, String itemId, long amount, BuyTerms terms) {
        MarketItem item = market.get(itemId);
        if (item == null) {
            return failed(TradeResult.Status.UNKNOWN_ITEM, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.unknown-item", "Unknown item."));
        }
        TradeResult refused = tradeModeRefusal(item, TradeSide.BUY);
        if (refused != null) {
            return CompletableFuture.completedFuture(refused);
        }
        if (amount <= 0) {
            return failed(TradeResult.Status.ERROR, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.invalid-amount", "Invalid amount."));
        }
        if (item.frozen()) {
            return failed(TradeResult.Status.DISABLED, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.frozen", "This item is temporarily frozen."));
        }
        long maxOrder = config.maxOrder();
        if (maxOrder > 0 && amount > maxOrder) {
            return failed(TradeResult.Status.ERROR, TradeSide.BUY, itemId,
                    messages.format("trade.reasons.max-order", "You can buy at most {max} at once.",
                            Map.of("max", String.valueOf(maxOrder))));
        }
        // clamp before pricing so cost and the (int) delivery below describe the same quantity
        amount = Math.min(amount, Integer.MAX_VALUE);
        ItemStack prototype = eco.create(itemId, 1);
        if (prototype == null) {
            return failed(TradeResult.Status.DISABLED, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.unavailable", "This item is currently unavailable."));
        }

        Curve curve = curveFor(item, player);
        double quoted = item.mid();
        double price = PricingEngine.buyCost(curve, quoted, amount) * terms.markup();
        // relative slack so a caller passing back the exact figure it quoted isn't refused over rounding
        // written as a negated <= so a maxCost that is not a number refuses the buy instead of lifting the cap
        if (!(price <= terms.maxCost() * (1 + 1e-9))) {
            return failed(TradeResult.Status.PRICE_MOVED, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.price-moved", "The price just changed. Check it and try again."));
        }
        double cost = vault.charge(price);
        if (!guard.allow(player, TradeSide.BUY, itemId, amount, cost)) {
            return failed(TradeResult.Status.REJECTED_BY_GUARD, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.blocked", "Trade blocked."));
        }
        if (!vault.has(player, cost)) {
            return failed(TradeResult.Status.INSUFFICIENT_FUNDS, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.not-enough-money", "Not enough money."));
        }

        int maxStack = prototype.getMaxStackSize();
        int fits = spaceFor(player, prototype, (int) amount);
        long fill = amount;
        if (fits < amount && terms.exact()) {
            return failed(TradeResult.Status.INVENTORY_FULL, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.not-enough-space", "Not enough inventory space."));
        }
        if (fits < amount) {
            switch (config.inventoryFullPolicy()) {
                case "partial" -> fill = fits;
                case "drop" -> { /* give all; overflow dropped on delivery */ }
                default -> {
                    return failed(TradeResult.Status.INVENTORY_FULL, TradeSide.BUY, itemId,
                            messages.get("trade.reasons.not-enough-space", "Not enough inventory space."));
                }
            }
        }
        if (fill <= 0) {
            return failed(TradeResult.Status.INVENTORY_FULL, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.inventory-full", "Inventory full."));
        }

        double charge = fill == amount ? cost
                : vault.charge(PricingEngine.buyCost(curve, quoted, fill) * terms.markup());
        long qty = fill;
        UUID buyer = player.getUniqueId();
        UUID profile = profiles.active(buyer);
        TradeStore.Begin begin = records.begin(player, false);
        return db.submit("buy " + itemId,
                        () -> database.trade(curve, TradeSide.BUY, qty, quoted, buyer, profile, charge, begin))
                .handleAsync((outcome, failure) -> outcome, db.mainThread())
                .thenCompose(outcome -> finishBuy(player, profile, curve, maxStack, qty, charge, begin, outcome));
    }

    // main thread; outcome is null when the transaction failed
    private CompletableFuture<TradeResult> finishBuy(Player player, UUID profile, Curve curve, int maxStack, long qty,
                                                     double charge, TradeStore.Begin begin, TradeOutcome outcome) {
        String itemId = curve.id();
        String notDone = messages.get("trade.reasons.failed-refunded",
                "The trade didn't go through. Your money has been returned.");
        if (outcome == null || !outcome.ok()) {
            if (outcome != null) {
                prices.accept(outcome.row());
            }
            return CompletableFuture.completedFuture(refusal(TradeSide.BUY, itemId, outcome, notDone));
        }
        prices.accept(outcome.row());
        TradeRecords.Open trade = records.opened(outcome.logId(), player, profile, TradeSide.BUY, itemId, qty, charge, begin);
        return orTakenBack(trade, curve, () -> carryOutBuy(player, trade, curve, maxStack, notDone));
    }

    // whatever fails before anything has moved, the trade must not stay in the market
    private CompletableFuture<TradeResult> orTakenBack(TradeRecords.Open trade, Curve curve,
                                                       Supplier<CompletableFuture<TradeResult>> rest) {
        try {
            return rest.get();
        } catch (RuntimeException | LinkageError failure) {
            if (records.untouched(trade)) {
                records.takeBack(trade, curve, () -> { });
            }
            throw failure;
        }
    }

    private CompletableFuture<TradeResult> carryOutBuy(Player player, TradeRecords.Open trade, Curve curve, int maxStack,
                                                       String notDone) {
        String itemId = trade.itemId;
        UUID profile = trade.profile;
        long qty = trade.qty;
        double charge = trade.coins;
        Player buyer = receiving(player, profile);
        if (buyer == null || !records.moving(trade, buyer)) {
            return takeBack(trade, curve, TradeResult.fail(TradeResult.Status.ERROR, TradeSide.BUY, itemId, notDone));
        }
        boolean paid;
        try {
            paid = vault.withdraw(buyer, charge);
        } catch (RuntimeException | LinkageError unclear) {
            records.unclear(trade, false);
            throw unclear;
        }
        if (!paid) {
            return takeBack(trade, curve, TradeResult.fail(TradeResult.Status.INSUFFICIENT_FUNDS, TradeSide.BUY, itemId,
                    messages.get("trade.reasons.payment-failed", "Payment failed.")));
        }
        try {
            giveItems(buyer, itemId, maxStack, (int) qty);
        } finally {
            records.moved(trade);
        }
        recordLocally(buyer, profile, itemId, TradeSide.BUY, qty, charge);
        return CompletableFuture.completedFuture(TradeResult.ok(TradeSide.BUY, itemId, qty, charge));
    }

    private CompletableFuture<TradeResult> takeBack(TradeRecords.Open trade, Curve curve, TradeResult result) {
        return records.takeBack(trade, curve, () -> { }).thenApply(done -> result);
    }

    // Pays into the purse of the profile the trade began on. While that one isn't active, or the player is away and
    // nobody can tell whose purse an offline payment ends up in, the coins are kept for it. False if the economy refused.
    private boolean pay(TradeRecords.Open trade, Player player) {
        if (trade.profile == null || live(player, trade.profile) != null) {
            Player now = live(player);
            boolean paid;
            try {
                records.moving(trade, now == null ? player : now);
            } catch (RuntimeException | LinkageError economy) {
                logger.log(Level.WARNING, "The economy doesn't answer; the coins of a sale are kept for " + player.getName()
                        + ".", economy);
                keepPay(trade, player, false);
                return true;
            }
            try {
                paid = vault.deposit(player, trade.coins);
            } catch (RuntimeException | LinkageError unclear) {
                records.unclear(trade, true);
                throw unclear;
            }
            if (paid) {
                records.moved(trade);
            }
            return paid;
        }
        keepPay(trade, player, true);
        return true;
    }

    private void keepPay(TradeRecords.Open trade, Player player, boolean deliver) {
        records.kept(trade);
        keep(new Unkept(player, List.of(BazaarDatabase.PendingReturn.ofCoins(trade.itemId, trade.coins, trade.profile)),
                trade.coins + " coins", UUID.randomUUID().toString(), deliver, 0, trade.id));
    }

    private TradeResult refusal(TradeSide side, String itemId, TradeOutcome outcome, String otherwise) {
        if (outcome != null && outcome.status() == TradeOutcome.Status.FROZEN) {
            return TradeResult.fail(TradeResult.Status.DISABLED, side, itemId,
                    messages.get("trade.reasons.frozen", "This item is temporarily frozen."));
        }
        if (outcome != null && outcome.status() == TradeOutcome.Status.PRICE_MOVED) {
            return TradeResult.fail(TradeResult.Status.PRICE_MOVED, side, itemId,
                    messages.get("trade.reasons.price-moved", "The price just changed. Check it and try again."));
        }
        return TradeResult.fail(TradeResult.Status.ERROR, side, itemId, otherwise);
    }

    /**
     * What a {@link #sellAll} pass did, for the summary message. {@code retry} counts items handed back
     * because the price moved on another server or the sale didn't go through; {@code refusal} is set when
     * the run could not start at all (another trade in progress, shutting down).
     */
    public record SellAllResult(int distinctItems, long units, double proceeds, int blocked, int retry,
                                TradeResult refusal, List<String> skippedIds) {

        public SellAllResult {
            skippedIds = List.copyOf(skippedIds);
        }

        public SellAllResult(int distinctItems, long units, double proceeds, int blocked, int retry,
                             TradeResult refusal) {
            this(distinctItems, units, proceeds, blocked, retry, refusal, List.of());
        }

        public SellAllResult(int distinctItems, long units, double proceeds, int blocked) {
            this(distinctItems, units, proceeds, blocked, 0, null);
        }

        public boolean soldNothing() {
            return distinctItems == 0;
        }

        SellAllResult plus(TradeResult result) {
            if (result.ok()) {
                return new SellAllResult(distinctItems + 1, units + result.filled(), proceeds + result.total(),
                        blocked, retry, null, skippedIds);
            }
            // vetoed by EconGuard or frozen by an admin
            if (result.status() == TradeResult.Status.REJECTED_BY_GUARD
                    || result.status() == TradeResult.Status.DISABLED) {
                return new SellAllResult(distinctItems, units, proceeds, blocked + 1, retry, null,
                        skipping(result.itemId()));
            }
            if (result.status() == TradeResult.Status.PRICE_MOVED || result.status() == TradeResult.Status.ERROR) {
                return new SellAllResult(distinctItems, units, proceeds, blocked, retry + 1, null,
                        skipping(result.itemId()));
            }
            return new SellAllResult(distinctItems, units, proceeds, blocked, retry, null, skipping(result.itemId()));
        }

        // more of the item just sold, from another place
        SellAllResult plusMore(TradeResult result) {
            SellAllResult sum = plus(result);
            return !result.ok() ? sum
                    : new SellAllResult(distinctItems, sum.units, sum.proceeds, blocked, retry, null, skippedIds);
        }

        // an id listed as skipped, for callers that say which items didn't sell
        SellAllResult skip(String itemId) {
            return new SellAllResult(distinctItems, units, proceeds, blocked, retry, refusal, skipping(itemId));
        }

        private List<String> skipping(String itemId) {
            if (itemId == null || skippedIds.contains(itemId)) {
                return skippedIds;
            }
            List<String> more = new ArrayList<>(skippedIds);
            more.add(itemId);
            return more;
        }
    }

    /**
     * One item type a sell-all would sell: how many from the inventory and how many from sacks, and what they
     * pay together right now.
     */
    public record SellAllLine(MarketItem item, long held, long stored, double value) {
        public long amount() {
            return held + stored;
        }
    }

    /** What a sell-all of the inventory would sell now, in the order of {@code scope}. */
    public List<SellAllLine> sellAllPlan(Player player, Collection<MarketItem> scope) {
        return sellAllPlan(player, scope, SellSource.INVENTORY);
    }

    /** What {@link #sellAll} would sell now, in the order of {@code scope}. Prices can still move before it runs. */
    public List<SellAllLine> sellAllPlan(Player player, Collection<MarketItem> scope, SellSource source) {
        List<MarketItem> sellable = scope.stream().filter(item -> inSellAll(item) && !item.frozen()).toList();
        Map<String, Long> inSacks = storedOf(player, sellable, source).amounts();
        List<SellAllLine> plan = new ArrayList<>();
        for (MarketItem item : sellable) {
            long held = source.inventory() ? held(player, item.id(), sellAllFrom()) : 0;
            long stored = inSacks.getOrDefault(item.id(), 0L);
            double value = held + stored <= 0 ? 0
                    : vault.payout(PricingEngine.sellProceeds(curveFor(item, player), item.mid(), held + stored));
            if (value > 0) {
                plan.add(new SellAllLine(item, held, stored, value));
            }
        }
        return plan;
    }

    private Sacks.Stored storedOf(Player player, Collection<MarketItem> items, SellSource source) {
        return source.sacks() ? sacks.stored(player, items.stream().map(MarketItem::id).toList()) : Sacks.Stored.NOTHING;
    }

    private static boolean inSellAll(MarketItem item) {
        return item.inSellAll() && item.tradeMode().allows(TradeSide.SELL);
    }

    // the first inventory slot a sell-all touches; the hotbar is 0 to 8
    private int sellAllFrom() {
        return config.sellAllSkipsHotbar() ? 9 : 0;
    }

    private int held(Player player, String itemId, int firstSlot) {
        return firstSlot == 0 ? eco.countHeld(player, itemId) : eco.countHeld(player, itemId, firstSlot);
    }

    /**
     * Sell everything in the inventory that {@code scope} covers, one item after another. Blocked or
     * frozen items are counted and skipped rather than aborting the run; buy-only items, those with
     * {@code sell_all: false} and, if configured, the hotbar are skipped without counting. Completes on the
     * main thread.
     */
    public CompletableFuture<SellAllResult> sellAll(Player player, Collection<MarketItem> scope) {
        Map<String, Long> all = new LinkedHashMap<>();
        for (MarketItem listed : scope) {
            all.put(listed.id(), Long.MAX_VALUE);
        }
        return sellAll(player, all);
    }

    /** {@link #sellAll(Player, Collection)}, from the inventory, the player's sacks or both. */
    public CompletableFuture<SellAllResult> sellAll(Player player, Collection<MarketItem> scope, SellSource source) {
        Map<String, Long> all = new LinkedHashMap<>();
        for (MarketItem listed : scope) {
            all.put(listed.id(), Long.MAX_VALUE);
        }
        return sellAll(player, source.inventory() ? all : Map.of(), source.sacks() ? all : Map.of());
    }

    /** {@link #sellAll(Player, Collection)} for the items in {@code amounts}, at most that many of each. */
    public CompletableFuture<SellAllResult> sellAll(Player player, Map<String, Long> amounts) {
        return sellAll(player, amounts, Map.of());
    }

    /** Sells at most {@code held} of each item from the inventory and at most {@code stored} from the player's sacks. */
    public CompletableFuture<SellAllResult> sellAll(Player player, Map<String, Long> held, Map<String, Long> stored) {
        TradeResult refused = refuseStart(player, TradeSide.SELL, null);
        if (refused != null) {
            return CompletableFuture.completedFuture(new SellAllResult(0, 0, 0, 0, 0, refused));
        }
        UUID owner = player.getUniqueId();
        UUID profile = profiles.active(owner);
        int firstSlot = sellAllFrom();
        // read once: every take is checked against the sacks' own count again
        Sacks.Stored inSacks = stored.isEmpty() ? Sacks.Stored.NOTHING : storedOf(player, stored.keySet().stream()
                .map(market::get).filter(item -> item != null && inSellAll(item)).toList(), SellSource.SACKS);
        Set<String> ids = new LinkedHashSet<>(held.keySet());
        ids.addAll(stored.keySet());
        CompletableFuture<SellAllResult> run = CompletableFuture.completedFuture(new SellAllResult(0, 0, 0, 0));
        for (String id : ids) {
            long most = held.getOrDefault(id, 0L);
            long mostStored = Math.min(stored.getOrDefault(id, 0L), inSacks.amounts().getOrDefault(id, 0L));
            run = run.thenCompose(sofar -> {
                // looked up again: the caller's collection can predate a reload that changed the mode
                MarketItem item = market.get(id);
                // stop when they left: the old handle's inventory was saved at quit, so taking from it pays for
                // items they keep
                Player current = live(player);
                // or were moved to another profile, whose inventory nobody asked to sell
                if (current == null || !profiles.isOn(owner, profile) || records.busy(owner)) {
                    return CompletableFuture.completedFuture(sofar);
                }
                if (item == null || !inSellAll(item)) {
                    return CompletableFuture.completedFuture(sofar);
                }
                CompletableFuture<SellAllResult> fromInventory = most <= 0 || held(current, id, firstSlot) <= 0
                        ? CompletableFuture.completedFuture(sofar)
                        : startSell(current, id, most, firstSlot).thenApply(sofar::plus);
                return fromInventory.thenCompose(after -> sellStored(player, profile, id, mostStored, inSacks,
                        sofar, after));
            });
        }
        return run.handle((result, failure) -> {
            busy.exit(owner);
            if (failure == null) {
                return result;
            }
            logger.log(Level.SEVERE, "Bazaar sell-all by " + player.getName() + " (" + owner
                    + ") failed part way; check their balance and inventory.", failure);
            return new SellAllResult(0, 0, 0, 0, 0, TradeResult.fail(TradeResult.Status.ERROR, TradeSide.SELL, null,
                    messages.get("trade.reasons.generic", "Trade failed.")));
        });
    }

    // the sacks' part of one item in a sell-all; sofar is the run before that item, after includes its inventory part
    private CompletableFuture<SellAllResult> sellStored(Player player, UUID profile, String id, long amount,
                                                        Sacks.Stored inSacks, SellAllResult sofar, SellAllResult after) {
        Player current = live(player);
        boolean refused = after.blocked() > sofar.blocked() || after.retry() > sofar.retry();
        if (amount <= 0 || refused || current == null || closed || !profiles.isOn(player.getUniqueId(), profile)
                || records.busy(player.getUniqueId())) {
            return CompletableFuture.completedFuture(after);
        }
        boolean sold = after.distinctItems() > sofar.distinctItems();
        return startSellFrom(current, id, amount, n -> inSacks.take(id, n), n -> inSacks.giveBack(id, n))
                .thenApply(result -> sold ? after.plusMore(result) : after.plus(result));
    }

    /**
     * Sells up to {@code amount} of {@code itemId} from storage other than the player's inventory (another
     * plugin's, such as RoyalSacks). Every check of a normal sale runs first; then {@code take} is called once with
     * how many to remove, at most {@code amount}. It must remove exactly that many and complete true once the removal
     * is stored, or remove nothing and complete false. A removal not answered within 30 seconds refuses the sale, and
     * is given back should it still happen. If the price has changed too much by then, or the payment fails,
     * {@code giveBack} is called once on the main thread with the same number, possibly after the player left.
     * Completes on the main thread.
     */
    public CompletableFuture<TradeResult> sellFrom(Player player, String itemId, long amount,
                                                   LongFunction<CompletableFuture<Boolean>> take,
                                                   LongConsumer giveBack) {
        return guarded(player, TradeSide.SELL, itemId, () -> startSellFrom(player, itemId, amount, take, giveBack));
    }

    /**
     * {@link #sellFrom} for several items in one run, one after another, like {@link #sellAll}. Items that
     * can't be sold (unknown, buy-only, frozen, vetoed, price moved) are skipped and listed in
     * {@link SellAllResult#skippedIds()}; for those take is never called, or its removal is given back.
     */
    public CompletableFuture<SellAllResult> sellAllFrom(Player player, Map<String, Long> amounts,
                                                        BiFunction<String, Long, CompletableFuture<Boolean>> take,
                                                        BiConsumer<String, Long> giveBack) {
        TradeResult refused = refuseStart(player, TradeSide.SELL, null);
        if (refused != null) {
            return CompletableFuture.completedFuture(new SellAllResult(0, 0, 0, 0, 0, refused));
        }
        UUID owner = player.getUniqueId();
        UUID profile = profiles.active(owner);
        Map<String, Long> order = new LinkedHashMap<>(amounts);
        CompletableFuture<SellAllResult> run = CompletableFuture.completedFuture(new SellAllResult(0, 0, 0, 0));
        for (Map.Entry<String, Long> entry : order.entrySet()) {
            String id = entry.getKey();
            long amount = entry.getValue() == null ? 0 : entry.getValue();
            run = run.thenCompose(sofar -> {
                // the storage belongs to the player: stop when they left or changed profile, as the inventory
                // sell-all does. Also stop at shutdown rather than start another removal
                if (closed || live(player, profile) == null || records.busy(owner)) {
                    return CompletableFuture.completedFuture(sofar);
                }
                MarketItem item = market.get(id);
                if (amount <= 0) {
                    return CompletableFuture.completedFuture(sofar);
                }
                if (item == null || !item.tradeMode().allows(TradeSide.SELL)) {
                    return CompletableFuture.completedFuture(sofar.skip(id));
                }
                return startSellFrom(player, id, amount, n -> take.apply(id, n), n -> giveBack.accept(id, n))
                        .thenApply(sofar::plus);
            });
        }
        return run.handle((result, failure) -> {
            busy.exit(owner);
            if (failure == null) {
                return result;
            }
            logger.log(Level.SEVERE, "Bazaar sale from storage by " + player.getName() + " (" + owner
                    + ") failed part way; check their balance and storage.", failure);
            return new SellAllResult(0, 0, 0, 0, 0, TradeResult.fail(TradeResult.Status.ERROR, TradeSide.SELL, null,
                    messages.get("trade.reasons.generic", "Trade failed.")));
        });
    }

    private CompletableFuture<TradeResult> startSellFrom(Player player, String itemId, long amount,
                                                         LongFunction<CompletableFuture<Boolean>> take,
                                                         LongConsumer giveBack) {
        MarketItem item = market.get(itemId);
        if (item == null) {
            return failed(TradeResult.Status.UNKNOWN_ITEM, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.unknown-item", "Unknown item."));
        }
        TradeResult refused = tradeModeRefusal(item, TradeSide.SELL);
        if (refused != null) {
            return CompletableFuture.completedFuture(refused);
        }
        if (item.frozen()) {
            return failed(TradeResult.Status.DISABLED, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.frozen", "This item is temporarily frozen."));
        }
        if (amount <= 0) {
            return failed(TradeResult.Status.ERROR, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.invalid-amount", "Invalid amount."));
        }
        long fill = amount;
        Curve curve = curveFor(item, player);
        double quoted = item.mid();
        double value = PricingEngine.sellProceeds(curve, quoted, fill);
        double proceeds = vault.payout(value);
        if (proceeds <= 0 && value > 0) {
            return worthNothing(itemId);
        }
        if (!guard.allow(player, TradeSide.SELL, itemId, fill, proceeds)) {
            return failed(TradeResult.Status.REJECTED_BY_GUARD, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.blocked", "Trade blocked."));
        }
        UUID seller = player.getUniqueId();
        UUID profile = profiles.active(seller);
        TradeStore.Begin begin = records.begin(player, true);
        return db.submit("sell " + itemId + " from storage",
                        () -> database.trade(curve, TradeSide.SELL, fill, quoted, seller, profile, proceeds, begin))
                .handleAsync((outcome, failure) -> outcome, db.mainThread())
                .thenCompose(outcome -> {
                    String notDone = messages.get("trade.reasons.failed-returned",
                            "The trade didn't go through. Your items have been returned.");
                    if (outcome != null) {
                        prices.accept(outcome.row());
                    }
                    if (outcome == null || !outcome.ok()) {
                        return CompletableFuture.completedFuture(refusal(TradeSide.SELL, itemId, outcome, notDone));
                    }
                    TradeRecords.Open trade = records.opened(outcome.logId(), player, profile, TradeSide.SELL, itemId, fill,
                            proceeds, begin);
                    if (closed || live(player, profile) == null) {
                        return takeBack(trade, curve, TradeResult.fail(TradeResult.Status.ERROR, TradeSide.SELL, itemId, notDone));
                    }
                    return takeFromStorage(player, trade, curve, quoted, take, giveBack);
                });
    }

    // the trade is on record; it is made once the items have come out
    private CompletableFuture<TradeResult> takeFromStorage(Player player, TradeRecords.Open trade, Curve curve, double quoted,
                                                           LongFunction<CompletableFuture<Boolean>> take,
                                                           LongConsumer giveBack) {
        StorageTake storage = new StorageTake(player.getName() + " (" + trade.player + ")", trade.itemId, trade.qty, giveBack);
        storageTakes.add(storage);
        storage.start(take);
        return storage.answer.handleAsync((taken, failure) -> {
                    storageTakes.remove(storage);
                    if (failure != null) {
                        logger.log(Level.SEVERE, "Taking " + storage + " out of storage for a bazaar sale did not answer"
                                + " properly; nothing was sold. If the items turn out to be taken later they are given"
                                + " back; otherwise check that player's storage.", failure);
                    }
                    return failure == null && taken;
                }, db.mainThread())
                .thenCompose(taken -> taken
                        ? records.took(trade, curve, quoted)
                                .thenCompose(outcome -> finishSellFrom(player, trade, curve, outcome, giveBack))
                        : takeBack(trade, curve, TradeResult.fail(TradeResult.Status.INSUFFICIENT_ITEMS, TradeSide.SELL,
                                trade.itemId, messages.get("trade.reasons.storage-changed",
                                        "Those items are no longer there. Please try again."))));
    }

    // main thread
    private CompletableFuture<TradeResult> finishSellFrom(Player player, TradeRecords.Open trade, Curve curve,
                                                          TradeOutcome outcome, LongConsumer giveBack) {
        if (outcome != null) {
            prices.accept(outcome.row());
        }
        if (outcome == null || !outcome.ok()) {
            return takeBackToStorage(player, trade, curve, giveBack, refusal(TradeSide.SELL, trade.itemId, outcome,
                    messages.get("trade.reasons.failed-returned",
                            "The trade didn't go through. Your items have been returned.")));
        }
        if (!pay(trade, player)) {
            return takeBackToStorage(player, trade, curve, giveBack, TradeResult.fail(TradeResult.Status.ERROR,
                    TradeSide.SELL, trade.itemId, messages.get("trade.reasons.payment-failed-returned",
                            "Payment failed. Your items have been returned.")));
        }
        Player seller = live(player);
        recordLocally(seller != null ? seller : player, trade.profile, trade.itemId, TradeSide.SELL, trade.qty, trade.coins);
        return CompletableFuture.completedFuture(TradeResult.ok(TradeSide.SELL, trade.itemId, trade.qty, trade.coins));
    }

    // The items go back once the trade is off the record. A server that stops before that pays for them at the next
    // join, or asks staff, so they must not be in the storage as well.
    private CompletableFuture<TradeResult> takeBackToStorage(Player player, TradeRecords.Open trade, Curve curve,
                                                             LongConsumer giveBack, TradeResult result) {
        return records.takeBack(trade, curve, () -> returnToStorage(player, trade.itemId, trade.qty, giveBack))
                .thenApply(stored -> stored ? result : TradeResult.fail(TradeResult.Status.ERROR, TradeSide.SELL, trade.itemId,
                        messages.get("trade.reasons.returned-later",
                                "The trade didn't go through. Your items are returned as soon as possible.")));
    }

    private void returnToStorage(Player player, String itemId, long qty, LongConsumer giveBack) {
        returnToStorage(player.getName() + " (" + player.getUniqueId() + ")", itemId, qty, giveBack);
    }

    private void returnToStorage(String owner, String itemId, long qty, LongConsumer giveBack) {
        try {
            giveBack.accept(qty);
        } catch (RuntimeException | LinkageError e) {
            logger.log(Level.SEVERE, "Could not return " + qty + " " + itemId + " to the storage of " + owner
                    + " after a bazaar sale was refused. Give them back by hand.", e);
        }
    }

    /**
     * For onDisable, after {@link #close} and before the last database work runs: waits for storages asked to
     * remove items, so those sales still go through or are given back. A storage that hasn't answered by then
     * sells nothing. {@code drain} runs what is queued for the main thread.
     */
    public void finishStorageTakes(Runnable drain, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        drain.run();
        while (!storageTakes.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            drain.run();
        }
        for (StorageTake late : List.copyOf(storageTakes)) {
            late.answer.completeExceptionally(new TimeoutException("RoyalBazaar is shutting down"));
        }
    }

    /** For onDisable, once nothing runs the main-thread queue any more. */
    public void stopped() {
        synchronized (storageTakes) {
            stopped = true;
            records.stopped();
        }
    }

    /**
     * One removal another plugin's storage was asked for. {@code answer} is what the sale goes by: the storage's
     * own answer, or a failure when none came in time. Items removed after that are given back, so a slow
     * storage neither loses them nor holds the player's trade slot.
     */
    private final class StorageTake {
        private final CompletableFuture<Boolean> answer = new CompletableFuture<>();
        private final String owner;
        private final String itemId;
        private final long qty;
        private final LongConsumer giveBack;

        StorageTake(String owner, String itemId, long qty, LongConsumer giveBack) {
            this.owner = owner;
            this.itemId = itemId;
            this.qty = qty;
            this.giveBack = giveBack;
        }

        void start(LongFunction<CompletableFuture<Boolean>> take) {
            CompletableFuture<Boolean> removal;
            try {
                removal = take.apply(qty);
            } catch (RuntimeException | LinkageError e) {
                answer.completeExceptionally(e);
                return;
            }
            if (removal == null) {
                answer.complete(false);
                return;
            }
            removal.whenComplete((removed, failure) -> {
                if (failure != null) {
                    answer.completeExceptionally(failure);
                } else if (!answer.complete(Boolean.TRUE.equals(removed)) && Boolean.TRUE.equals(removed)) {
                    late();
                }
            });
            answer.orTimeout(storageTimeoutMillis, TimeUnit.MILLISECONDS);
        }

        // any thread: the sale was already given up
        private void late() {
            logger.warning("Storage took " + this + " only after the bazaar sale was given up; giving them back.");
            synchronized (storageTakes) {
                if (!stopped) {
                    db.mainThread().execute(() -> returnToStorage(owner, itemId, qty, giveBack));
                    return;
                }
            }
            // the plugin is disabled, so nothing can hand this to the main thread any more
            returnToStorage(owner, itemId, qty, giveBack);
        }

        @Override
        public String toString() {
            return qty + " " + itemId + " of " + owner;
        }
    }

    // an economy without decimals pays nothing for a few cheap items; selling them would just delete them
    private CompletableFuture<TradeResult> worthNothing(String itemId) {
        return failed(TradeResult.Status.INSUFFICIENT_ITEMS, TradeSide.SELL, itemId,
                messages.get("trade.reasons.worth-nothing", "That is worth less than one coin. Sell more at once."));
    }

    private CompletableFuture<TradeResult> startSell(Player player, String itemId, long amount, int firstSlot) {
        MarketItem item = market.get(itemId);
        if (item == null) {
            return failed(TradeResult.Status.UNKNOWN_ITEM, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.unknown-item", "Unknown item."));
        }
        TradeResult refused = tradeModeRefusal(item, TradeSide.SELL);
        if (refused != null) {
            return CompletableFuture.completedFuture(refused);
        }
        if (item.frozen()) {
            return failed(TradeResult.Status.DISABLED, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.frozen", "This item is temporarily frozen."));
        }
        if (amount <= 0) {
            return failed(TradeResult.Status.ERROR, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.invalid-amount", "Invalid amount."));
        }
        int held = held(player, itemId, firstSlot);
        if (held <= 0) {
            return failed(TradeResult.Status.INSUFFICIENT_ITEMS, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.none-to-sell", "You have none to sell."));
        }
        long fill = Math.min(amount, held); // amount == Long.MAX_VALUE for "sell all"
        Curve curve = curveFor(item, player);
        double quoted = item.mid();
        double value = PricingEngine.sellProceeds(curve, quoted, fill);
        double proceeds = vault.payout(value);
        if (proceeds <= 0 && value > 0) {
            return worthNothing(itemId);
        }

        if (!guard.allow(player, TradeSide.SELL, itemId, fill, proceeds)) {
            return failed(TradeResult.Status.REJECTED_BY_GUARD, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.blocked", "Trade blocked."));
        }

        UUID seller = player.getUniqueId();
        UUID profile = profiles.active(seller);
        TradeStore.Begin begin = records.begin(player, false);
        return db.submit("sell " + itemId,
                        () -> database.trade(curve, TradeSide.SELL, fill, quoted, seller, profile, proceeds, begin))
                .handleAsync((outcome, failure) -> outcome, db.mainThread())
                .thenCompose(outcome -> finishSell(player, profile, curve, fill, proceeds, firstSlot, begin, outcome));
    }

    // main thread; outcome is null when the transaction failed
    private CompletableFuture<TradeResult> finishSell(Player player, UUID profile, Curve curve, long qty, double proceeds,
                                                      int firstSlot, TradeStore.Begin begin, TradeOutcome outcome) {
        String itemId = curve.id();
        String notDone = messages.get("trade.reasons.failed-returned",
                "The trade didn't go through. Your items have been returned.");
        if (outcome == null || !outcome.ok()) {
            if (outcome != null) {
                prices.accept(outcome.row());
            }
            return CompletableFuture.completedFuture(refusal(TradeSide.SELL, itemId, outcome, notDone));
        }
        prices.accept(outcome.row());
        TradeRecords.Open trade = records.opened(outcome.logId(), player, profile, TradeSide.SELL, itemId, qty, proceeds, begin);
        return orTakenBack(trade, curve, () -> carryOutSale(player, trade, curve, firstSlot, notDone));
    }

    private CompletableFuture<TradeResult> carryOutSale(Player player, TradeRecords.Open trade, Curve curve, int firstSlot,
                                                        String notDone) {
        String itemId = trade.itemId;
        UUID profile = trade.profile;
        long qty = trade.qty;
        double proceeds = trade.coins;
        Player seller = receiving(player, profile);
        if (seller == null) {
            return takeBack(trade, curve, TradeResult.fail(TradeResult.Status.ERROR, TradeSide.SELL, itemId, notDone));
        }
        // plan on cloned stacks and hand back what was taken on refusal; never rebuild stacks from the id,
        // a custom stack may carry unique metadata
        List<ItemStack> taken = new ArrayList<>();
        ItemStack[] left = reserveItems(seller.getInventory().getStorageContents(), itemId, (int) qty, firstSlot, taken);
        if (left == null) {
            return takeBack(trade, curve, TradeResult.fail(TradeResult.Status.INSUFFICIENT_ITEMS, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.inventory-changed", "Your inventory changed. Please try again.")));
        }
        if (!records.moving(trade, seller)) {
            return takeBack(trade, curve, TradeResult.fail(TradeResult.Status.ERROR, TradeSide.SELL, itemId, notDone));
        }
        seller.getInventory().setStorageContents(left);
        boolean paid;
        try {
            paid = vault.deposit(seller, proceeds);
        } catch (RuntimeException | LinkageError unclear) {
            records.unclear(trade, true);
            throw unclear;
        }
        if (!paid) {
            giveBack(seller, taken);
            return takeBack(trade, curve, TradeResult.fail(TradeResult.Status.ERROR, TradeSide.SELL, itemId,
                    messages.get("trade.reasons.payment-failed-returned", "Payment failed. Your items have been returned.")));
        }
        records.moved(trade);
        recordLocally(seller, profile, itemId, TradeSide.SELL, qty, proceeds);
        return CompletableFuture.completedFuture(TradeResult.ok(TradeSide.SELL, itemId, qty, proceeds));
    }

    private static void giveBack(Player player, List<ItemStack> taken) {
        for (ItemStack stack : taken) {
            for (ItemStack drop : player.getInventory().addItem(stack).values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), drop);
            }
        }
    }

    // Coins and stacks of one trade or one delivery, so all of one profile.
    private void keepRows(Player seller, List<BazaarDatabase.PendingReturn> stacks, String what) {
        keep(new Unkept(seller, stacks, what, UUID.randomUUID().toString(), true, 0, null));
    }

    /**
     * Coins and stacks that belong in the database until their owner can take them.
     *
     * @param ref the same for every attempt, so one that was stored after all isn't stored twice
     * @param deliver whether to look at once if the owner is there to take them
     * @param trade the trade on record they come from, or null; its record ends with this
     */
    private record Unkept(Player seller, List<BazaarDatabase.PendingReturn> rows, String what, String ref,
                          boolean deliver, long retryAt, Long trade) {
    }

    // main thread
    private void keep(Unkept job) {
        Player seller = job.seller();
        UUID owner = seller.getUniqueId();
        // after they left a coop, whatever still comes in for it belongs where the rest of their things went
        Profiles.Owner now = profiles.whereNow(owner, job.rows().getFirst().profile());
        List<BazaarDatabase.PendingReturn> kept = job.rows().stream().map(row ->
                new BazaarDatabase.PendingReturn(row.itemId(), row.stack(), now.profile(), row.coins())).toList();
        try {
            db.submit("keep returns for " + now.player(), () -> {
                database.addReturns(now.player(), kept, job.ref(), job.trade());
                return null;
            }).whenCompleteAsync((ignored, failure) -> {
                if (failure != null) {
                    notKept(job, failure);
                    return;
                }
                // the readable record of what was kept, should the stored stacks later be lost or unreadable
                logger.info("Keeping " + job.what() + " from a bazaar trade of " + seller.getName() + " (" + owner + ") for "
                        + now.player() + (now.profile() == null ? "" : " on profile " + now.profile())
                        + ": they could not take it when it was done.");
                // they may have come back while this was being written
                Player back = closed || !job.deliver() ? null : seller.getServer().getPlayer(now.player());
                if (back != null) {
                    deliverReturns(back);
                }
            }, db.mainThread());
        } catch (RuntimeException closing) {
            notKept(job, closing);
        }
    }

    private void notKept(Unkept job, Throwable failure) {
        String whose = job.what() + " from a bazaar trade of " + job.seller().getName() + " (" + job.seller().getUniqueId() + ")";
        if (!closed) {
            logger.log(Level.WARNING, "Could not store " + whose + " yet; trying again.", failure);
            unkept.add(new Unkept(job.seller(), job.rows(), job.what(), job.ref(), job.deliver(),
                    System.currentTimeMillis() + keepRetryMillis, job.trade()));
            return;
        }
        if (job.trade() != null) {
            logger.log(Level.WARNING, "Could not store " + whose + " before the bazaar closed. The trade is still on record"
                    + " and is settled when they join again.", failure);
            return;
        }
        StringBuilder data = new StringBuilder();
        for (BazaarDatabase.PendingReturn row : job.rows()) {
            data.append("\n  ").append(row.itemId()).append(": ").append(row.coins() != 0 ? row.coins() + " coins"
                    : Base64.getEncoder().encodeToString(row.stack()));
        }
        logger.log(Level.SEVERE, "Could not store " + whose + " before the bazaar closed. Give it back by hand"
                + (job.rows().getFirst().profile() == null ? "" : ", on profile " + job.rows().getFirst().profile())
                + ":" + data, failure);
    }

    void keepRetryMillis(long millis) {
        keepRetryMillis = millis;
    }

    /** Stores what the database refused earlier. Every second, on the main thread. */
    public void tick() {
        long now = System.currentTimeMillis();
        retryKeeping(job -> job.retryAt() <= now);
        records.tick();
        for (Owing debt : owing.values().stream().filter(debt -> debt.at() <= now).toList()) {
            owing.remove(debt.player().getUniqueId());
            Player current = live(debt.player());       // joining looks again
            if (current != null && hasCoins(current)) {
                deliverReturns(current);
            } else if (current != null) {
                owe(current);
            }
        }
        List<Player> due = List.copyOf(toDeliver.values());
        toDeliver.clear();
        due.forEach(player -> {
            Player current = live(player);
            if (current != null) {
                deliverReturns(current);
            }
        });
    }

    private void retryKeeping(Predicate<Unkept> due) {
        List<Unkept> jobs = unkept.stream().filter(due).toList();
        unkept.removeAll(jobs);
        jobs.forEach(this::keep);
    }

    /**
     * Hands over the items and coins kept for a player whose trade finished after they left: those from the
     * profile they are on now. Does nothing while they are dead or their profile is still loading, and waits for a trade
     * of theirs that is going through. Completes on the main thread; if they have left again or switched by then,
     * everything is kept for later.
     */
    public void deliverReturns(Player player) {
        UUID owner = player.getUniqueId();
        // a dead player gets them after respawning; while a store is being tried again, some may already be there
        if (player.isDead() || profiles.notReady(owner)
                || unkept.stream().anyMatch(job -> job.seller().getUniqueId().equals(owner))) {
            return;
        }
        // one at a time, as each needs to know the purse before it
        if (closed || records.busy(owner) || !busy.tryEnter(owner)) {
            toDeliver.put(owner, player);
            return;
        }
        UUID profile = profiles.active(owner);
        String name = player.getName();
        TradeStore.Begin begin;
        try {
            begin = records.beginKept(player);
        } catch (RuntimeException | LinkageError economy) {
            busy.exit(owner);
            logger.log(Level.WARNING, "The economy doesn't answer; what the bazaar kept for " + name
                    + " waits for the next join.", economy);
            return;
        }
        // logged before the rows go, so a crash before delivery leaves what to give back by hand; removing them
        // only after delivery would instead risk handing the stacks over twice
        db.submit("returns for " + owner, () -> database.takeReturns(owner, profile, begin, stack ->
                        logger.info("Taking " + (stack.coins() != 0 ? stack.coins() + " coins kept from a bazaar trade of "
                                + stack.itemId() : "a kept bazaar stack of " + stack.itemId()) + " for " + name + " (" + owner
                                + (profile == null ? "" : ", profile " + profile) + ") to hand back"
                                + (stack.coins() != 0 ? "." : ": " + Base64.getEncoder().encodeToString(stack.stack())))))
                .<Void>handleAsync((taken, failure) -> {
                    if (failure != null) {
                        logger.log(Level.WARNING, "Could not check for bazaar items to return to " + player.getName()
                                + "; they are kept for the next join.", failure);
                        return null;
                    }
                    List<BazaarDatabase.PendingReturn> stacks = taken.rows();
                    if (stacks.isEmpty()) {
                        return null;
                    }
                    Player current = receiving(player, profile);
                    if (taken.owes()) {
                        owe(player);
                    }
                    payKept(player, current, profile, taken, begin);
                    List<ItemStack> items = new ArrayList<>();
                    List<BazaarDatabase.PendingReturn> readable = new ArrayList<>();
                    for (BazaarDatabase.PendingReturn stack : stacks) {
                        if (stack.coins() != 0) {
                            continue;
                        }
                        try {
                            items.add(ItemStack.deserializeBytes(stack.stack()));
                            readable.add(stack);
                        } catch (RuntimeException unreadable) {
                            logger.log(Level.SEVERE, "Could not read a bazaar stack of " + stack.itemId() + " kept for "
                                    + player.getName() + " (" + owner + "). Give it back by hand; its data was logged"
                                    + " just before.", unreadable);
                        }
                    }
                    if (readable.isEmpty()) {
                        return null;
                    }
                    if (current == null) {
                        // each row keeps its own item id; the unreadable ones are not kept again, the log above has them
                        int kept = items.stream().mapToInt(ItemStack::getAmount).sum();
                        keepRows(player, readable, kept + " item(s)");
                        return null;
                    }
                    int count = 0;
                    for (ItemStack item : items) {
                        count += item.getAmount();
                        for (ItemStack drop : current.getInventory().addItem(item).values()) {
                            current.getWorld().dropItemNaturally(current.getLocation(), drop);
                        }
                    }
                    saver.saveNowAsync(current.getUniqueId());
                    logger.info("Returned " + count + " item(s) to " + current.getName()
                            + " from a bazaar sale that was refused after they left.");
                    messages.send(current, "trade.returned-while-away",
                            "&aYou got back &f{amount} &aitem(s) from a bazaar sale that didn't go through.",
                            Map.of("amount", String.valueOf(count)));
                    return null;
                }, db.mainThread())
                .whenComplete((done, failure) -> busy.exit(owner));
    }

    private void owe(Player player) {
        owing.put(player.getUniqueId(), new Owing(player, System.currentTimeMillis() + OWED_RETRY_MS));
    }

    private boolean hasCoins(Player player) {
        try {
            return vault.balance(player) > 0;
        } catch (RuntimeException | LinkageError economy) {
            return false;
        }
    }

    // what trades left to pay and to take is evened out; player is null when they are not there to take it any more
    private void payKept(Player owner, Player player, UUID profile, BazaarDatabase.Taken taken, TradeStore.Begin begin) {
        double coins = taken.coins();
        if (coins == 0) {
            return;
        }
        TradeRecords.Open record = records.opened(taken.record(), owner, profile, coins < 0 ? TradeSide.BUY : TradeSide.SELL,
                TradeStore.KEPT, 0, Math.abs(coins), begin);
        List<BazaarDatabase.PendingReturn> rows =
                List.of(BazaarDatabase.PendingReturn.ofCoins(TradeStore.KEPT, coins, profile));
        if (player == null) {
            records.kept(record);
            keep(new Unkept(owner, rows, coins + " coins", UUID.randomUUID().toString(), true, 0, record.id));
            return;
        }
        boolean paid;
        try {
            records.moving(record, player);
            paid = coins > 0 ? vault.deposit(player, coins) : vault.withdraw(player, -coins);
        } catch (RuntimeException | LinkageError unclear) {
            records.unclear(record, true);
            logger.log(Level.WARNING, "The economy failed while paying " + player.getName() + " (" + player.getUniqueId() + ") "
                    + coins + " coins kept from a bazaar trade.", unclear);
            return;
        }
        if (!paid) {
            if (coins < 0) {
                owe(player);
            }
            records.kept(record);
            logger.warning("The economy refused " + coins + " coins kept for " + player.getName() + " (" + player.getUniqueId()
                    + ") from a bazaar trade. They stay kept until the player joins again or changes profile.");
            keep(new Unkept(player, rows, coins + " coins", UUID.randomUUID().toString(), false, 0, record.id));
            return;
        }
        records.moved(record);
        if (coins < 0) {
            logger.info("Took " + -coins + " coins from " + player.getName() + " for bazaar trades that finished without them.");
            messages.send(player, "trade.charged-later", "&eYou paid &f${amount} &efor a bazaar trade that finished without you.",
                    Map.of("amount", vault.formatTotal(-coins)));
            return;
        }
        logger.info("Paid " + player.getName() + " " + coins + " coins kept from a bazaar trade they had left.");
        messages.send(player, "trade.paid-while-away", "&aYou got &e${amount} &afrom a bazaar trade that finished without you.",
                Map.of("amount", vault.formatTotal(coins)));
    }

    private void recordLocally(Player player, UUID profile, String itemId, TradeSide side, long qty, double total) {
        MarketItem item = market.get(itemId);
        if (item != null) {
            if (side == TradeSide.BUY) {
                item.volume().recordBuy(qty);
            } else {
                item.volume().recordSell(qty);
            }
        }
        guard.observe(player, profile, side, itemId, qty, total);
        tell(player, profile, side, itemId, qty, total);
    }

    /** Admin set or reset; {@code mid} must already be clamped. Completes on the main thread with the new row, null when it was not saved. */
    public CompletableFuture<StateRow> setMid(String itemId, double mid) {
        Curve curve = storedBy(itemId);
        return db.submit("set price " + itemId, () -> database.setMid(curve.stateId(), curve.toStored(mid)))
                .handleAsync(this::accepted, db.mainThread());
    }

    /** Freezes or unfreezes an item, and those sharing its price, on every server. Completes on the main thread with the new row, null when it was not saved. */
    public CompletableFuture<StateRow> setFrozen(String itemId, boolean frozen) {
        String storedAs = storedBy(itemId).stateId();
        return db.submit((frozen ? "freeze " : "unfreeze ") + itemId, () -> database.setFrozen(storedAs, frozen))
                .handleAsync(this::accepted, db.mainThread());
    }

    // for an item a reload has just removed, a curve on a row of its own name, which is what it had
    private Curve storedBy(String itemId) {
        MarketItem item = market.get(itemId);
        return item != null ? item.curve() : new Curve(itemId, 0, 0, 1, 0, 0, 1);
    }

    // null when the write failed (DbExecutor logged why), so callers still answer on the main thread
    private StateRow accepted(StateRow row, Throwable failure) {
        if (failure != null) {
            return null;
        }
        prices.accept(row);
        return row;
    }

    private static CompletableFuture<TradeResult> failed(TradeResult.Status status, TradeSide side, String itemId,
                                                         String message) {
        return CompletableFuture.completedFuture(TradeResult.fail(status, side, itemId, message));
    }

    /**
     * Quantity for a "fill my inventory" buy: as many as fit, capped by what the player can afford
     * (binary search, since unit price rises with quantity). 0 when nothing fits or is affordable.
     */
    public long fillAmount(Player player, String itemId) {
        MarketItem item = market.get(itemId);
        if (item == null || !item.tradeMode().allows(TradeSide.BUY)) {
            return 0;
        }
        long capacity = room(player, itemId);
        long maxOrder = config.maxOrder();
        if (maxOrder > 0) {
            capacity = Math.min(capacity, maxOrder);
        }
        if (capacity <= 0) {
            return 0;
        }
        double balance = vault.balance(player);
        Curve curve = curveFor(item, player);
        long low = 0;
        long high = capacity;
        while (low < high) {
            long mid = low + (high - low + 1) / 2;
            if (vault.charge(PricingEngine.buyCost(curve, item.mid(), mid)) <= balance) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    // counts only stacks the delivered ones merge with, as addItem does; a listing accepts more than that
    private int spaceFor(Player player, ItemStack prototype, int wanted) {
        int max = prototype.getMaxStackSize();
        int space = 0;
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.isEmpty()) {
                space += max;
            } else if (prototype.isSimilar(stack)) {
                space += Math.max(0, max - stack.getAmount());
            }
            if (space >= wanted) {
                return wanted;
            }
        }
        return space;
    }

    private void giveItems(Player player, String itemId, int max, int amount) {
        int remaining = amount;
        while (remaining > 0) {
            int stackSize = Math.min(max, remaining);
            ItemStack stack = eco.create(itemId, stackSize);
            Map<Integer, ItemStack> overflow = player.getInventory().addItem(stack);
            for (ItemStack drop : overflow.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), drop);
            }
            remaining -= stackSize;
        }
    }

    // works on clones, never live stacks; null means the quote is stale. taken gets a copy of each part removed
    ItemStack[] reserveItems(ItemStack[] original, String itemId, int amount, int firstSlot,
                                     List<ItemStack> taken) {
        int remaining = amount;
        ItemStack[] contents = new ItemStack[original.length];
        for (int i = 0; i < original.length; i++) {
            contents[i] = original[i] == null ? null : original[i].clone();
        }
        for (int i = firstSlot; i < contents.length && remaining > 0; i++) {
            ItemStack stack = contents[i];
            if (!eco.matches(itemId, stack)) {
                continue;
            }
            int take = Math.min(remaining, stack.getAmount());
            ItemStack part = stack.clone();
            part.setAmount(take);
            taken.add(part);
            stack.setAmount(stack.getAmount() - take);
            remaining -= take;
            if (stack.getAmount() <= 0) {
                contents[i] = null;
            }
        }
        return remaining == 0 ? contents : null;
    }

    // falls back to the category name so a breadcrumb never renders an empty gap
    private static String groupNameOf(CategoryConfig category, String groupId) {
        if (category == null) {
            return "";
        }
        if (groupId != null) {
            for (CategoryConfig.Group group : category.groups()) {
                if (group.id().equals(groupId)) {
                    return group.name();
                }
            }
        }
        return category.displayName();
    }

    public Map<String, String> placeholders(MarketItem item, Player viewer) {
        Map<String, String> p = new HashMap<>();
        p.put("rbazaar_item", item.id());
        p.put("rbazaar_item_display", displayNameFor(item));
        boolean buyable = item.tradeMode().allows(TradeSide.BUY);
        boolean sellable = item.tradeMode().allows(TradeSide.SELL);
        String unavailable = unavailablePrice();
        // the viewer's own prices, mayor perk included, so the menu shows what a trade will charge
        Curve curve = curveFor(item, viewer);
        double mid = item.mid();
        p.put("rbazaar_buy_price", buyable ? vault.formatPrice(PricingEngine.buyPrice(curve, mid)) : unavailable);
        p.put("rbazaar_sell_price", sellable ? vault.formatPrice(PricingEngine.sellPrice(curve, mid)) : unavailable);
        p.put("rbazaar_spread_pct", String.format("%.1f", curve.spread() * 100));
        p.put("rbazaar_sell_tax_pct", String.format("%.1f", curve.sellTax() * 100));
        p.put("rbazaar_buy_cost_1", buyable ? vault.formatTotal(vault.charge(PricingEngine.buyCost(curve, mid, 1))) : unavailable);
        p.put("rbazaar_buy_cost_64", buyable ? vault.formatTotal(vault.charge(PricingEngine.buyCost(curve, mid, 64))) : unavailable);
        p.put("rbazaar_sell_value_1", sellable ? vault.formatTotal(vault.payout(PricingEngine.sellProceeds(curve, mid, 1))) : unavailable);
        p.put("rbazaar_sell_value_64", sellable ? vault.formatTotal(vault.payout(PricingEngine.sellProceeds(curve, mid, 64))) : unavailable);
        p.put("rbazaar_trade_mode", tradeModeLabel(item.tradeMode()));
        p.put("rbazaar_volume_24h", String.valueOf(item.volume().bought24h() + item.volume().sold24h()));
        p.put("rbazaar_change_24h", changePct(item));
        p.put("rbazaar_trend", trendArrow(item));
        p.put("rbazaar_change_7d", pctSince(item.mid(), item.midWeekAgo()));
        p.put("rbazaar_trend_7d", trendSince(item.mid(), item.midWeekAgo()));
        String noWeekRange = messages.get("format.no-week-range", "-");
        p.put("rbazaar_low_7d", item.weekLow() > 0 ? vault.formatPrice(item.weekLow()) : noWeekRange);
        p.put("rbazaar_high_7d", item.weekHigh() > 0 ? vault.formatPrice(item.weekHigh()) : noWeekRange);
        for (PriceGraph graph : PriceGraph.values()) {
            String bars = item.graph(graph.placeholder());
            p.put(graph.placeholder(), bars.isEmpty() ? noWeekRange : bars);
        }
        if (viewer != null) {
            int held = eco.countHeld(viewer, item.id());
            p.put("rbazaar_held_amount", String.valueOf(held));
            p.put("rbazaar_sell_value_all", sellable
                    ? vault.formatTotal(vault.payout(PricingEngine.sellProceeds(curve, mid, Math.max(1, held)))) : unavailable);
        }

        // breadcrumb placeholders for product and buy menu titles
        CategoryConfig category = market.category(item.categoryId());
        p.put("rbazaar_category_id", item.categoryId() == null ? "" : item.categoryId());
        p.put("rbazaar_category", category == null ? "" : category.displayName());
        p.put("rbazaar_group", item.groupId() == null ? "" : item.groupId());
        p.put("rbazaar_group_name", groupNameOf(category, item.groupId()));
        return p;
    }

    /** Live summary for a group icon. {@code items} may be empty, which yields zeroes. */
    public Map<String, String> groupPlaceholders(CategoryConfig cat, CategoryConfig.Group group,
                                                 List<MarketItem> items) {
        Map<String, String> p = new HashMap<>();
        p.put("rbazaar_category", cat.displayName());
        p.put("rbazaar_category_id", cat.id());   // raw id: open_menu args need this, not the display name
        p.put("rbazaar_group", group.id());
        p.put("rbazaar_group_name", group.name());
        p.put("rbazaar_group_icon", group.icon());
        p.put("rbazaar_group_size", String.valueOf(items.size()));

        if (items.isEmpty()) {
            p.put("rbazaar_group_min_buy", vault.formatPrice(0));
            p.put("rbazaar_group_max_buy", vault.formatPrice(0));
            p.put("rbazaar_group_volume_24h", "0");
            p.put("rbazaar_group_trend", messages.get("format.trend.group-empty", "&7-"));
            p.put("rbazaar_group_change_24h", messages.get("format.change.no-history", "0.0%"));
            return p;
        }

        double min = Double.MAX_VALUE;
        double max = 0;
        long volume = 0;
        double weightedNow = 0;
        double weightedThen = 0;
        for (MarketItem item : items) {
            if (item.tradeMode().allows(TradeSide.BUY)) {
                double buy = PricingEngine.buyPrice(item);
                min = Math.min(min, buy);
                max = Math.max(max, buy);
            }
            volume += item.volume().bought24h() + item.volume().sold24h();
            weightedNow += item.mid();
            weightedThen += item.midYesterday() > 0 ? item.midYesterday() : item.mid();
        }
        boolean anyBuyable = min != Double.MAX_VALUE;
        p.put("rbazaar_group_min_buy", anyBuyable ? vault.formatPrice(min) : unavailablePrice());
        p.put("rbazaar_group_max_buy", anyBuyable ? vault.formatPrice(max) : unavailablePrice());
        p.put("rbazaar_group_volume_24h", String.valueOf(volume));

        // from summed mids, so one cheap item can't swing the arrow
        double pct = weightedThen <= 0 ? 0 : (weightedNow - weightedThen) / weightedThen * 100.0;
        p.put("rbazaar_group_change_24h", changeText(pct));
        double eps = 0.1;
        p.put("rbazaar_group_trend", pct > eps ? trendUp() : pct < -eps ? trendDown()
                : messages.get("format.trend.group-flat", "&7="));
        return p;
    }

    private String tradeModeLabel(TradeMode mode) {
        return switch (mode) {
            case BOTH -> messages.get("trade-mode.both", "&aBuy and sell");
            case BUY_ONLY -> messages.get("trade-mode.buy-only", "&eBuy only");
            case SELL_ONLY -> messages.get("trade-mode.sell-only", "&eSell only");
        };
    }

    // config display: override, else the item's own name, else a prettified id
    private String displayNameFor(MarketItem item) {
        if (item.displayName() != null && !item.displayName().isBlank()) {
            return item.displayName();
        }
        ItemStack stack = eco.resolve(item.id(), 1);
        if (stack != null && stack.hasItemMeta() && stack.getItemMeta().hasDisplayName()) {
            String name = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                    .plainText().serialize(stack.getItemMeta().displayName());
            if (name != null && !name.isBlank()) {
                return name;
            }
        }
        String raw = item.id().contains(":") ? item.id().substring(item.id().indexOf(':') + 1) : item.id();
        String[] words = raw.replace('_', ' ').trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) {
                continue;
            }
            sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1)).append(' ');
        }
        return sb.toString().trim();
    }

    private String changePct(MarketItem item) {
        if (item.midYesterday() <= 0) {
            return messages.get("format.change.no-history", "0.0%");
        }
        return changeText((item.mid() - item.midYesterday()) / item.midYesterday() * 100.0);
    }

    private String pctSince(double now, double then) {
        if (then <= 0) {
            return messages.get("format.change.no-history-7d", "&7-");
        }
        return changeText((now - then) / then * 100.0);
    }

    private String changeText(double pct) {
        String percent = String.format("%.1f", pct);
        return pct >= 0
                ? messages.format("format.change.up", "&a+{percent}%", Map.of("percent", percent))
                : messages.format("format.change.down", "&c{percent}%", Map.of("percent", percent));
    }

    // no baseline yet reads as flat
    private String trendSince(double now, double then) {
        if (then <= 0) {
            return trendFlat();
        }
        double eps = then * 0.001;
        if (now - then > eps) {
            return trendUp();
        }
        if (now - then < -eps) {
            return trendDown();
        }
        return trendFlat();
    }

    private String trendArrow(MarketItem item) {
        double d = item.mid() - item.emaShort();
        double eps = item.emaShort() * 0.001;
        if (d > eps) {
            return trendUp();
        }
        if (d < -eps) {
            return trendDown();
        }
        return trendFlat();
    }

    private String trendUp() {
        return messages.get("format.trend.up", "&a▲");
    }

    private String trendDown() {
        return messages.get("format.trend.down", "&c▼");
    }

    private String trendFlat() {
        return messages.get("format.trend.flat", "&7▬");
    }
}
