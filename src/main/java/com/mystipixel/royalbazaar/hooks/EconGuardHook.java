package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalcommon.hooks.EconGuardReporter;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.logging.Logger;

/** What the bazaar asks and tells EconGuard. Without EconGuard every trade is allowed and nothing is reported. */
public final class EconGuardHook {

    private static final String SOURCE_BAZAAR = "bazaar";

    private final EconGuardReporter econGuard;

    public EconGuardHook(Logger logger) {
        this.econGuard = new EconGuardReporter(logger);
    }

    public boolean isPresent() {
        return econGuard.isPresent();
    }

    /**
     * Pre-trade veto. False only when EconGuard flags the player and enforcement is on; any failure
     * permits, so an EconGuard outage never closes the bazaar.
     */
    public boolean allow(Player player, TradeSide side, String itemId, long quantity, double total) {
        return econGuard.allowTrade(player.getUniqueId());
    }

    /** Post-trade report to EconGuard. Fire-and-forget: a failure never affects a committed trade. */
    public void observe(Player player, UUID profile, TradeSide side, String itemId, long quantity, double total) {
        boolean incoming = side == TradeSide.SELL;
        econGuard.record(player.getUniqueId(), player.getName(), SOURCE_BAZAAR, incoming ? "sell" : "buy",
                total, incoming, Double.NaN, null, null, itemId, null, text(profile), null);
    }

    /** Coins put into a buy order ({@code order}), given back from one ({@code order-refund}) or paid for a sell order ({@code order-sale}). */
    public void observeOrder(Player player, UUID profile, String what, String itemId, double coins, boolean incoming) {
        econGuard.record(player.getUniqueId(), player.getName(), SOURCE_BAZAAR, what,
                coins, incoming, Double.NaN, null, null, itemId, null, text(profile), null);
    }

    private static String text(UUID profile) {
        return profile == null ? null : profile.toString();
    }
}
