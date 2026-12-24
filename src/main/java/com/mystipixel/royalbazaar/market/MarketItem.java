package com.mystipixel.royalbazaar.market;

import java.util.Map;

/**
 * One tradeable commodity. Pricing parameters are immutable and come from {@code categories/*.yml};
 * the live state ({@code mid}, volume, stats) is main-thread only and is a cache of the item's
 * {@code rb_state} row, which every server sharing the database writes. Quotes are {@code mid} plus or
 * minus half the spread.
 */
public final class MarketItem {

    private final String id;            // eco lookup key, e.g. "ecoitem:enchanted_cobblestone"
    private final String categoryId;
    private final String groupId;       // null means the item sits directly in the category
    private final String displayName;   // optional override; empty = use the item's own name
    private final double basePrice;
    private final double spread;        // fraction, e.g. 0.05 == 5%
    private final double minSpread;     // lowest spread a mayor perk may bring it to; the EcoShop guard holds down to it
    private final double elasticity;    // "E": units to move the price by a factor of e
    private final double reversionRate; // per tick, 0..1
    private final double floor;         // absolute = basePrice * floor_pct
    private final double ceiling;       // absolute = basePrice * ceiling_pct
    private final TradeMode tradeMode;
    private Curve curve;

    private double mid;
    private double midYesterday;
    private double emaShort;            // short EMA of mid, for the trend arrow
    private long updatedAt;
    // rb_state.version of the row this cache last took; older rows are ignored
    private long version = -1;

    // admin freeze: no trades, no reversion. Stored in rb_state, so every server sees it.
    private boolean frozen;

    // cache of rb_history, never persisted; 0 means no snapshot old enough yet
    private double midWeekAgo;
    private double weekLow;
    private double weekHigh;
    private Map<String, String> graphs = Map.of();

    // grid position from config, or -1 to flow into the next free slot
    private int pinnedSlot = -1;
    private Curve.Link wantedLink;

    // from config: gear and food can be left out of "sell all"
    private boolean inSellAll = true;

    // Not final: a reload hands the live window to the item's replacement (see carryOver).
    private VolumeWindow volume = new VolumeWindow();

    public MarketItem(String id, String categoryId, String groupId, String displayName, double basePrice,
                      double spread, double elasticity, double reversionRate, double floor, double ceiling,
                      TradeMode tradeMode) {
        this(id, categoryId, groupId, displayName, basePrice, spread, spread, elasticity, reversionRate, floor,
                ceiling, tradeMode);
    }

    public MarketItem(String id, String categoryId, String groupId, String displayName, double basePrice,
                      double spread, double minSpread, double elasticity, double reversionRate, double floor,
                      double ceiling, TradeMode tradeMode) {
        this.id = id;
        this.categoryId = categoryId;
        this.groupId = groupId;
        this.displayName = displayName;
        this.basePrice = basePrice;
        this.spread = spread;
        this.minSpread = minSpread >= 0 && minSpread < spread ? minSpread : spread;
        this.elasticity = elasticity;
        this.reversionRate = reversionRate;
        this.floor = floor;
        this.ceiling = ceiling;
        this.tradeMode = tradeMode;
        this.curve = new Curve(id, basePrice, spread, elasticity, reversionRate, floor, ceiling);
        // clamped: floor/ceiling can sit above or below base (EcoShop bracketing, custom *_pct)
        this.mid = PricingEngine.clamp(basePrice, floor, ceiling);
        this.midYesterday = this.mid;
        this.emaShort = this.mid;
    }

    /** This item with other limits; everything else, and its place in the menus, is the same. */
    MarketItem withRange(double floor, double ceiling) {
        return copy(basePrice, elasticity, reversionRate, floor, ceiling, null);
    }

    /**
     * This item priced at {@code ratio} times {@code other}, now and after every trade in either. It takes the
     * other's curve in its own units: a trade of n of this moves the shared price as n x ratio of the other would.
     */
    MarketItem linkedTo(MarketItem other, double ratio) {
        return copy(other.basePrice * ratio, other.elasticity / ratio, other.reversionRate, other.floor * ratio,
                other.ceiling * ratio, new Curve.Link(other.id, ratio));
    }

    private MarketItem copy(double base, double elasticity, double reversion, double floor, double ceiling,
                            Curve.Link link) {
        MarketItem copy = new MarketItem(id, categoryId, groupId, displayName, base, spread, minSpread, elasticity,
                reversion, floor, ceiling, tradeMode);
        copy.curve = copy.curve.withLink(link);
        copy.pinnedSlot = pinnedSlot;
        copy.inSellAll = inSellAll;
        return copy;
    }

    /**
     * What {@code linked_to} and {@code ratio} ask for, until {@link MarketManager} has found the other item.
     * Null for an item with a price of its own.
     */
    Curve.Link wantedLink() { return wantedLink; }

    public void setWantedLink(Curve.Link wantedLink) { this.wantedLink = wantedLink; }

