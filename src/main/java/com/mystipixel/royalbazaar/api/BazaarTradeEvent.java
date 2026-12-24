package com.mystipixel.royalbazaar.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * Fired on the main thread after a player's Bazaar trade went through: money and items have both moved.
 * A sell-all fires once for each item type it sold. A seller can have left the server between starting the sale
 * and being paid, so check {@link Player#isOnline()} before giving them anything.
 *
 * <p>To refuse trades, listen to {@link BazaarPreTradeEvent}.
 */
public final class BazaarTradeEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final boolean buy;
    private final String itemId;
    private final long amount;
    private final double total;

    public BazaarTradeEvent(Player player, boolean buy, String itemId, long amount, double total) {
        this.player = player;
        this.buy = buy;
        this.itemId = itemId;
        this.amount = amount;
        this.total = total;
    }

    /** The player who traded. */
    public @NotNull Player getPlayer() {
        return player;
    }

    /** True for a buy, false for a sale. */
    public boolean isBuy() {
        return buy;
    }

    /** The listing id, such as {@code minecraft:wheat}. */
    public @NotNull String getItemId() {
        return itemId;
    }

    public long getAmount() {
        return amount;
    }

    /** What the player paid or was paid. */
    public double getTotal() {
        return total;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
