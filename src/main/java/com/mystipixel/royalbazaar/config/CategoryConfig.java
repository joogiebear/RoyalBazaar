package com.mystipixel.royalbazaar.config;

import com.mystipixel.royalbazaar.hooks.EcoShopHook;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.TradeMode;
import com.mystipixel.royalbazaar.market.TradeSide;
import org.bukkit.configuration.ConfigurationSection;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * One {@code categories/*.yml} file. Items inherit the {@code defaults:} block and override only what
 * they set. Optional {@code groups:} add a middle menu (category, group, product); items without a
 * {@code group} sit directly in the category.
 */
public final class CategoryConfig {

    /** One item family inside a category; {@code order} sets its position in the group grid. */
    public record Group(String id, String name, String icon, int order, int slot) {}

    // tradeMode stays the raw config text so a bad value is reported against each item it would apply to
    public record Defaults(double spread, double elasticity, double reversionRate,
                           double floorPct, double ceilingPct, String tradeMode, boolean sellAll) {

        static Defaults from(ConfigurationSection sec) {
            if (sec == null) {
                return new Defaults(0.05, 50_000, 0.02, 0.4, 3.0, "both", true);
            }
            return new Defaults(
                    sec.getDouble("spread", 0.05),
                    sec.getDouble("elasticity", 50_000),
                    sec.getDouble("reversion_rate", 0.02),
                    sec.getDouble("floor_pct", 0.4),
                    sec.getDouble("ceiling_pct", 3.0),
                    sec.getString("trade_mode", "both"),
                    sec.getBoolean("sell_all", true));
        }
    }

    private final String id;
    private final String displayName;
    private final String icon;      // eco lookup id for the main-menu icon
    private final int slot;         // where this category sits on the category rail / icon grid
    private final List<String> aliases; // extra names /bazaar <category> accepts
    private final Defaults defaults;
    private final List<Group> groups;
    private final ConfigurationSection itemsSection;
    private final Logger logger;
    private final boolean npcArbitrageGuard;
    private final boolean skipNpcConflicts;
    // in (0, 1]: how far a mayor perk may cut the spread; 1 means it can't
    private final double minSpreadMultiplier;

    private CategoryConfig(String id, String displayName, String icon, int slot, List<String> aliases,
                           Defaults defaults, List<Group> groups, ConfigurationSection itemsSection, Logger logger,
                           boolean npcArbitrageGuard, boolean skipNpcConflicts, double minSpreadMultiplier) {
        this.id = id;
        this.displayName = displayName;
        this.icon = icon;
        this.slot = slot;
        this.aliases = aliases;
        this.defaults = defaults;
        this.groups = groups;
        this.itemsSection = itemsSection;
        this.logger = logger;
        this.npcArbitrageGuard = npcArbitrageGuard;
        this.skipNpcConflicts = skipNpcConflicts;
        this.minSpreadMultiplier = minSpreadMultiplier > 0 && minSpreadMultiplier < 1 ? minSpreadMultiplier : 1.0;
    }

    public static CategoryConfig load(String id, ConfigurationSection root, Logger logger,
                                      boolean npcArbitrageGuard, boolean skipNpcConflicts) {
        return load(id, root, logger, npcArbitrageGuard, skipNpcConflicts, 1.0);
    }

    /**
     * {@code minSpreadMultiplier} is the lowest a mayor perk may cut each item's spread to, as a fraction of
     * it; the EcoShop guard is built for that lowest spread. 1.0 leaves spreads and the guard as configured.
     */
    public static CategoryConfig load(String id, ConfigurationSection root, Logger logger,
                                      boolean npcArbitrageGuard, boolean skipNpcConflicts,
                                      double minSpreadMultiplier) {
        String display = root.getString("name", id);
        String icon = root.getString("icon", "minecraft:chest");
        int slot = root.getInt("slot", 0);
        List<String> aliases = root.getStringList("aliases").stream()
                .map(String::trim)
                .filter(alias -> !alias.isEmpty())
                .toList();
        Defaults defaults = Defaults.from(root.getConfigurationSection("defaults"));
        return new CategoryConfig(id, display, icon, slot, aliases, defaults,
                loadGroups(root.getConfigurationSection("groups")),
                root.getConfigurationSection("items"), logger, npcArbitrageGuard, skipNpcConflicts,
                minSpreadMultiplier);
    }

    // declared order wins; ties keep config order
    private static List<Group> loadGroups(ConfigurationSection sec) {
        if (sec == null) {
            return List.of();
        }
        List<Group> out = new ArrayList<>();
        int seq = 0;
        for (String key : sec.getKeys(false)) {
            ConfigurationSection gs = sec.getConfigurationSection(key);
            if (gs == null) {
                continue;
            }
            out.add(new Group(key, gs.getString("name", key), gs.getString("icon", "minecraft:chest"),
                    gs.getInt("order", seq),
                    slotOf(gs)));
            seq++;
        }
        out.sort(Comparator.comparingInt(Group::order));
        return List.copyOf(out);
    }

    public String id() { return id; }
    public String displayName() { return displayName; }
    public String icon() { return icon; }
    public int slot() { return slot; }
    /** Extra names {@code /bazaar <category>} accepts besides the id, ignoring case. */
    public List<String> aliases() { return aliases; }

    // slot: is a raw inventory index, row:/column: are 1-indexed; -1 means flow into the next free slot
    private static int slotOf(ConfigurationSection sec) {
        if (sec.contains("slot")) {
            return sec.getInt("slot", -1);
        }
        int row = sec.getInt("row", -1);
        int column = sec.getInt("column", -1);
        if (row < 1 || column < 1 || column > 9) {
            return -1;
        }
        return (row - 1) * 9 + (column - 1);
    }

    /** Declared groups in display order; empty when the category shows its items directly. */
    public List<Group> groups() { return groups; }

    public boolean hasGroups() { return !groups.isEmpty(); }

    /**
     * Build every configured item with defaults and EcoShop anchoring ({@code base_price: auto} uses the
     * EcoShop buy value, {@code npc_floor}/{@code npc_ceiling} pin to its sell/buy values, falling back to
     * the {@code *_pct} defaults). With {@code trading.npc-arbitrage-guard} on, items EcoShop also trades
     * are kept inside its bracket. Items with unworkable tuning are skipped with a warning, as are items
     * EcoShop leaves no safe range for when {@code trading.npc-arbitrage-conflict} is {@code skip}. An
     * unrecognised {@code trade_mode} skips the item rather than opening both directions.
     */
    public List<MarketItem> buildItems(EcoShopHook shop) {
        List<MarketItem> out = new ArrayList<>();
        if (itemsSection == null) {
            return out;
        }
        for (String key : itemsSection.getKeys(false)) {
            ConfigurationSection is = itemsSection.getConfigurationSection(key);
            if (is == null) {
                continue;
            }
            String itemId = is.getString("item");
            if (itemId == null || itemId.isBlank()) {
                logger.warning("[category " + id + "] item '" + key + "' has no 'item:' lookup; skipping.");
                continue;
            }

            String rawMode = is.getString("trade_mode", defaults.tradeMode());
            TradeMode tradeMode = TradeMode.parse(rawMode);
            if (tradeMode == null) {
                logger.warning("[category " + id + "] item '" + key + "' has trade_mode '" + rawMode
                        + "'; expected both, buy_only or sell_only. Skipping.");
                continue;
            }

            if (is.contains("linked_to")) {
                MarketItem linked = linkedItem(is, itemId, key, tradeMode);
                if (linked != null) {
                    out.add(linked);
                }
                continue;
            }

            double base = resolveBase(is, itemId, shop, key);
            if (base <= 0) {
                continue; // resolveBase already logged
            }

            double floor = is.getBoolean("npc_floor", false)
                    ? orElse(shop.sellValue(itemId), base * is.getDouble("floor_pct", defaults.floorPct()))
                    : base * is.getDouble("floor_pct", defaults.floorPct());
            double ceiling = is.getBoolean("npc_ceiling", false)
                    ? orElse(shop.buyValue(itemId), base * is.getDouble("ceiling_pct", defaults.ceilingPct()))
                    : base * is.getDouble("ceiling_pct", defaults.ceilingPct());
            if (floor >= ceiling) {
                floor = base * defaults.floorPct();
                ceiling = base * defaults.ceilingPct();
            }

            double spread = is.getDouble("spread", defaults.spread());
            double elasticity = is.getDouble("elasticity", defaults.elasticity());
            double reversion = is.getDouble("reversion_rate", defaults.reversionRate());
            // the guard must hold at the lowest spread a mayor perk can give, not just the configured one
            double minSpread = minSpread(spread, minSpreadMultiplier);
            if (npcArbitrageGuard) {
                double[] bracketed = bracket(shop, itemId, minSpread, floor, ceiling, tradeMode, key);
                if (bracketed == null) {
                    continue; // bracket already logged
                }
                floor = bracketed[0];
                ceiling = bracketed[1];
            }
            String problem = tuningProblem(spread, elasticity, reversion, floor, ceiling);
            if (problem != null) {
                logger.warning("[category " + id + "] item '" + key + "' " + problem + "; skipping.");
                continue;
            }

            MarketItem item = new MarketItem(
                    itemId,
                    id,
                    resolveGroup(is, key),
                    is.getString("display", ""),
                    base,
                    spread,
                    minSpread,
                    elasticity,
                    reversion,
                    floor,
                    ceiling,
                    tradeMode);
            item.setPinnedSlot(slotOf(is));
            item.setInSellAll(is.getBoolean("sell_all", defaults.sellAll()));
            out.add(item);
        }
        return out;
    }

    // an item priced from another one; MarketManager fills in the curve once every category is read
    private MarketItem linkedItem(ConfigurationSection is, String itemId, String key, TradeMode tradeMode) {
        String target = is.getString("linked_to", "").trim();
        double ratio = is.getDouble("ratio", 1.0);
        double spread = is.getDouble("spread", defaults.spread());
        String problem = target.isEmpty() ? "has an empty linked_to"
                : !(ratio > 0) || Double.isInfinite(ratio) ? "has ratio " + ratio + "; it must be a positive number"
                : tuningProblem(spread, 1, 0, 0, 1);
        if (problem != null) {
            logger.warning("[category " + id + "] item '" + key + "' " + problem + "; skipping.");
            return null;
        }
        MarketItem item = new MarketItem(itemId, id, resolveGroup(is, key), is.getString("display", ""), 1, spread,
                minSpread(spread, minSpreadMultiplier), 1, 0, 0, 1, tradeMode);
        item.setPinnedSlot(slotOf(is));
        item.setInSellAll(is.getBoolean("sell_all", defaults.sellAll()));
        item.setWantedLink(new Curve.Link(target, ratio));
        return item;
    }

    /**
     * The limits for a price shared by {@code target} and the items in {@code linked} (item to ratio), or null when
     * EcoShop leaves none and those items should not be listed. The items craft into each other, so what EcoShop
     * pays for any of them matters when any can be bought here, and what it charges for any when any can be sold.
     */
    public double[] familyRange(EcoShopHook shop, MarketItem target, Map<MarketItem, Double> linked) {
        double[] range = {target.floor(), target.ceiling()};
        if (!npcArbitrageGuard) {
            return range;
        }
        Map<MarketItem, Double> family = new LinkedHashMap<>(linked);
        family.put(target, 1.0);
        double spread = target.minSpread();
        boolean buyable = false;
        boolean sellable = false;
        Double npcSell = null;      // the most EcoShop pays, and the least it charges, for one of target's worth
        Double npcBuy = null;
        for (Map.Entry<MarketItem, Double> member : family.entrySet()) {
            MarketItem item = member.getKey();
            spread = Math.min(spread, item.minSpread());
            buyable |= item.tradeMode().allows(TradeSide.BUY);
            sellable |= item.tradeMode().allows(TradeSide.SELL);
            Double pays = positiveOrNull(shop.sellValue(item.id()));
            Double charges = positiveOrNull(shop.buyValue(item.id()));
            if (pays != null) {
                npcSell = npcSell == null ? pays / member.getValue() : Math.max(npcSell, pays / member.getValue());
            }
            if (charges != null) {
                npcBuy = npcBuy == null ? charges / member.getValue() : Math.min(npcBuy, charges / member.getValue());
            }
        }
        return bracket("the items linked to '" + target.id() + "', per one of it", spread, range[0], range[1],
                sellable ? npcBuy : null, buyable ? npcSell : null);
    }

    // narrow [floor, ceiling] so mid·(1+spread/2) >= NPC sell and mid·(1-spread/2) <= NPC buy at every mid.
    // spread is the item's lowest (see minSpread): a wider spread only raises the buy price and lowers the
    // sell price, so the bracket holds for every spread a player can get. Each EcoShop price bounds only its
    // own side, and only when players can trade that side here. Returns null when the item should not be listed.
    private double[] bracket(EcoShopHook shop, String itemId, double spread, double floor, double ceiling,
                             TradeMode tradeMode, String key) {
        if (spread < 0 || spread >= 1 || !(floor < ceiling)) {
            return new double[]{floor, ceiling};   // tuningProblem reports it
        }
        // buy here, sell to EcoShop needs buying; buy from EcoShop, sell here needs selling
        Double npcSell = tradeMode.allows(TradeSide.BUY) ? positiveOrNull(shop.sellValue(itemId)) : null;
        Double npcBuy = tradeMode.allows(TradeSide.SELL) ? positiveOrNull(shop.buyValue(itemId)) : null;
        return bracket("item '" + key + "' (" + itemId + ")", spread, floor, ceiling, npcBuy, npcSell);
    }

    private double[] bracket(String what, double spread, double floor, double ceiling, Double npcBuy, Double npcSell) {
        double[] bounds = npcBounds(spread, floor, ceiling, npcBuy, npcSell);
        if (bounds[0] < bounds[1]) {
            return bounds;
        }

        String where = "[category " + id + "] " + what + ": ";
        String spreadText = minSpreadMultiplier < 1
                ? "lowest spread " + fmt(spread) + " (trading.min-spread-multiplier " + fmt(minSpreadMultiplier) + ")"
                : "spread " + fmt(spread);
        String why = "EcoShop's prices (buy " + fmt(npcBuy) + ", sell " + fmt(npcSell) + ") and " + spreadText
                + " need the mid between " + fmt(bounds[0]) + " and " + fmt(bounds[1])
                + ", which leaves no arbitrage-free range inside floor " + fmt(floor) + " and ceiling "
                + fmt(ceiling) + ".";
        if (skipNpcConflicts) {
            logger.warning(where + why + " Not listing it (trading.npc-arbitrage-conflict: skip)."
                    + " Fix the EcoShop entry or the item's floor/ceiling.");
            return null;
        }
        List<String> open = new ArrayList<>();
        if (npcSell != null && floor * (1.0 + spread / 2.0) < npcSell) {
            open.add("buy here and sell to EcoShop");
        }
        if (npcBuy != null && ceiling * (1.0 - spread / 2.0) > npcBuy) {
            open.add("buy from EcoShop and sell here");
        }
        logger.warning(where + why + " It stays listed with its configured floor and ceiling and no guard,"
                + " so players can " + String.join(", or ", open) + " at a profit. Fix the EcoShop entry or"
                + " the item's floor/ceiling, or set trading.npc-arbitrage-conflict: skip to unlist it.");
        return new double[]{floor, ceiling};
    }

    // the spread a full mayor discount leaves; exactly spread when the multiplier is 1
    static double minSpread(double spread, double minSpreadMultiplier) {
        return minSpreadMultiplier < 1 ? spread * minSpreadMultiplier : spread;
    }

    // {lowest, highest} mid at which the bazaar's prices stay inside EcoShop's; a null price leaves that side alone
    static double[] npcBounds(double spread, double floor, double ceiling, Double npcBuy, Double npcSell) {
        double lo = npcSell == null ? floor : Math.max(floor, npcSell / (1.0 + spread / 2.0));
        double hi = npcBuy == null ? ceiling : Math.min(ceiling, npcBuy / (1.0 - spread / 2.0));
        return new double[]{lo, hi};
    }

    private static Double positiveOrNull(Double value) {
        return value != null && value > 0 ? value : null;
    }

    private static String fmt(Double value) {
        if (value == null) {
            return "none";
        }
        if (!Double.isFinite(value)) {
            return String.valueOf(value);
        }
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    // why this tuning can't make a working market, or null if it can
    static String tuningProblem(double spread, double elasticity, double reversion, double floor,
                                double ceiling) {
        if (!(elasticity > 0) || Double.isInfinite(elasticity)) {
            return "has elasticity " + elasticity + "; it must be a positive number";
        }
        if (!(spread >= 0 && spread < 1)) {
            return "has spread " + spread + "; it must be a fraction in [0, 1)";
        }
        if (!(reversion >= 0 && reversion <= 1)) {
            return "has reversion_rate " + reversion + "; it must be a fraction in [0, 1]";
        }
        if (!(floor >= 0) || !(floor < ceiling) || Double.isInfinite(ceiling)) {
            return "has floor " + floor + " and ceiling " + ceiling + "; it needs 0 <= floor < ceiling";
        }
        return null;
    }

    // an undeclared group falls back to null, otherwise the item would sit in a group no menu opens
    private String resolveGroup(ConfigurationSection is, String key) {
        String group = is.getString("group");
        if (group == null || group.isBlank()) {
            return null;
        }
        if (groups.stream().noneMatch(g -> g.id().equals(group))) {
            logger.warning("[category " + id + "] item '" + key + "' references group '" + group
                    + "', which isn't declared under groups:. Showing it directly in the category.");
            return null;
        }
        return group;
    }

    // base_price is a positive number or auto (the EcoShop buy value)
    private double resolveBase(ConfigurationSection is, String itemId, EcoShopHook shop, String key) {
        String raw = is.getString("base_price", "");
        if ("auto".equalsIgnoreCase(raw.trim())) {
            Double anchored = shop.buyValue(itemId);
            if (anchored == null || anchored <= 0) {
                logger.warning("[category " + id + "] item '" + key + "' uses base_price: auto but EcoShop has no"
                        + " price for '" + itemId + "'; skipping.");
                return -1;
            }
            return anchored;
        }
        double base = is.getDouble("base_price", -1);
        if (base <= 0) {
            logger.warning("[category " + id + "] item '" + key + "' has no positive base_price; skipping.");
        }
        return base;
    }

    private double orElse(Double value, double fallback) {
        return (value == null || value <= 0) ? fallback : value;
    }
}
