package com.mystipixel.royalbazaar.service;

import java.util.Objects;
import java.util.UUID;

/**
 * Which profile a player is on, for servers where each profile has its own inventory and purse. Items and coins
 * taken from one are only ever given back to the same one. Main thread.
 */
public interface Profiles {

    /** What belongs to one player on one profile; the profile is null on a server without them. */
    record Owner(UUID player, UUID profile) {
    }

    /** Players have one inventory each. */
    Profiles NONE = new Profiles() {
        @Override
        public boolean used() {
            return false;
        }

        @Override
        public UUID active(UUID player) {
            return null;
        }
    };

    /** Whether players have profiles here at all. */
    boolean used();

    /** The profile a player may trade on now, or null when it isn't ready or there are none. */
    UUID active(UUID player);

    /**
     * The profile whose inventory and purse the player holds. Already known while {@link #active} still waits for
     * something to be moved to it.
     */
    default UUID holding(UUID player) {
        return active(player);
    }

    /** Whether it takes staff to open the bazaar again, rather than a moment. */
    default boolean closed(UUID player) {
        return false;
    }

    /** Whether nothing may be started for the player now. */
    default boolean notReady(UUID player) {
        return used() && active(player) == null;
    }

    /** Whether the player still trades on the profile something began on. */
    default boolean isOn(UUID player, UUID profile) {
        return !notReady(player) && Objects.equals(profile, active(player));
    }

    /** As {@link #isOn}, for the inventory they hold. */
    default boolean isHolding(UUID player, UUID profile) {
        return profile == null ? !used() : profile.equals(holding(player));
    }

    /** Whose the things of a player's profile are now: a coop member's go elsewhere when they leave. */
    default Owner whereNow(UUID player, UUID profile) {
        return new Owner(player, profile);
    }

    /** Whether the player is on a profile that may not be given items or coins from elsewhere. */
    default boolean ironman(UUID player) {
        return false;
    }
}
