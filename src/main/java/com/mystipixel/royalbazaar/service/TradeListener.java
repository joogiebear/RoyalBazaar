package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.market.TradeSide;
import org.bukkit.entity.Player;

/** Hears about each finished trade on the main thread. The player may have left since they started it. */
@FunctionalInterface
public interface TradeListener {

    TradeListener NONE = (player, side, itemId, amount, total) -> { };

    void traded(Player player, TradeSide side, String itemId, long amount, double total);
}
