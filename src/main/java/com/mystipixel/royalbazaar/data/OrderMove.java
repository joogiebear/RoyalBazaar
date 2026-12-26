package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalbazaar.market.TradeSide;

import java.util.UUID;

/**
 * Items and coins on their way between a player and an order. The row is written before anything moves and goes
 * once it is certain that they arrived, or that they never left.
 *
 * @param run the plugin start it belongs to: one of an earlier start was cut off by a crash or a stop
 * @param place from the player into the order; otherwise from the order to the player
 * @param purse the player's coins before it
 * @param held staff have to say how it ended
 * @param elsewhere whether the player was on another server since, so their purse now proves nothing
 * @param tradedSince whether the bazaar logged a trade of the player after it, so the purse proves nothing
 */
public record OrderMove(String id, long orderId, UUID player, UUID profile, String server, String run, boolean place,
                        int items, double coins, double purse, long ts, boolean held, String itemId, TradeSide side,
                        boolean tradedSince, boolean elsewhere) {
}
