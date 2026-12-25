package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalbazaar.market.TradeSide;

import java.util.UUID;

/**
 * A buy or sell order as stored.
 *
 * @param profile the RoyalSkyblock profile it belongs to, or null on a server without profiles
 * @param price the most one unit may cost, or the least it must pay
 * @param held the coins taken for a buy order
 * @param traded what the units filled so far cost or paid
 * @param itemsReady bought units waiting to be collected
 * @param coinsReady coins waiting to be collected
 * @param returned unsold units of an ended sell order the player already has back
 * @param reported sold units other plugins were told about
 * @param expires when it ends by itself, 0 for never
 * @param moving whether something is on its way between the order and the player right now
 * @param checking whether staff have to say how a hand-over ended
 */
public record Order(long id, UUID player, UUID profile, String itemId, TradeSide side, double price, int qty,
                    int filled, double held, double traded, int itemsReady, double coinsReady, int returned,
                    int reported, Status status, long created, long expires, boolean moving, boolean checking) {

    /** Stored by position: only ever add at the end. */
    public enum Status {
        PLACING, OPEN, FILLED, CANCELLED, EXPIRED;

        public boolean ended() {
            return compareTo(FILLED) >= 0;
        }
    }

    /** Units the player can collect: bought ones, or what an ended sell order did not sell. */
    public int items() {
        if (side == TradeSide.BUY) {
            return itemsReady;
        }
        return status.ended() ? qty - filled - returned : 0;
    }
}
