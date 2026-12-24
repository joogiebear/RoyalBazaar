package com.mystipixel.royalbazaar.market;

import com.mystipixel.royalbazaar.config.CategoryConfig;
import com.mystipixel.royalbazaar.hooks.EcoShopHook;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Registry of every {@link MarketItem} and the ordered categories. Holds no locks: item state is
 * read and written on the main thread only.
 */
public final class MarketManager {

    private final Logger logger;

    // insertion-ordered so menu paging is stable
    private final Map<String, MarketItem> byId = new LinkedHashMap<>();
    private final Map<String, CategoryConfig> categories = new LinkedHashMap<>();
    // items sharing another item's price, by the id of that item
    private final Map<String, List<MarketItem>> linked = new HashMap<>();

    // small alpha = smoother trend arrow
    private double emaAlpha = 0.2;

    private double sellTax;

    public MarketManager(Logger logger) {
        this.logger = logger;
    }

    /** The part of every sale that is taken as tax, 0 to under 1. Applies from the next {@link #load}. */
    public void setSellTax(double sellTax) {
        this.sellTax = sellTax;
    }

    /**
     * Existing items keep their live state ({@link MarketItem#carryOver}). Returns the new ids, which
     * the caller seeds from the database.
     */
    public Set<String> load(List<CategoryConfig> loaded, double emaAlpha, EcoShopHook shop) {
        this.emaAlpha = emaAlpha;
        Map<String, MarketItem> previous = new LinkedHashMap<>(byId);
        byId.clear();
        categories.clear();

        Map<String, String> ownerByKey = new HashMap<>();
        for (CategoryConfig cat : loaded) {
            categories.put(cat.id(), cat);
            for (MarketItem fresh : cat.buildItems(shop)) {
                // "wheat" and "minecraft:wheat" are one item; two listings would be an arbitrage
                String key = canonical(fresh.id());
                String owner = ownerByKey.putIfAbsent(key, cat.id());
                if (owner != null) {
                    logger.warning("[category " + cat.id() + "] item '" + fresh.id() + "' is already listed in"
                            + " category '" + owner + "'; skipping the duplicate.");
                    continue;
                }
                byId.put(fresh.id(), fresh);
            }
        }
        link(shop);

        Set<String> added = new HashSet<>();
        for (MarketItem fresh : byId.values()) {
            fresh.setSellTax(sellTax);
            MarketItem old = previous.get(fresh.id());
            if (old != null) {
                fresh.carryOver(old);
            } else {
                added.add(fresh.id());
            }
        }
        // until the shared rows are read again
        for (List<MarketItem> sharing : linked.values()) {
            for (MarketItem item : sharing) {
                item.follow(byId.get(item.curve().stateId()));
            }
        }
        logger.info("Loaded " + categories.size() + " bazaar categories, " + byId.size() + " items.");
        return added;
    }

    // gives every item with linked_to the curve of the item it names; those whose link can't work are not listed
    private void link(EcoShopHook shop) {
        linked.clear();
        List<String> unlisted = new ArrayList<>();
        Map<String, Map<MarketItem, Double>> families = new LinkedHashMap<>();
        for (MarketItem item : List.copyOf(byId.values())) {
            if (item.wantedLink() == null) {
                continue;
            }
            MarketItem target = lookup(item.wantedLink().id());
            if (target != null && target.wantedLink() == null) {
                families.computeIfAbsent(target.id(), id -> new LinkedHashMap<>()).put(item, item.wantedLink().ratio());
                continue;
            }
            logger.warning("[category " + item.categoryId() + "] item '" + item.id() + "' has linked_to '"
                    + item.wantedLink().id() + "', " + (target == null ? "which is not listed"
                    : "which is itself linked or this same item; link both to one item") + "; skipping.");
            unlisted.add(item.id());
        }
        families.forEach((targetId, family) -> {
            MarketItem target = byId.get(targetId);
            double[] range = category(target.categoryId()).familyRange(shop, target, family);
            if (range == null) {
                family.keySet().forEach(item -> unlisted.add(item.id()));     // familyRange has said why
                return;
            }
            if (range[0] != target.floor() || range[1] != target.ceiling()) {
                target = target.withRange(range[0], range[1]);
                byId.replace(targetId, target);
            }
            for (Map.Entry<MarketItem, Double> member : family.entrySet()) {
                MarketItem item = member.getKey().linkedTo(target, member.getValue());
                byId.replace(item.id(), item);
                linked.computeIfAbsent(targetId, id -> new ArrayList<>()).add(item);
            }
        });
        unlisted.forEach(byId::remove);
    }

