package com.mystipixel.royalbazaar.service;

import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Items a player stores outside their inventory that a sell-all can sell as well. Main thread. */
public interface Sacks {

    Sacks NONE = (player, ids) -> Stored.NOTHING;

    /** What the player holds in them now, of the bazaar items {@code ids}. */
    Stored stored(Player player, Collection<String> ids);

    /** Bazaar item to amount, and how to take from those same sacks or put back into them. */
    interface Stored {

        Stored NOTHING = new Stored() {
            @Override
            public Map<String, Long> amounts() {
                return Map.of();
            }

            @Override
            public CompletableFuture<Boolean> take(String id, long amount) {
                return CompletableFuture.completedFuture(false);
            }

            @Override
            public void giveBack(String id, long amount) {
                throw new IllegalStateException("nothing was taken");
            }
        };

        Map<String, Long> amounts();

        /** Removes exactly that many and completes true, or removes nothing and completes false. */
        CompletableFuture<Boolean> take(String id, long amount);

        void giveBack(String id, long amount);
    }
}
