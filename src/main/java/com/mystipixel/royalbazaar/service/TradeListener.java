package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.market.TradeSide;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Hears about each finished trade on the main thread. The player may have left since they started it, or be on
 * another profile than {@code profile}, which is the one they traded on (null on a server without profiles).
 */
@FunctionalInterface
public interface TradeListener {

    TradeListener NONE = (player, profile, side, itemId, amount, total) -> { };

    void traded(Player player, UUID profile, TradeSide side, String itemId, long amount, double total);
}
