package com.mystipixel.royalskyblock.api;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

// Stand-in for RoyalSkyblock's API class, found by InventorySaver through reflection in tests.
public final class RoyalSkyblockApi {

    public static final List<UUID> SAVED = new ArrayList<>();
    public static boolean answer = true;

    private RoyalSkyblockApi() {
    }

    public static boolean savePlayerNow(UUID player) {
        SAVED.add(player);
        return answer;
    }
}
