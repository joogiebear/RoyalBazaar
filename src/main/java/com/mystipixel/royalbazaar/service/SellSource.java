package com.mystipixel.royalbazaar.service;

import java.util.Locale;

/** Where a sell-all takes items from. */
public enum SellSource {

    INVENTORY, SACKS, BOTH;

    public boolean inventory() {
        return this != SACKS;
    }

    public boolean sacks() {
        return this != INVENTORY;
    }

    /** What a menu's {@code sacks:} argument asks for: true, false or only; anything else is {@code otherwise}. */
    public static SellSource parse(String sacks, SellSource otherwise) {
        return switch (sacks == null ? "" : sacks.trim().toLowerCase(Locale.ROOT)) {
            case "only" -> SACKS;
            case "true" -> BOTH;
            case "false" -> INVENTORY;
            default -> otherwise;
        };
    }
}
