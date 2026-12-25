package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.config.PluginConfig;
import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.data.OrderMove;
import com.mystipixel.royalbazaar.data.OrderStore;
import com.mystipixel.royalbazaar.hooks.EconGuardHook;
import com.mystipixel.royalbazaar.hooks.EcoHook;
import com.mystipixel.royalbazaar.hooks.VaultHook;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.OrderPricing;
import com.mystipixel.royalbazaar.market.TradeResult;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Buy and sell orders from the player's side: placing, cancelling and collecting. {@link OrderEngine} fills them.
 * Main thread, apart from the database work.
 *
 * <p>The database and a player's inventory are saved apart, so a crash can leave one ahead of the other. Every
 * hand-over between a player and an order is therefore written down first (a {@link OrderMove}), then made in one
 * tick together with its id in the {@link SavedNotes note} that is saved with the inventory, and crossed off once
 * that save is confirmed. A hand-over cut off by a crash is settled when the inventory is loaded again: with its
 * id in the note it happened, without it it did not. Coins are not saved with the inventory; for those the purse
 * is compared with what it was, and staff decide when that is not clear. A player has one hand-over at a time.
 */
public final class OrderService {

    // an economy writes its own file a moment after a change; until then the hand-over is kept on record
    private static final long COINS_SAVED_MS = 3_000;
    private static final long RETRY_MS = 10_000;
    // how long an unsaved hand-over holds up a profile switch the player asked for
    private static final long HOLD_SWITCH_MS = 10_000;
    private static final long SAVE_GIVEN_UP_MS = 30_000;
    private static final long STAFF_MAY_SETTLE_MS = 10 * 60_000;
    // more than an inventory holds of anything
    private static final int MOST_PER_COLLECT = 36 * 99;

    /** Item stacks as bytes. */
    interface StackCodec {
        StackCodec PAPER = new StackCodec() {
            @Override
            public byte[] write(ItemStack stack) {
                return stack.serializeAsBytes();
            }

            @Override
            public ItemStack read(byte[] stored) {
                return ItemStack.deserializeBytes(stored);
            }
        };

        byte[] write(ItemStack stack);

        ItemStack read(byte[] stored);
    }

    /** {@code amount} items like {@code one}. */
    private record Pile(ItemStack one, int amount) {
    }

    /** A hand-over this process has started. */
    private static final class Move {
        final String id;
        final UUID player;
        final UUID profile;
        int items;
        double coins;
        final double purse;
        // the player left or changed profile before anything moved
        boolean aborted;
        // the player left or changed profile before the save was confirmed: the note tells, once they are back
        boolean detached;
        boolean saved;
        boolean settling;
        long movedAt;
        long savingSince;
        long nextSave;

        Move(String id, UUID player, UUID profile, int items, double coins, double purse) {
            this.id = id;
            this.player = player;
            this.profile = profile;
            this.items = items;
            this.coins = coins;
            this.purse = purse;
        }

        boolean moved() {
            return movedAt > 0;
        }
    }

    /** An inventory a player was given, with the note and the purse as they were then. */
    private static final class Loaded {
        final UUID profile;
        final String note;
        final double purse;
        // the first inventory this start of the server gave them: nothing else can have used their purse since
        final boolean first;
        boolean ready;
        long retryAt;

        Loaded(UUID profile, String note, double purse, boolean first) {
            this.first = first;
            this.profile = profile;
            this.note = note;
            this.purse = purse;
        }
    }

    private record Retry(long at, Runnable work) {
    }

    private final Server server;
    private final BazaarService bazaar;
    private final MarketManager market;
    private final OrderStore orders;
    private final DbExecutor db;
    private final VaultHook vault;
    private final EcoHook eco;
    private final EconGuardHook guard;
    private final PluginConfig config;
    private final MessageManager messages;
    private final Logger logger;
    private final Profiles profiles;
    private final SavedNotes notes;
    private final SkyblockSave saver;
    private final String serverId;
    private final StackCodec codec;
    private final LongSupplier clock;
    private final String run = newId();

    private final Map<UUID, Move> byPlayer = new HashMap<>();
    private final Map<String, Move> byId = new HashMap<>();
    private final Map<UUID, Loaded> loads = new HashMap<>();
    private final Set<UUID> seen = new HashSet<>();
    private final List<Retry> retries = new ArrayList<>();
    private boolean closed;

    public OrderService(Server server, BazaarService bazaar, MarketManager market, OrderStore orders, DbExecutor db,
                        VaultHook vault, EcoHook eco, EconGuardHook guard, PluginConfig config, MessageManager messages,
                        Logger logger, Profiles profiles, SavedNotes notes, SkyblockSave saver, String serverId) {
        this(server, bazaar, market, orders, db, vault, eco, guard, config, messages, logger, profiles, notes, saver,
                serverId, StackCodec.PAPER, System::currentTimeMillis);
    }

    OrderService(Server server, BazaarService bazaar, MarketManager market, OrderStore orders, DbExecutor db,
                 VaultHook vault, EcoHook eco, EconGuardHook guard, PluginConfig config, MessageManager messages,
                 Logger logger, Profiles profiles, SavedNotes notes, SkyblockSave saver, String serverId,
                 StackCodec codec, LongSupplier clock) {
        this.server = server;
        this.bazaar = bazaar;
        this.market = market;
        this.orders = orders;
        this.db = db;
        this.vault = vault;
        this.eco = eco;
        this.guard = guard;
        this.config = config;
        this.messages = messages;
        this.logger = logger;
        this.profiles = profiles;
        this.notes = notes;
        this.saver = saver;
        this.serverId = serverId;
        this.codec = codec;
        this.clock = clock;
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(20);
    }

    // ---- what the menus ask

    /** Whether players can place orders here. */
    public boolean enabled() {
        return config.ordersEnabled() && notes.supported() && saver.canConfirm();
    }

    /** Why orders stay off although they are turned on, or null. */
    public String problem() {
        return !config.ordersEnabled() || notes.supported() && saver.canConfirm() ? null
                : "orders.enabled is on, but this RoyalSkyblock is too old for it: it can't tell after a crash what was"
                        + " in a player's inventory. Buy and sell orders stay off until RoyalSkyblock is updated.";
    }

