package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.OrderStore;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.OrderPricing;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeMode;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.Lease;
import org.bukkit.plugin.Plugin;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Fills buy and sell orders whose price is reached and ends those whose time is up, also for players who are
 * offline. With several servers on one database only the holder of the {@code orders} lease does it. Runs on the
 * market engine's database thread, so trades never wait for it.
 */
public final class OrderEngine {

    /** An item orders can trade: its plain curve and the directions it is open in. */
    public record Listing(Curve curve, TradeMode mode) {
    }

    private final BazaarDatabase database;
    private final Logger logger;
    private final Consumer<List<StateRow>> onFilled;
    private volatile Map<String, Listing> listings = Map.of();
    private volatile boolean stopped = true;
    private Lease.Keeper keeper;

    /** @param onFilled gets the price rows a pass wrote, on the database thread */
    public OrderEngine(BazaarDatabase database, Logger logger, Consumer<List<StateRow>> onFilled) {
        this.database = database;
        this.logger = logger;
        this.onFilled = onFilled;
    }

    /** Runs a pass every {@code every} on whichever server holds the lease. Main thread, as {@link #stop}. */
    public void start(Plugin plugin, DbExecutor db, String serverId, Map<String, Listing> listings, Duration every) {
        stop();
        this.listings = Map.copyOf(listings);
        stopped = false;
        // the keeper runs its job every third of the time the lease is held
        keeper = database.lease(serverId).keep("orders", every.multipliedBy(3), this::pass, logger);
        keeper.start(plugin, db);
    }

    public void stop() {
        stopped = true;
        if (keeper != null) {
            keeper.stop();
            keeper = null;
        }
    }

    /** One look at every open order. Database thread. */
    void pass() {
        try {
            pass(listings, System.currentTimeMillis(), () -> stopped);
        } catch (SQLException e) {
            logger.log(Level.WARNING, "Could not go through the bazaar orders; it is tried again in a moment", e);
        }
    }

    void pass(Map<String, Listing> listed, long now, BooleanSupplier stopping) throws SQLException {
        OrderStore orders = database.orders();
        Map<String, List<OrderStore.Candidate>> byItem = new HashMap<>();
        for (OrderStore.Candidate order : orders.open()) {
            if (order.expires() != 0 && order.expires() <= now) {
                orders.expire(order.id(), now);
            } else if (listed.containsKey(order.itemId())) {
                byItem.computeIfAbsent(order.itemId(), id -> new ArrayList<>()).add(order);
            }
        }
        if (byItem.isEmpty()) {
            return;
        }
        Set<String> stateIds = new HashSet<>();
        byItem.keySet().forEach(id -> stateIds.add(listed.get(id).curve().stateId()));
        Map<String, StateRow> prices = new HashMap<>();
        database.rows(stateIds).forEach(row -> prices.put(row.id(), row));
        List<StateRow> written = new ArrayList<>();
        try {
            for (Map.Entry<String, List<OrderStore.Candidate>> entry : byItem.entrySet()) {
                if (stopping.getAsBoolean()) {
                    break;
                }
                Listing item = listed.get(entry.getKey());
                StateRow row = prices.get(item.curve().stateId());
                if (row == null || row.frozen()) {
                    continue;
                }
                double mid = item.curve().clamp(item.curve().fromStored(row.mid()));
                List<Long> buys = reached(entry.getValue(), item, TradeSide.BUY, mid);
                List<Long> sells = reached(entry.getValue(), item, TradeSide.SELL, mid);
                if (buys.isEmpty() && sells.isEmpty()) {
                    continue;
                }
                StateRow after = orders.fill(item.curve(), buys, sells).row();
                if (after != null) {
                    written.add(after);
                    prices.put(after.id(), after);   // a linked item's orders see it
                }
            }
        } finally {
            if (!written.isEmpty()) {
                onFilled.accept(written);
            }
        }
    }

    // one side's orders the price has reached, the best price first, then the oldest
    private static List<Long> reached(List<OrderStore.Candidate> orders, Listing item, TradeSide side, double mid) {
        if (!item.mode().allows(side)) {
            return List.of();
        }
        Comparator<OrderStore.Candidate> byPrice = Comparator.comparingDouble(OrderStore.Candidate::price);
        return orders.stream()
                .filter(order -> order.side() == side && (side == TradeSide.BUY
                        ? OrderPricing.buyable(item.curve(), mid, order.price(), 1)
                        : OrderPricing.sellable(item.curve(), mid, order.price(), 1)) > 0)
                .sorted((side == TradeSide.BUY ? byPrice.reversed() : byPrice).thenComparing(OrderStore.Candidate::id))
                .map(OrderStore.Candidate::id).toList();
    }
}
