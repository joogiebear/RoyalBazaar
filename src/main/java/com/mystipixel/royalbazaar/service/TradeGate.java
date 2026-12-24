package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.market.TradeSide;
import org.bukkit.entity.Player;

/**
 * Whether a trade may start, asked before anything moves. The plugin's gate fires
 * {@link com.mystipixel.royalbazaar.api.BazaarPreTradeEvent}. Main thread.
 */
@FunctionalInterface
public interface TradeGate {

    TradeGate OPEN = (player, side, itemId) -> true;

    /** {@code itemId} is null for a sell-all. */
    boolean allows(Player player, TradeSide side, String itemId);
}