    /**
     * The player's orders on the profile they are on. Completes on the main thread; with null, after telling the
     * player, when their profile is still loading.
     */
    public CompletableFuture<List<Order>> list(Player player) {
        UUID id = player.getUniqueId();
        UUID profile = profiles.active(id);
        if (profile == null && profiles.used()) {
            refuse(player, messages.get("orders.loading", "Your orders are still loading. Try again in a moment."));
            return CompletableFuture.completedFuture(null);
        }
        return db.submit("read orders of " + id, () -> orders.of(id, profile))
                .handleAsync((found, failure) -> {
                    if (failure != null) {
                        refuse(player, messages.get("orders.failed", "Could not read your orders. Please try again."));
                        return null;
                    }
                    return found;
                }, db.mainThread());
    }

    /**
     * Whether an order can be placed at all: what is wrong with it, or null. Checks the item, the amount and the
     * price, not what the player has.
     */
    public String problemWith(TradeSide side, String itemId, long qty, double price) {
        if (!enabled()) {
            return messages.get("orders.turned-off", "Buy and sell orders are turned off.");
        }
        MarketItem item = itemId == null ? null : market.get(itemId);
        if (item == null) {
            return messages.get("trade.reasons.unknown-item", "Unknown item.");
        }
        TradeResult closedSide = bazaar.tradeModeRefusal(itemId, side);
        if (closedSide != null) {
            return closedSide.message();
        }
        if (qty <= 0) {
            return messages.get("trade.reasons.invalid-amount", "Invalid amount.");
        }
        if (qty > config.maxOrderAmount()) {
            return messages.format("orders.too-many", "One order can be for at most {max} items.",
                    Map.of("max", String.format("%,d", config.maxOrderAmount())));
        }
        if (!Double.isFinite(price) || price <= 0) {
            return messages.get("orders.invalid-price", "The price must be a positive number.");
        }
        double worst = side == TradeSide.BUY ? OrderPricing.nextBuy(item.curve(), item.floor())
                : OrderPricing.nextSell(item.curve(), item.ceiling());
        if (side == TradeSide.BUY && price < worst) {
            return messages.format("orders.price-too-low", "This item never gets cheaper than ${price} each.",
                    Map.of("price", unitPrice(up(worst))));
        }
        double most = OrderPricing.nextBuy(item.curve(), item.ceiling());
        if (side == TradeSide.BUY && price > most * (1 + 1e-9) && price > up(most)) {
            return messages.format("orders.price-above-any", "This item never costs more than ${price} each.",
                    Map.of("price", unitPrice(up(most))));
        }
        if (side == TradeSide.SELL && price > worst) {
            return messages.format("orders.price-too-high", "This item never sells for more than ${price} each.",
                    Map.of("price", unitPrice(down(worst))));
        }
        return null;
    }

    /** A typed price as orders keep it: four decimals. */
    public static double roundPrice(double typed) {
        return Double.isFinite(typed) && Math.abs(typed) < 1e15
                ? BigDecimal.valueOf(typed).setScale(4, RoundingMode.HALF_UP).doubleValue() : Double.NaN;
    }

