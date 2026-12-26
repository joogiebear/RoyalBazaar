package com.mystipixel.royalbazaar.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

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
    private final UUID profileId;

    public BazaarTradeEvent(Player player, boolean buy, String itemId, long amount, double total) {
        this(player, buy, itemId, amount, total, null);
    }

    public BazaarTradeEvent(Player player, boolean buy, String itemId, long amount, double total, @Nullable UUID profileId) {
        this.profileId = profileId;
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

    /**
     * The RoyalSkyblock profile the player traded on, or null on a server without RoyalSkyblock. Someone moved to
     * another profile during the trade isn't on this one any more: don't reward that other profile for it.
     */
    public @Nullable UUID getProfileId() {
        return profileId;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
