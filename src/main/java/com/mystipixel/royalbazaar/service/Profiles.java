package com.mystipixel.royalbazaar.service;

import java.util.UUID;

/**
 * Which profile a player is on, for servers where each profile has its own inventory. Items taken from one are
 * only ever handed back to the same one. Main thread.
 */
public interface Profiles {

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

    /** The profile whose inventory the player holds now, or null when it is still loading or there are none. */
    UUID active(UUID player);
}
