package com.mystipixel.royalbazaar.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Fired on the main thread before a player's Bazaar trade starts, whatever started it: the Bazaar's menus,
 * a command alias, {@link BazaarApi}, {@link BazaarMarket} or a sale from another plugin's storage. Nothing has
 * moved yet. Cancel it to refuse the trade; the Bazaar then tells the player nothing, so the plugin that
 * cancels explains why.
 *
 * <p>RoyalSkyblock's feature gate listens to it under the feature {@code bazaar}: {@link #getFeature()} is
 * {@code bazaar.buy} or {@code bazaar.sell}, so a gamemode can block one side only.
 */
public final class BazaarPreTradeEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final boolean buy;
    private final String itemId;
    private boolean cancelled;

    public BazaarPreTradeEvent(Player player, boolean buy, @Nullable String itemId) {
        this.player = player;
        this.buy = buy;
        this.itemId = itemId;
    }

    /** The player trading. */
    public @NotNull Player getPlayer() {
        return player;
    }

    /** True for a buy, false for a sale. */
    public boolean isBuy() {
        return buy;
    }

    /** The listing id, or null for a sell-all, which covers several. */
    public @Nullable String getItemId() {
        return itemId;
    }

    /** {@code bazaar.buy} or {@code bazaar.sell}. */
    public @NotNull String getFeature() {
        return buy ? "bazaar.buy" : "bazaar.sell";
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