    /**
     * Takes a row read from the database. Returns false and keeps the cache when the row is older than
     * what this item already has, e.g. a poll that read the row before this server's own trade landed.
     */
    public boolean apply(StateRow row) {
        if (row.version() < version) {
            return false;
        }
        boolean first = version < 0;
        // clamped again here: another server's category files may allow a wider range
        this.mid = curve.clamp(row.mid());
        if (first) {
            this.emaShort = this.mid;
            if (row.midYesterday() > 0) {
                this.midYesterday = row.midYesterday();
            }
        }
        this.frozen = row.frozen();
        this.updatedAt = row.updatedAt();
        this.version = row.version();
        return true;
    }

    /** Starts a linked item at the price it shares, until the row is read. */
    void follow(MarketItem source) {
        double ratio = curve.link().ratio();
        this.version = -1;
        apply(new StateRow(id, source.mid * ratio, source.midYesterday * ratio, source.frozen, source.version,
                source.updatedAt));
        this.emaShort = source.emaShort * ratio;
        setWeekStats(source.midWeekAgo * ratio, source.weekLow * ratio, source.weekHigh * ratio);
    }

    /** Take over the cached state of the item this one replaces on reload, until its row is read again. */
    public void carryOver(MarketItem old) {
        this.volume = old.volume;
        if (curve.link() != null || old.curve.link() != null) {
            return;     // its price comes from another row than before, whose version says nothing about this one
        }
        this.mid = PricingEngine.clamp(old.mid, floor, ceiling);
        this.midYesterday = old.midYesterday;
        this.emaShort = old.emaShort;
        this.updatedAt = old.updatedAt;
        this.version = old.version;
        this.frozen = old.frozen;
        this.midWeekAgo = old.midWeekAgo;
        this.weekLow = old.weekLow;
        this.weekHigh = old.weekHigh;
        this.graphs = old.graphs;
    }

    /** Whether "sell all" sells this item ({@code sell_all} in its category file). */
    public boolean inSellAll() { return inSellAll; }

    public void setInSellAll(boolean inSellAll) { this.inSellAll = inSellAll; }

    public int pinnedSlot() { return pinnedSlot; }

    public void setPinnedSlot(int pinnedSlot) { this.pinnedSlot = pinnedSlot; }

    public String id() { return id; }
    public String categoryId() { return categoryId; }
    public String groupId() { return groupId; }
    public String displayName() { return displayName; }
    public double basePrice() { return basePrice; }
    public double spread() { return spread; }
    public double minSpread() { return minSpread; }

    /** The curve a player with this mayor {@code modifier} trades on; {@link #curve()} itself at 1.0. */
    public Curve curveFor(double modifier) {
        return curveFor(modifier, 1.0);
    }

    /** As {@link #curveFor(double)}, with the sell tax multiplied too. A perk can lower the tax, never raise it. */
    public Curve curveFor(double spreadModifier, double taxModifier) {
        double tax = taxModifier < 1.0 ? curve.sellTax() * Math.max(0, taxModifier) : curve.sellTax();
        return curve.withSpread(PricingEngine.effectiveSpread(spread, minSpread, spreadModifier)).withSellTax(tax);
    }

    /** Set when the item is loaded, before anyone is quoted a price. */
    void setSellTax(double sellTax) {
        curve = curve.withSellTax(sellTax);
    }

    public double elasticity() { return elasticity; }
    public double reversionRate() { return reversionRate; }
    public double floor() { return floor; }
    public double ceiling() { return ceiling; }
    public TradeMode tradeMode() { return tradeMode; }
    public Curve curve() { return curve; }

    public double mid() { return mid; }
    public double midYesterday() { return midYesterday; }
    public double emaShort() { return emaShort; }
    public long updatedAt() { return updatedAt; }
    public long version() { return version; }
    public VolumeWindow volume() { return volume; }
    public double midWeekAgo() { return midWeekAgo; }
    public double weekLow() { return weekLow; }
    public double weekHigh() { return weekHigh; }
    public boolean frozen() { return frozen; }

    public void setWeekStats(double midWeekAgo, double weekLow, double weekHigh) {
        this.midWeekAgo = midWeekAgo;
        this.weekLow = weekLow;
        this.weekHigh = weekHigh;
    }

    public void updateEma(double alpha) {
        this.emaShort = alpha * mid + (1 - alpha) * emaShort;
    }

    // the baseline is derived from rb_history, never written back
    /** {@link Sparkline} of the last 24 hours, or empty. */
    /** The price graph behind a placeholder, or an empty string when there is none yet. */
    public String graph(String placeholder) { return graphs.getOrDefault(placeholder, ""); }

    public void setGraphs(Map<String, String> graphs) { this.graphs = Map.copyOf(graphs); }

    public void setMidYesterday(double midYesterday) {
        if (midYesterday > 0) {
            this.midYesterday = midYesterday;
        }
    }
}
