package com.mystipixel.royalbazaar.service;

import java.util.UUID;

/**
 * A short text stored together with a player's inventory: whatever saves the one saves the other in the same write.
 * After a crash it tells which hand-overs of {@link OrderService}, or trades, the saved inventory has. Main thread.
 */
public interface SavedNotes {

    /** Nowhere to keep them. */
    SavedNotes NONE = new SavedNotes() {
        @Override
        public boolean supported() {
            return false;
        }

        @Override
        public String read(UUID player) {
            return null;
        }

        @Override
        public boolean write(UUID player, String note) {
            return false;
        }
    };

    /** Whether notes can be kept on this server. */
    boolean supported();

    /** The note with the inventory the player holds now: blank if there is none, null if it can't be read. */
    String read(UUID player);

    /** Changes that note, to be stored by the inventory's next save. False if it was not kept. */
    boolean write(UUID player, String note);
}