    /** A typed number, with a comma as decimal point or between thousands: 3.5, 3,5 and 10,000. NaN if it is none. */
    public static double typed(String text) {
        String number = text.trim();
        if (number.indexOf(',') >= 0) {
            boolean thousands = number.matches("[+-]?\\d{1,3}(,\\d{3})+(\\.\\d*)?");
            boolean comma = number.matches("[+-]?(\\d*|\\d{1,3}(\\.\\d{3})+),\\d+");
            if (!thousands && !comma) {
                return Double.NaN;
            }
            number = thousands ? number.replace(",", "") : number.replace(".", "").replace(',', '.');
        }
        try {
            return Double.parseDouble(number);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static double up(double price) {
        return BigDecimal.valueOf(price).setScale(price < 1 ? 4 : 2, RoundingMode.CEILING).doubleValue();
    }

    private static double down(double price) {
        return BigDecimal.valueOf(price).setScale(price < 1 ? 4 : 2, RoundingMode.FLOOR).doubleValue();
    }

    /** A price for one item: two decimals, or up to four when it has them. */
    public static String unitPrice(double price) {
        String two = String.format("%,.2f", price);
        String four = String.format("%,.4f", price);
        return four.endsWith("00") ? two : four.endsWith("0") ? four.substring(0, four.length() - 1) : four;
    }

    /** The price at which an order would fill its first unit right now, rounded so that typing it is enough. */
    public String currentPrice(MarketItem item, TradeSide side) {
        return unitPrice(side == TradeSide.BUY ? up(OrderPricing.nextBuy(item.curve(), item.mid()))
                : down(OrderPricing.nextSell(item.curve(), item.mid())));
    }

    /** Placeholders for an order that is about to be placed. */
    public Map<String, String> draftPlaceholders(MarketItem item, TradeSide side, long qty, double price, Player viewer) {
        Map<String, String> p = bazaar.placeholders(item, viewer);
        int wanted = (int) Math.min(qty, Integer.MAX_VALUE);
        int now = item.frozen() ? 0 : side == TradeSide.BUY ? OrderPricing.buyable(item.curve(), item.mid(), price, wanted)
                : OrderPricing.sellable(item.curve(), item.mid(), price, wanted);
        p.put("rbazaar_order_side", sideName(side));
        p.put("rbazaar_order_amount", String.format("%,d", qty));
        p.put("rbazaar_order_price", unitPrice(price));
        p.put("rbazaar_order_current_price", currentPrice(item, side));
        p.put("rbazaar_order_total", bazaar.formatTotal(side == TradeSide.BUY ? vault.charge(price * qty) : vault.payout(price * qty)));
        p.put("rbazaar_order_fills_now", String.format("%,d", now));
        Duration lifetime = config.orderLifetime();
        p.put("rbazaar_order_ends", lifetime == null ? never() : duration(lifetime.toMillis()));
        return p;
    }

    /** Placeholders for one of a player's orders. */
    public Map<String, String> placeholders(Order order) {
        Map<String, String> p = new HashMap<>();
        MarketItem item = market.get(order.itemId());
        p.put("rbazaar_item", order.itemId());
        p.put("rbazaar_item_display", bazaar.displayName(order.itemId()));
        p.put("rbazaar_order_id", String.valueOf(order.id()));
        p.put("rbazaar_order_side", sideName(order.side()));
        p.put("rbazaar_order_amount", String.format("%,d", order.qty()));
        p.put("rbazaar_order_filled", String.format("%,d", order.filled()));
        p.put("rbazaar_order_filled_pct", String.valueOf((int) (100L * order.filled() / order.qty())));
        p.put("rbazaar_order_price", unitPrice(order.price()));
        p.put("rbazaar_order_current_price", item == null || !item.tradeMode().allows(order.side())
                ? bazaar.unavailablePrice() : currentPrice(item, order.side()));
        p.put("rbazaar_order_status", status(order, item));
        p.put("rbazaar_order_items_ready", String.format("%,d", order.items()));
        p.put("rbazaar_order_coins_ready", bazaar.formatTotal(vault.payout(order.coinsReady())));
        p.put("rbazaar_order_ends", order.expires() == 0 || order.status().ended() ? never()
                : duration(Math.max(0, order.expires() - clock.getAsLong())));
        return p;
    }

    private String status(Order order, MarketItem item) {
        if (order.checking()) {
            return messages.get("orders.status.checking", "&cBeing checked by staff");
        }
        return switch (order.status()) {
            case PLACING -> messages.get("orders.status.placing", "&7Being placed");
            case FILLED -> messages.get("orders.status.filled", "&aFilled");
            case CANCELLED -> messages.get("orders.status.cancelled", "&eCancelled");
            case EXPIRED -> messages.get("orders.status.expired", "&eEnded, time is up");
            case OPEN -> !config.ordersEnabled() || item == null || item.frozen() || !item.tradeMode().allows(order.side())
                    ? messages.get("orders.status.paused", "&cPaused") : messages.get("orders.status.open", "&eWaiting for the price");
        };
    }

    private String sideName(TradeSide side) {
        return side == TradeSide.BUY ? messages.get("orders.buy", "&aBuy order") : messages.get("orders.sell", "&eSell order");
    }

    private String never() {
        return messages.get("orders.never", "never");
    }

    private String duration(long millis) {
        long minutes = Math.max(1, millis / 60_000);
        if (minutes < 60) {
            return messages.format("orders.minutes", "{n}m", Map.of("n", String.valueOf(minutes)));
        }
        return minutes < 48 * 60 ? messages.format("orders.hours", "{n}h", Map.of("n", String.valueOf(minutes / 60)))
                : messages.format("orders.days", "{n}d", Map.of("n", String.valueOf(minutes / (24 * 60))));
    }

    // ---- placing

    /**
     * Places an order and takes its coins or items. Tells the player how it went. Completes on the main thread with
     * whether the order stands.
     */
    public CompletableFuture<Boolean> place(Player player, TradeSide side, String itemId, long qty, double typedPrice) {
        double price = roundPrice(typedPrice);
        String wrong = problemWith(side, itemId, qty, price);
        if (wrong != null) {
            return refused(player, wrong);
        }
        MarketItem item = market.get(itemId);
        if (item.frozen()) {
            return refused(player, messages.get("trade.reasons.frozen", "This item is temporarily frozen."));
        }
        if (!bazaar.mayTrade(player, side, itemId)) {
            return CompletableFuture.completedFuture(false);
        }
        Loaded loaded = start(player);
        if (loaded == null) {
            return CompletableFuture.completedFuture(false);
        }
        try {
            return place(player, loaded, item, side, (int) qty, price);
        } catch (RuntimeException e) {
            bazaar.exit(player.getUniqueId());
            throw e;
        }
    }

    private CompletableFuture<Boolean> place(Player player, Loaded loaded, MarketItem item, TradeSide side, int amount,
                                             double price) {
        String itemId = item.id();
        UUID owner = player.getUniqueId();
        double worth = price * amount;
        double held = side == TradeSide.BUY ? vault.charge(worth) : 0;
        String reason = null;
        List<ItemStack> planned = List.of();
        if (!guard.allow(player, side, itemId, amount, side == TradeSide.BUY ? held : vault.payout(worth))) {
            reason = messages.get("trade.reasons.blocked", "Trade blocked.");
        } else if (side == TradeSide.BUY && !vault.has(player, held)) {
            reason = messages.get("trade.reasons.not-enough-money", "Not enough money.");
        } else if (side == TradeSide.SELL && vault.payout(worth) <= 0) {
            reason = messages.get("trade.reasons.worth-nothing", "That is worth less than one coin. Sell more at once.");
        } else if (side == TradeSide.SELL) {
            planned = new ArrayList<>();
            if (bazaar.reserveItems(player.getInventory().getStorageContents(), itemId, amount, 0, planned) == null) {
                reason = messages.get("orders.not-enough-items", "You don't have that many.");
            }
        }
        if (reason != null) {
            bazaar.exit(owner);
            return refused(player, reason);
        }
        List<OrderStore.Lot> lots = lots(planned);
        List<ItemStack> taking = planned;
        Duration lifetime = config.orderLifetime();
        OrderStore.NewOrder order = new OrderStore.NewOrder(owner, loaded.profile, itemId, side, price, amount, held,
                lifetime == null ? 0 : clock.getAsLong() + lifetime.toMillis());
        Move move = begin(owner, loaded.profile, side == TradeSide.SELL ? amount : 0, held, vault.balance(player));
        int max = config.maxOpenOrders();
        OrderStore.NewMove stored = stored(move);
        return db.submit("place an order of " + owner, () -> orders.place(order, lots, stored, max))
                .handleAsync((id, failure) -> {
                    if (failure != null) {
                        return undo(move, player, messages.get("trade.reasons.generic", "Trade failed."));
                    }
                    if (id < 0) {
                        end(move);
                        bazaar.exit(owner);
                        refuse(player, messages.format("orders.too-many-open", "You can have at most {max} orders at once."
                                + " Collect or cancel one first.", Map.of("max", String.valueOf(max))));
                        return false;
                    }
                    return step(move, player, () -> placed(player, move, side, itemId, amount, price, taking));
                }, db.mainThread());
    }

    // the order is stored: now its coins or items leave the player
    private boolean placed(Player player, Move move, TradeSide side, String itemId, int amount, double price,
                           List<ItemStack> planned) {
        Player now = present(move);
        if (now == null) {
            return undo(move, player, messages.get("orders.interrupted", "That was interrupted. Please try again."));
        }
        if (!mark(move)) {
            return undo(move, player, messages.get("orders.loading", "Your orders are still loading. Try again in a moment."));
        }
        if (side == TradeSide.BUY) {
            if (purseChanged(now, move)) {
                return undo(move, player, messages.get("orders.interrupted", "That was interrupted. Please try again."));
            }
            boolean paid;
            try {
                paid = vault.withdraw(now, move.coins);
            } catch (RuntimeException | LinkageError unclear) {
                return leaveToStaff(move, now, unclear);
            }
            if (!paid) {
                return undo(move, player, messages.get("trade.reasons.payment-failed", "Payment failed."));
            }
            guard.observeOrder(now, "order", itemId, move.coins, false);
        } else {
            List<ItemStack> taken = new ArrayList<>();
            ItemStack[] rest = bazaar.reserveItems(now.getInventory().getStorageContents(), itemId, amount, 0, taken);
            if (rest == null || !same(planned, taken)) {
                return undo(move, player, messages.get("trade.reasons.inventory-changed",
                        "Your inventory changed. Please try again."));
            }
            now.getInventory().setStorageContents(rest);
        }
        moved(move);
        Map<String, String> values = Map.of("amount", String.format("%,d", amount), "item", bazaar.displayName(itemId),
                "price", unitPrice(price));
        if (side == TradeSide.BUY) {
            messages.send(now, "orders.placed-buy", "&aOrder placed: buy &f{amount} {item} &aat &e${price} &aeach or less.", values);
        } else {
            messages.send(now, "orders.placed-sell", "&aOrder placed: sell &f{amount} {item} &aat &e${price} &aeach or more.", values);
        }
        return true;
    }

    private List<OrderStore.Lot> lots(List<ItemStack> stacks) {
        List<Pile> piles = new ArrayList<>();
        for (ItemStack stack : stacks) {
            Pile last = piles.isEmpty() ? null : piles.getLast();
            if (last != null && last.one().isSimilar(stack)) {
                piles.set(piles.size() - 1, new Pile(last.one(), last.amount() + stack.getAmount()));
            } else {
                ItemStack one = stack.clone();
                one.setAmount(1);
                piles.add(new Pile(one, stack.getAmount()));
            }
        }
        return piles.stream().map(pile -> new OrderStore.Lot(codec.write(pile.one()), pile.amount())).toList();
    }

    private static boolean same(List<ItemStack> planned, List<ItemStack> taken) {
        if (planned.size() != taken.size()) {
            return false;
        }
        for (int i = 0; i < planned.size(); i++) {
            if (planned.get(i).getAmount() != taken.get(i).getAmount() || !planned.get(i).isSimilar(taken.get(i))) {
                return false;
            }
        }
        return true;
    }

    // ---- cancelling and collecting

    /** Ends an order and hands over what is in it. Completes on the main thread once both are done. */
    public CompletableFuture<Boolean> cancel(Player player, long orderId) {
        Loaded loaded = start(player);
        if (loaded == null) {
            return CompletableFuture.completedFuture(false);
        }
        UUID owner = player.getUniqueId();
        return db.submit("cancel order " + orderId, () -> orders.cancel(orderId, owner, loaded.profile))
                .handleAsync((order, failure) -> {
                    bazaar.exit(owner);
                    if (order == null) {
                        refuse(player, messages.get("orders.cannot-cancel", "That order can't be cancelled any more."));
                        return CompletableFuture.completedFuture(false);
                    }
                    messages.send(player, "orders.cancelled", "&eOrder cancelled: &f{amount} {item}",
                            Map.of("amount", String.format("%,d", order.qty()), "item", bazaar.displayName(order.itemId())));
                    return present(owner, loaded.profile) == null ? CompletableFuture.completedFuture(true)
                            : collect(player, orderId);
                }, db.mainThread()).thenCompose(done -> done);
    }

    private record Contents(Order order, List<OrderStore.Lot> lots) {
    }

    /**
     * Hands over what an order holds for the player: the coins, and as many items as fit; the rest stays in the
     * order. Completes on the main thread with whether anything was handed over.
     */
    public CompletableFuture<Boolean> collect(Player player, long orderId) {
        Loaded loaded = start(player);
        if (loaded == null) {
            return CompletableFuture.completedFuture(false);
        }
        UUID owner = player.getUniqueId();
        return db.submit("read order " + orderId, () -> {
            Order order = orders.order(orderId);
            boolean unsold = order != null && order.side() == TradeSide.SELL && order.items() > 0;
            return new Contents(order, unsold ? orders.lots(orderId, order.filled() + order.returned(), MOST_PER_COLLECT)
                    : List.of());
        }).handleAsync((contents, failure) -> {
            CompletableFuture<Boolean> done = null;
            try {
                if (failure != null) {
                    refuse(player, messages.get("orders.failed", "Could not read your orders. Please try again."));
                } else {
                    done = collect(player, loaded, contents);
                }
            } finally {
                if (done == null) {
                    bazaar.exit(owner);
                }
            }
            return done == null ? CompletableFuture.completedFuture(false) : done;
        }, db.mainThread()).thenCompose(done -> done);
    }

    // null when nothing was started
    private CompletableFuture<Boolean> collect(Player player, Loaded loaded, Contents contents) {
        UUID owner = player.getUniqueId();
        Order order = contents.order();
        Player now = present(owner, loaded.profile);
        if (now == null) {
            return null;
        }
        if (order == null || !order.player().equals(owner) || !Objects.equals(order.profile(), loaded.profile)) {
            refuse(now, messages.get("orders.gone", "That order is no longer there."));
            return null;
        }
        if (order.moving()) {
            refuse(now, order.checking() ? messages.get("orders.checking", "Staff have to check this order first. Please ask them.")
                    : messages.get("trade.reasons.busy", "Your last trade is still going through."));
            return null;
        }
        List<Pile> piles = piles(order, contents.lots());
        int items = add(copy(now.getInventory().getStorageContents()), piles, Integer.MAX_VALUE);
        double coins = vault.payout(order.coinsReady());
        if (items == 0 && coins <= 0) {
            if (order.items() == 0) {
                refuse(now, messages.get("orders.nothing", "There is nothing to collect yet."));
                double coin = vault.smallestCoin();
                write("remove order " + order.id(), () -> orders.removeIfEmpty(order.id(), coin), done -> { });
            } else {
                refuse(now, piles.isEmpty() ? messages.get("trade.reasons.unavailable", "This item is currently unavailable.")
                        : messages.get("trade.reasons.not-enough-space", "Not enough inventory space."));
            }
            return null;
        }
        Move move = begin(owner, loaded.profile, items, Math.max(0, coins), vault.balance(now));
        OrderStore.NewMove stored = stored(move);
        return db.submit("collect order " + order.id(), () -> orders.collect(order.id(), owner, loaded.profile, stored))
                .handleAsync((taken, failure) -> {
                    if (failure != null) {
                        return undo(move, player, messages.get("trade.reasons.generic", "Trade failed."));
                    }
                    if (taken == null) {
                        end(move);
                        bazaar.exit(owner);
                        refuse(player, messages.get("orders.interrupted", "That was interrupted. Please try again."));
                        return false;
                    }
                    return step(move, player, () -> collected(player, move, taken, piles));
                }, db.mainThread());
    }

    // the order no longer has them: now they go to the player
    private boolean collected(Player player, Move move, Order order, List<Pile> piles) {
        Player now = present(move);
        if (now == null) {
            return undo(move, player, messages.get("orders.interrupted", "That was interrupted. Please try again."));
        }
        ItemStack[] inventory = copy(now.getInventory().getStorageContents());
        if (add(inventory, piles, move.items) < move.items) {
            return undo(move, player, messages.get("trade.reasons.not-enough-space", "Not enough inventory space."));
        }
        if (!mark(move)) {
            return undo(move, player, messages.get("orders.loading", "Your orders are still loading. Try again in a moment."));
        }
        int items = move.items;
        double coins = move.coins;
        if (coins > 0) {
            if (purseChanged(now, move)) {
                return undo(move, player, messages.get("orders.interrupted", "That was interrupted. Please try again."));
            }
            boolean paid;
            try {
                paid = vault.deposit(now, coins);
            } catch (RuntimeException | LinkageError unclear) {
                return leaveToStaff(move, now, unclear);
            }
            if (!paid) {
                return undo(move, player, messages.get("trade.reasons.payment-failed", "Payment failed."));
            }
        }
        if (items > 0) {
            now.getInventory().setStorageContents(inventory);
        }
        moved(move);
        report(now, order, items, coins);
        Map<String, String> values = Map.of("items", String.format("%,d", items), "item", bazaar.displayName(order.itemId()),
                "coins", bazaar.formatTotal(coins));
        if (coins <= 0) {
            messages.send(now, "orders.collected-items", "&aCollected &f{items} {item}&a.", values);
        } else if (items == 0) {
            messages.send(now, "orders.collected-coins", "&aCollected &e${coins}&a.", values);
        } else {
            messages.send(now, "orders.collected-both", "&aCollected &f{items} {item} &aand &e${coins}&a.", values);
        }
        if (order.items() > items) {
            messages.send(now, "orders.more-waiting", "&e{items} more are waiting in the order. Make room and collect again.",
                    Map.of("items", String.format("%,d", order.items() - items)));
        }
        return true;
    }

    // other plugins hear of a trade when the player gets what they traded for: they may not have been online before
    private void report(Player player, Order before, int items, double coins) {
        boolean buy = before.side() == TradeSide.BUY;
        if (coins > 0) {
            guard.observeOrder(player, buy ? "order-refund" : "order-sale", before.itemId(), coins, true);
        }
        if (buy && items > 0) {
            bazaar.tell(player, TradeSide.BUY, before.itemId(), items, before.traded() / before.filled() * items);
        } else if (!buy && coins > 0 && before.filled() > before.reported()) {
            bazaar.tell(player, TradeSide.SELL, before.itemId(), before.filled() - before.reported(), coins);
        }
    }

    private List<Pile> piles(Order order, List<OrderStore.Lot> lots) {
        if (order.items() == 0) {
            return List.of();
        }
        if (order.side() == TradeSide.BUY) {
            ItemStack one = eco.create(order.itemId(), 1);
            return one == null ? List.of() : List.of(new Pile(one, order.items()));
        }
        List<Pile> out = new ArrayList<>();
        for (OrderStore.Lot lot : lots) {
            out.add(new Pile(codec.read(lot.stack()), lot.amount()));
        }
        return out;
    }

    private static ItemStack[] copy(ItemStack[] contents) {
        return Arrays.stream(contents).map(stack -> stack == null ? null : stack.clone()).toArray(ItemStack[]::new);
    }

    // puts up to most items into the slots, in the order of the piles, and stops at the first that doesn't fit whole:
    // what is handed over must be the first units of the order. Returns how many went in.
    private static int add(ItemStack[] slots, List<Pile> piles, int most) {
        int added = 0;
        for (Pile pile : piles) {
            int wanted = Math.min(pile.amount(), most - added);
            int left = wanted;
            int max = pile.one().getMaxStackSize();
            for (int i = 0; i < slots.length && left > 0; i++) {
                if (slots[i] != null && !slots[i].isEmpty() && pile.one().isSimilar(slots[i]) && slots[i].getAmount() < max) {
                    int more = Math.min(left, max - slots[i].getAmount());
                    slots[i].setAmount(slots[i].getAmount() + more);
                    left -= more;
                }
            }
            for (int i = 0; i < slots.length && left > 0; i++) {
                if (slots[i] == null || slots[i].isEmpty()) {
                    slots[i] = pile.one().clone();
                    slots[i].setAmount(Math.min(left, max));
                    left -= slots[i].getAmount();
                }
            }
            added += wanted - left;
            if (left > 0 || added >= most) {
                break;
            }
        }
        return added;
    }

    // ---- one hand-over

    // null, after telling the player why, when they can't start anything now; otherwise holds their trade slot
    private Loaded start(Player player) {
        UUID id = player.getUniqueId();
        Loaded loaded = loads.get(id);
        String reason = null;
        if (closed) {
            reason = messages.get("trade.reasons.closed", "The bazaar is closing. Please try again shortly.");
        } else if (loaded == null || !loaded.ready || !Objects.equals(loaded.profile, profiles.active(id))) {
            reason = messages.get("orders.loading", "Your orders are still loading. Try again in a moment.");
        } else if (player.isDead()) {
            reason = messages.get("orders.interrupted", "That was interrupted. Please try again.");
        } else if (byPlayer.containsKey(id)) {
            reason = messages.get("orders.saving", "Your last order is still being saved. Try again in a few seconds.");
        } else if (!bazaar.enter(id)) {
            reason = messages.get("trade.reasons.busy", "Your last trade is still going through.");
        }
        if (reason != null) {
            refuse(player, reason);
            return null;
        }
        return loaded;
    }

    private Move begin(UUID player, UUID profile, int items, double coins, double purse) {
        Move move = new Move(newId(), player, profile, items, coins, purse);
        byPlayer.put(player, move);
        byId.put(move.id, move);
        return move;
    }

    private OrderStore.NewMove stored(Move move) {
        return new OrderStore.NewMove(move.id, serverId, run, move.items, move.coins, move.purse);
    }

    private void end(Move move) {
        byPlayer.remove(move.player, move);
        byId.remove(move.id, move);
    }

    // the player, if the inventory they hold is still the one the hand-over started with
    private Player present(Move move) {
        Player now = closed || move.aborted ? null : present(move.player, move.profile);
        // what is put into the inventory of someone who just died is gone when they respawn
        return now == null || now.isDead() ? null : now;
    }

    private Player present(UUID player, UUID profile) {
        Player now = server.getPlayer(player);
        return now != null && Objects.equals(profile, profiles.active(player)) ? now : null;
    }

    private boolean purseChanged(Player player, Move move) {
        return !(Math.abs(vault.balance(player) - move.purse) < vault.smallestCoin() / 2);
    }

    // another plugin (an economy, an item plugin) can fail in the middle of a hand-over
    private boolean step(Move move, Player player, BooleanSupplier work) {
        try {
            return work.getAsBoolean();
        } catch (RuntimeException | LinkageError e) {
            if (!move.moved()) {
                return leaveToStaff(move, player, e);
            }
            logger.log(Level.WARNING, "Something failed after a hand-over of a bazaar order of " + player.getName()
                    + " went through", e);
            return true;
        }
    }

    private void moved(Move move) {
        move.movedAt = clock.getAsLong();
        bazaar.exit(move.player);
        save(move);
    }

    // nothing has moved: take the hand-over back out of the database
    private boolean undo(Move move, Player player, String reason) {
        unmark(move);
        bazaar.exit(move.player);
        refuse(player, reason);
        write("undo hand-over " + move.id, settling(move.id, false, false), done -> end(move));
        return false;
    }

    // the economy failed and not even the purse tells whether the coins moved; no items have moved yet
    private boolean leaveToStaff(Move move, Player player, Throwable failure) {
        logger.log(Level.SEVERE, "The economy failed on " + move.coins + " coins of a bazaar order for "
                + player.getName() + " (" + move.player + ") and it is not clear whether they moved. Check their purse, then use "
                + settleCommand(move.id) + ".", failure);
        unmark(move);
        bazaar.exit(move.player);
        refuse(player, messages.get("orders.checking", "Staff have to check this order first. Please ask them."));
        double coin = vault.smallestCoin();
        write("hold hand-over " + move.id, () -> {
            orders.settle(move.id, false, null, coin);
            orders.hold(move.id);
            return null;
        }, done -> end(move));
        return false;
    }

    private static String settleCommand(String moveId) {
        return "/bazaar admin order-settle " + moveId + " done, or undo if they did not";
    }

    // reads the economy's smallest coin here, on the main thread
    private Callable<Boolean> settling(String moveId, Boolean items, Boolean coins) {
        double coin = vault.smallestCoin();
        return () -> orders.settle(moveId, items, coins, coin);
    }

    private void save(Move move) {
        long now = clock.getAsLong();
        move.savingSince = now;
        saver.saveNowAsync(move.player).whenComplete((saved, failure) -> {
            move.savingSince = 0;
            move.nextSave = clock.getAsLong() + RETRY_MS / 2;
            if (failure == null && Boolean.TRUE.equals(saved) && !move.detached) {
                move.saved = true;
                settle(move);
            }
        });
    }

    // crosses off what is certain by now
    private void settle(Move move) {
        if (move.settling || !move.moved()) {
            return;
        }
        boolean items = move.items == 0 || move.saved;
        boolean coins = move.coins == 0 || clock.getAsLong() - move.movedAt >= COINS_SAVED_MS;
        if (!coins || !items && !(move.detached && move.coins > 0)) {
            return;
        }
        move.settling = true;
        write("settle hand-over " + move.id, settling(move.id, items ? true : null, true), done -> {
            move.settling = false;
            move.coins = 0;
            if (items) {
                end(move);
                unmark(move);
            } else {
                byPlayer.remove(move.player, move);
            }
        });
    }

    /** Whether something the player just handed over is not saved yet, so a change of profile should wait a moment. */
    public boolean holds(UUID player) {
        Move move = byPlayer.get(player);
        return move != null && move.moved() && move.items > 0 && !move.saved
                && clock.getAsLong() - move.movedAt < HOLD_SWITCH_MS;
    }

    /** Every second. */
    public void tick() {
        long now = clock.getAsLong();
        List<Retry> due = retries.stream().filter(retry -> retry.at() <= now).toList();
        retries.removeAll(due);
        due.forEach(retry -> retry.work().run());
        for (Move move : List.copyOf(byId.values())) {
            boolean saving = move.savingSince > 0 && now - move.savingSince < SAVE_GIVEN_UP_MS;
            if (move.moved() && move.items > 0 && !move.saved && !move.detached && !saving && now >= move.nextSave) {
                save(move);
            }
            settle(move);
        }
        for (Map.Entry<UUID, Loaded> entry : List.copyOf(loads.entrySet())) {
            Loaded loaded = entry.getValue();
            if (loaded.retryAt > 0 && loaded.retryAt <= now) {
                loaded.retryAt = 0;
                settleEarlier(entry.getKey(), loaded);
            }
        }
    }

    // ---- notes

    private static Set<String> ids(String note) {
        Set<String> ids = new LinkedHashSet<>();
        for (String id : note.split(",")) {
            if (!id.isBlank()) {
                ids.add(id.trim());
            }
        }
        return ids;
    }

    private boolean mark(Move move) {
        String note = notes.read(move.player);
        if (note == null) {
            return false;
        }
        Set<String> ids = ids(note);
        ids.add(move.id);
        return notes.write(move.player, String.join(",", ids));
    }

    private void unmark(Move move) {
        String note = present(move.player, move.profile) == null ? null : notes.read(move.player);
        if (note != null) {
            Set<String> ids = ids(note);
            if (ids.remove(move.id)) {
                notes.write(move.player, String.join(",", ids));
            }
        }
    }

    // ---- an inventory is loaded

    /**
     * The player has an inventory: they joined, or changed profile. Settles the hand-overs an earlier start of the
     * server, or another server, left open on it. Call before anything else can change their purse.
     */
    public void loaded(Player player) {
        load(player, false);
    }

    /** For players who are online when the plugin starts: their inventory is not saved yet, so that comes first. */
    public void resumed(Player player) {
        load(player, true);
    }

    private void load(Player player, boolean saveFirst) {
        if (closed) {
            return;
        }
        UUID id = player.getUniqueId();
        Move open = byPlayer.get(id);
        if (open != null && !open.moved()) {
            open.aborted = true;
        } else if (open != null && open.items > 0 && !open.saved) {
            open.detached = true;
            if (open.coins == 0) {
                byPlayer.remove(id);
            }
        }
        UUID profile = profiles.active(id);
        String note = profile == null && profiles.used() || !notes.supported() ? null : notes.read(id);
        if (note == null) {
            loads.remove(id);
            return;
        }
        Loaded loaded = new Loaded(profile, note, vault.balance(player), seen.add(id) && !saveFirst);
        loads.put(id, loaded);
        if (!saveFirst || note.isBlank()) {
            settleEarlier(id, loaded);
            return;
        }
        saveThenSettle(id, loaded);
    }

    private void saveThenSettle(UUID player, Loaded loaded) {
        if (closed || loads.get(player) != loaded) {
            return;
        }
        saver.saveNowAsync(player).whenComplete((saved, failure) -> {
            if (Boolean.TRUE.equals(saved)) {
                settleEarlier(player, loaded);
            } else {
                retries.add(new Retry(clock.getAsLong() + RETRY_MS, () -> saveThenSettle(player, loaded)));
            }
        });
    }

    /** The player left. */
    public void left(UUID player) {
        loads.remove(player);
    }

    private void settleEarlier(UUID player, Loaded loaded) {
        db.submit("read open hand-overs of " + player, () -> orders.moves(player, loaded.profile))
                .whenCompleteAsync((open, failure) -> {
                    if (loads.get(player) != loaded) {
                        return;
                    }
                    if (failure != null) {
                        loaded.retryAt = clock.getAsLong() + RETRY_MS;
                        return;
                    }
                    settleEarlier(player, loaded, open);
                }, db.mainThread());
    }

    private void settleEarlier(UUID player, Loaded loaded, List<OrderMove> open) {
        Set<String> has = ids(loaded.note);
        Set<String> stay = new LinkedHashSet<>();
        List<CompletableFuture<Void>> settled = new ArrayList<>();
        for (OrderMove row : open) {
            stay.add(row.id());
            Move mine = byId.get(row.id());
            if (row.held() || mine != null && !mine.detached || mine == null && row.run().equals(run)) {
                continue;       // staff decide, or this process is still at it
            }
            boolean here = row.server().equals(serverId);
            Boolean items = row.items() > 0 && (here || profiles.used()) ? Boolean.valueOf(has.contains(row.id())) : null;
            // coins of this start of the server went through; settle() crosses them off once the economy has saved them
            Boolean coins = row.coins() <= 0 || mine != null || !here ? null : coinsMoved(row, loaded, has);
            boolean unclear = row.coins() > 0 && mine == null && here && coins == null;
            if (unclear) {
                logger.severe("A crash cut off a hand-over of a bazaar order of " + player + ": " + row.coins() + " coins "
                        + (row.place() ? "into" : "out of") + " order " + row.orderId() + ". Their purse was " + row.purse()
                        + " before it and is " + loaded.purse + " now, so it is not clear whether the coins moved. Check it, then use "
                        + settleCommand(row.id()) + ".");
                Player now = server.getPlayer(player);
                if (now != null) {
                    refuse(now, messages.get("orders.checking", "Staff have to check this order first. Please ask them."));
                }
            }
            if (items == null && coins == null && !unclear) {
                continue;       // its own server knows
            }
            boolean whole = (row.items() == 0 || items != null) && (row.coins() <= 0 || coins != null);
            double coin = vault.smallestCoin();
            CompletableFuture<Void> done = new CompletableFuture<>();
            settled.add(done);
            write("settle earlier hand-over " + row.id(), () -> {
                if (items != null || coins != null) {
                    orders.settle(row.id(), items, coins, coin);
                }
                if (unclear) {
                    orders.hold(row.id());
                }
                return null;
            }, ignored -> {
                if (whole) {
                    stay.remove(row.id());
                }
                if (mine != null) {
                    mine.items = 0;
                    mine.detached = false;
                    if (mine.coins == 0) {
                        end(mine);
                    }
                }
                done.complete(null);
            });
        }
        CompletableFuture.allOf(settled.toArray(CompletableFuture[]::new)).thenRun(() -> {
            if (loads.get(player) != loaded) {
                return;
            }
            if (has.retainAll(stay) && present(player, loaded.profile) != null) {
                notes.write(player, String.join(",", has));
            }
            loaded.ready = true;
        });
    }

    // Null when the purse doesn't tell. It only tells before the player could use it again. The same purse as before
    // proves nothing once the note was saved: they may have spent the coins, or received as many, right after.
    private Boolean coinsMoved(OrderMove row, Loaded loaded, Set<String> note) {
        if (row.tradedSince() || !loaded.first) {
            return null;
        }
        double close = vault.smallestCoin() / 2;
        double after = row.place() ? row.purse() - row.coins() : row.purse() + row.coins();
        if (Math.abs(loaded.purse - after) < close) {
            return Boolean.TRUE;
        }
        return Math.abs(loaded.purse - row.purse()) < close && !note.contains(row.id()) ? Boolean.FALSE : null;
    }

    // ---- profiles

    /** A former coop member's things went to another profile, or to another member: their orders go along. */
    public void moved(UUID from, UUID fromProfile, UUID to, UUID toProfile) {
        for (Move move : List.copyOf(byId.values())) {
            if (!move.player.equals(from) || !fromProfile.equals(move.profile)) {
                continue;
            }
            if (!move.moved()) {
                move.aborted = true;
            } else if (!move.settling) {
                // it happened, and the inventory it is in has just been handed on whole
                end(move);
                write("settle hand-over " + move.id, settling(move.id, true, true), done -> { });
            }
        }
        await(write("move orders of " + from, () -> orders.transfer(from, fromProfile, to, toProfile), open -> {
            for (String id : open) {
                if (!byId.containsKey(id)) {
                    logger.severe("A crash cut off a hand-over of a bazaar order of " + from + ", and their profile " + fromProfile
                            + " is gone, so it can't be told whether it happened. The order now belongs to " + to
                            + ". Compare with what they have, then use " + settleCommand(id) + ".");
                }
            }
        }));
    }

    /** What a player had on a profile is gone for good: they deleted it, or nobody claimed it after they left. */
    public void deleted(UUID profile, UUID member) {
        await(write("delete orders of " + member, () -> orders.deleteMember(profile, member), deleted -> { }));
    }

    // RoyalSkyblock forgets about the change right after its event, so give the database a moment to have it first
    private void await(CompletableFuture<?> work) {
        if (!config.ordersEnabled()) {
            return;
        }
        try {
            work.get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException goesOn) {
            // it is tried again until it is done
        }
    }

    // ---- telling players

    /** Tells online players about their orders that ended. {@code reader} is the database thread to look on. */
    public void announce(DbExecutor reader) {
        if (closed || loads.isEmpty()) {
            return;
        }
        reader.submit("look for ended orders", orders::untold).thenAcceptAsync(ended -> {
            for (Order order : ended) {
                Loaded loaded = loads.get(order.player());
                if (loaded == null || !Objects.equals(loaded.profile, order.profile())) {
                    continue;
                }
                reader.submit("mark order " + order.id(), () -> orders.tell(order.id())).thenAcceptAsync(first -> {
                    Player player = server.getPlayer(order.player());
                    if (first && player != null) {
                        announce(player, order);
                    }
                }, db.mainThread());
            }
        }, db.mainThread());
    }

    private void announce(Player player, Order order) {
        Map<String, String> values = Map.of("side", sideName(order.side()), "amount", String.format("%,d", order.qty()),
                "filled", String.format("%,d", order.filled()), "item", bazaar.displayName(order.itemId()));
        if (order.status() == Order.Status.FILLED) {
            messages.send(player, "orders.told-filled", "{side} &afilled: &f{amount} {item}&a. Collect it with &e/bazaar orders&a.", values);
        } else {
            messages.send(player, "orders.told-ended", "{side} &eended with &f{filled} of {amount} {item} &etraded."
                    + " Collect it with &f/bazaar orders&e.", values);
        }
    }

    // ---- staff

    /** Every order of a player, with the open hand-overs. Completes on the main thread. */
    public CompletableFuture<Map.Entry<List<Order>, List<OrderMove>>> inspect(UUID player) {
        return db.submit("read orders of " + player, () -> Map.entry(orders.ofAnyProfile(player), orders.movesOfAnyProfile(player)))
                .whenCompleteAsync((found, failure) -> { }, db.mainThread());
    }

    /**
     * Settles a hand-over by hand: whether it happened. One that another server has not given up on may still be
     * running there, so for that one staff have to say that the server is down.
     */
    public void settleByStaff(CommandSender staff, String moveId, boolean happened, boolean serverIsDown) {
        double coin = vault.smallestCoin();
        long now = clock.getAsLong();
        boolean running = byId.containsKey(moveId);
        db.submit("settle hand-over " + moveId, () -> {
            OrderMove move = orders.move(moveId);
            if (move == null || running || !move.held() && now - move.ts() < STAFF_MAY_SETTLE_MS) {
                return "";
            }
            if (!move.held() && !move.server().equals(serverId) && !serverIsDown) {
                return move.server();
            }
            orders.settle(moveId, happened, happened, coin);
            return null;
        }).handleAsync((refusal, failure) -> {
            if (failure == null && refusal != null && !refusal.isEmpty()) {
                messages.send(staff, "orders.admin.other-server", "&c{id} belongs to the server {server}, which settles it when"
                        + " the player is back there. Only if that server is gone, add confirm to the command.",
                        Map.of("id", moveId, "server", refusal));
            } else if (failure == null && refusal == null) {
                logger.info(staff.getName() + " settled the order hand-over " + moveId + " as " + (happened ? "done" : "undone") + ".");
                messages.send(staff, "orders.admin.settled", "&aSettled {id}.", Map.of("id", moveId));
            } else {
                messages.send(staff, "orders.admin.not-settled", "&cNothing to settle is called {id}, or it is still going through.",
                        Map.of("id", moveId));
            }
            return null;
        }, db.mainThread());
    }

    /** Gives an order to the profile a player is on now. */
    public void giveByStaff(CommandSender staff, long orderId, Player to) {
        UUID profile = profiles.active(to.getUniqueId());
        if (profile == null && profiles.used()) {
            messages.send(staff, "orders.admin.not-given", "&cOrder {id} was not moved: it doesn't exist, or it is still being handed over.",
                    Map.of("id", String.valueOf(orderId)));
            return;
        }
        db.submit("give order " + orderId, () -> orders.give(orderId, to.getUniqueId(), profile)).handleAsync((done, failure) -> {
            if (Boolean.TRUE.equals(done)) {
                logger.info(staff.getName() + " gave order " + orderId + " to " + to.getName() + " (" + to.getUniqueId() + ").");
                messages.send(staff, "orders.admin.given", "&aOrder {id} now belongs to {player}.",
                        Map.of("id", String.valueOf(orderId), "player", to.getName()));
            } else {
                messages.send(staff, "orders.admin.not-given", "&cOrder {id} was not moved: it doesn't exist, or it is still being handed over.",
                        Map.of("id", String.valueOf(orderId)));
            }
            return null;
        }, db.mainThread());
    }

    // ---- the rest

    /**
     * For onDisable, before the last database work runs. Hand-overs that have not started moving anything are taken
     * back as their database step ends; items that are not saved yet are settled by their note at the next start.
     */
    public void close() {
        closed = true;
        List<Retry> left = List.copyOf(retries);
        retries.clear();
        left.forEach(retry -> retry.work().run());
        for (Move move : byId.values()) {
            if (move.moved() && !move.settling && (move.coins > 0 || move.saved)) {
                Boolean items = move.items == 0 || move.saved ? Boolean.TRUE : null;
                db.submit("settle hand-over " + move.id, settling(move.id, items, true));
            }
        }
    }

    // A step that must not get lost: tried again until the database takes it. Completes with the first try.
    private <T> CompletableFuture<T> write(String what, Callable<T> work, Consumer<T> done) {
        CompletableFuture<T> first = db.submit(what, work);
        first.whenCompleteAsync((result, failure) -> {
            if (failure == null) {
                done.accept(result);
            } else if (!closed) {
                retries.add(new Retry(clock.getAsLong() + RETRY_MS, () -> write(what, work, done)));
            }
        }, db.mainThread());
        return first;
    }

    private CompletableFuture<Boolean> refused(Player player, String reason) {
        refuse(player, reason);
        return CompletableFuture.completedFuture(false);
    }

    private void refuse(Player player, String reason) {
        messages.send(player, "trade.failed", "&c{reason}", Map.of("reason", reason));
    }
}