    // one key per physical item
    static String canonical(String id) {
        String lower = id.trim().toLowerCase(Locale.ROOT);
        return lower.contains(":") ? lower : "minecraft:" + lower;
    }

    public MarketItem get(String id) {
        return id == null ? null : byId.get(id);
    }

    /** {@link #get}, but ignoring case and a missing {@code minecraft:} namespace. */
    public MarketItem lookup(String typed) {
        MarketItem exact = get(typed);
        if (exact != null || typed == null) {
            return exact;
        }
        String key = canonical(typed);
        for (MarketItem item : byId.values()) {
            if (canonical(item.id()).equals(key)) {
                return item;
            }
        }
        return null;
    }

    public Collection<MarketItem> all() {
        return byId.values();
    }

    public Collection<CategoryConfig> categories() {
        return categories.values();
    }

    public CategoryConfig category(String id) {
        return id == null ? null : categories.get(id);
    }

    /** The category whose id, else alias, is {@code name}, ignoring case, or null. Ids win over aliases. */
    public CategoryConfig categoryNamed(String name) {
        for (CategoryConfig cat : categories.values()) {
            if (cat.id().equalsIgnoreCase(name)) {
                return cat;
            }
        }
        for (CategoryConfig cat : categories.values()) {
            for (String alias : cat.aliases()) {
                if (alias.equalsIgnoreCase(name)) {
                    return cat;
                }
            }
        }
        return null;
    }

    public List<MarketItem> itemsIn(String categoryId) {
        List<MarketItem> out = new ArrayList<>();
        for (MarketItem item : byId.values()) {
            if (item.categoryId().equals(categoryId)) {
                out.add(item);
            }
        }
        return out;
    }

    public List<MarketItem> ungroupedItemsIn(String categoryId) {
        List<MarketItem> out = new ArrayList<>();
        for (MarketItem item : byId.values()) {
            if (item.categoryId().equals(categoryId) && item.groupId() == null) {
                out.add(item);
            }
        }
        return out;
    }

    public List<MarketItem> itemsInGroup(String categoryId, String groupId) {
        List<MarketItem> out = new ArrayList<>();
        if (groupId == null) {
            return out;
        }
        for (MarketItem item : byId.values()) {
            if (item.categoryId().equals(categoryId) && groupId.equals(item.groupId())) {
                out.add(item);
            }
        }
        return out;
    }

    /** Trend-arrow smoothing; reversion itself runs on the database. Main thread. */
    public void tick() {
        for (MarketItem item : byId.values()) {
            if (!item.frozen()) {
                item.updateEma(emaAlpha);
            }
        }
    }

    /** The pricing parameters behind every stored price, for work on the database thread; linked items have none. */
    public List<Curve> curves() {
        List<Curve> out = new ArrayList<>(byId.size());
        for (MarketItem item : byId.values()) {
            if (item.curve().link() == null) {
                out.add(item.curve());
            }
        }
        return out;
    }

    /** The items with a stored price of their own. */
    public List<String> ids() {
        return curves().stream().map(Curve::id).toList();
    }

    /** Takes database rows into the cache; rows for items no longer listed are skipped. */
    public void apply(Collection<StateRow> rows) {
        for (StateRow row : rows) {
            apply(row);
        }
    }

    /** Takes one row into the cache, for its item and every item linked to it. */
    public void apply(StateRow row) {
        MarketItem item = byId.get(row.id());
        if (item == null || item.curve().link() != null) {
            return;     // not listed, or a row from before the item was linked
        }
        item.apply(row);
        for (MarketItem sharing : linked.getOrDefault(row.id(), List.of())) {
            sharing.apply(row.times(sharing.id(), sharing.curve().link().ratio()));
        }
    }
}
