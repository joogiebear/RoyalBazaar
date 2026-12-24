package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.api.BazaarMarket;
import com.mystipixel.royalbazaar.config.CategoryConfig;
import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.gui.GuiManager;
import com.mystipixel.royalbazaar.gui.menu.ItemSpec;
import com.mystipixel.royalbazaar.hooks.EcoHook;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.PricingEngine;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.util.ItemNames;
import com.mystipixel.royalbazaar.market.TradeResult;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;

/**
 * The {@link BazaarMarket} API, and the admin tools behind {@code /bazaar admin} and {@code /bazaar reload}
 * that the command shares. Every change is written to the database and reaches other servers on their next
 * refresh.
 */
public final class BazaarMarketService implements BazaarMarket {

    public static final String PERMISSION = "royalbazaar.admin";
    private static final int FLOW_ITEMS = 10;
    public static final String USE = "royalbazaar.use";

    private final MessageManager messages;
    private final MarketManager market;
    private final BazaarService service;
    private final GuiManager gui;
    private final EcoHook eco;
    private final Supplier<List<String>> reload;

    public BazaarMarketService(MessageManager messages, MarketManager market, BazaarService service, GuiManager gui,
                              EcoHook eco, Supplier<List<String>> reload) {
        this.messages = messages;
        this.market = market;
        this.service = service;
        this.gui = gui;
        this.eco = eco;
        this.reload = reload;
    }

    @Override
    public List<Category> categories() {
        List<Category> out = new ArrayList<>();
        for (CategoryConfig cat : market.categories()) {
            out.add(new Category(cat.id(), cat.displayName(), icon(cat)));
        }
        return out;
    }

    @Override
    public List<Listing> listings() {
        List<Listing> out = new ArrayList<>();
        for (CategoryConfig cat : market.categories()) {
            for (MarketItem item : market.itemsIn(cat.id())) {
                out.add(listing(item));
            }
        }
        return out;
    }

    @Override
    public Listing listing(String id) {
        MarketItem item = market.get(id);
        return item == null ? null : listing(item);
    }

    @Override
    public boolean matches(String id, String query) {
        MarketItem item = market.get(id);
        String needle = ItemNames.normalize(query);
        return item != null && !needle.isEmpty() && gui.matches(item, needle);
    }

    @Override
    public int held(Player player, String id) {
        return market.get(id) == null ? 0 : service.held(player, id);
    }

    @Override
    public long room(Player player, String id) {
        return market.get(id) == null ? 0 : service.room(player, id);
    }

    @Override
    public double balance(Player player) {
        return service.balance(player);
    }

    @Override
    public double buyQuote(String id, long amount) {
        return service.buyQuote(id, amount);
    }

    @Override
    public double sellQuote(String id, long amount) {
        return service.sellQuote(id, amount);
    }

    @Override
    public long maxBuy(Player player, String id) {
        MarketItem item = market.get(id);
        return item == null || item.frozen() ? 0 : service.fillAmount(player, id);
    }

    @Override
    public CompletableFuture<Trade> buy(Player player, String id, long amount, double maxCost) {
        if (!mayTrade(player)) {
            return CompletableFuture.completedFuture(refused());
        }
        return service.buy(player, id, amount, new BazaarService.BuyTerms(1.0, maxCost, true))
                .thenApply(BazaarMarketService::trade);
    }

    @Override
    public CompletableFuture<Trade> sell(Player player, String id, long amount) {
        if (!mayTrade(player)) {
            return CompletableFuture.completedFuture(refused());
        }
        return service.sell(player, id, amount).thenApply(BazaarMarketService::trade);
    }

    @Override
    public CompletableFuture<SellAll> sellAll(Player player, Collection<String> ids) {
        if (!mayTrade(player)) {
            return CompletableFuture.completedFuture(new SellAll(0, 0, 0, 0, refused().message()));
        }
        List<MarketItem> scope = new ArrayList<>();
        for (String id : ids) {
            MarketItem item = market.get(id);
            if (item != null) {
                scope.add(item);
            }
        }
        return service.sellAll(player, scope).thenApply(BazaarMarketService::sellAll);
    }

    @Override
    public String idOf(ItemStack stack) {
        return service.listingOf(stack);
    }

    @Override
    public CompletableFuture<Trade> sellFrom(Player player, String id, long amount,
                                             LongFunction<CompletableFuture<Boolean>> take, LongConsumer giveBack) {
        if (take == null || giveBack == null) {
            throw new IllegalArgumentException("take and giveBack are required");
        }
        if (!mayTrade(player)) {
            return CompletableFuture.completedFuture(refused());
        }
        return service.sellFrom(player, id, amount, take, giveBack).thenApply(BazaarMarketService::trade);
    }

    @Override
    public CompletableFuture<SellAll> sellAllFrom(Player player, Map<String, Long> amounts,
                                                  BiFunction<String, Long, CompletableFuture<Boolean>> take,
                                                  BiConsumer<String, Long> giveBack) {
        if (amounts == null || take == null || giveBack == null) {
            throw new IllegalArgumentException("amounts, take and giveBack are required");
        }
        if (!mayTrade(player)) {
            return CompletableFuture.completedFuture(new SellAll(0, 0, 0, 0, refused().message()));
        }
        return service.sellAllFrom(player, amounts, take, giveBack).thenApply(BazaarMarketService::sellAll);
    }

    private static SellAll sellAll(BazaarService.SellAllResult result) {
        return new SellAll(result.distinctItems(), result.units(), result.proceeds(),
                result.blocked() + result.retry(),
                result.refusal() == null ? null : result.refusal().message(), result.skippedIds());
    }

    private static boolean mayTrade(Player player) {
        return player.hasPermission(USE);
    }

    private Trade refused() {
        return new Trade(false, 0, 0, messages.get("trade.reasons.no-permission", "You may not trade at the bazaar."));
    }

    private static Trade trade(TradeResult result) {
        return new Trade(result.ok(), result.filled(), result.total(), result.message());
    }

    @Override
    public CompletableFuture<Boolean> setPrice(CommandSender sender, String id, double price) {
        MarketItem item = item(sender, id);
        if (item == null) {
            return done(false);
        }
        if (!Double.isFinite(price) || price <= 0) {
            messages.send(sender, "admin-mid-positive", "&cThe mid must be a positive number.");
            return done(false);
        }
        double clamped = PricingEngine.clamp(price, item.floor(), item.ceiling());
        double old = item.mid();
        return service.setMid(item.id(), clamped).thenApply(row -> {
            if (missing(sender, item, row)) {
                return false;
            }
            Map<String, String> values = Map.of("item", item.id(), "old", fmt(old), "new", fmt(clamped));
            if (clamped != price) {
                messages.send(sender, "admin-set-clamped",
                        "&aSet &f{item}&a mid: &e{old} &7-> &e{new} &7(clamped to this item's floor/ceiling)",
                        values);
            } else {
                messages.send(sender, "admin-set", "&aSet &f{item}&a mid: &e{old} &7-> &e{new}", values);
            }
            return true;
        });
    }

    @Override
    public CompletableFuture<Boolean> resetPrice(CommandSender sender, String id) {
        MarketItem item = item(sender, id);
        if (item == null) {
            return done(false);
        }
        double old = item.mid();
        double base = item.curve().startingMid();
        return service.setMid(item.id(), base).thenApply(row -> {
            if (missing(sender, item, row)) {
                return false;
            }
            messages.send(sender, "admin-reset", "&aReset &f{item}&a to its base price: &e{old} &7-> &e{new}",
                    Map.of("item", item.id(), "old", fmt(old), "new", fmt(base)));
            return true;
        });
    }

    @Override
    public CompletableFuture<Boolean> setFrozen(CommandSender sender, String id, boolean frozen) {
        MarketItem item = item(sender, id);
        if (item == null) {
            return done(false);
        }
        return service.setFrozen(item.id(), frozen).thenApply(row -> {
            if (missing(sender, item, row)) {
                return false;
            }
            if (frozen) {
                messages.send(sender, "admin-freeze",
                        "&eFroze &f{item}&e on every server: trades refused, price held until you unfreeze it.",
                        Map.of("item", item.id()));
            } else {
                messages.send(sender, "admin-unfreeze", "&aUnfroze &f{item}&a: trading and reversion resumed.",
                        Map.of("item", item.id()));
            }
            return true;
        });
    }

    /**
     * {@code /bazaar admin flow}: how many coins the bazaar created and removed in the last 24 hours, for one
     * item or, with a null id, in all and for the items that created the most.
     */
    public void flow(CommandSender sender, String id) {
        MarketItem item = id == null ? null : item(sender, id);
        if (id == null ? !allowed(sender) : item == null) {
            return;
        }
        service.flowSince(System.currentTimeMillis() - 24L * 60 * 60 * 1000).whenComplete((flow, failure) -> {
            if (failure != null) {
                messages.send(sender, "admin-flow-failed", "&cCould not read the trades. The console says why.");
                return;
            }
            if (item != null) {
                flowItem(sender, item.id(), flow.getOrDefault(item.id(), BazaarDatabase.Flow.NONE));
                return;
            }
            messages.send(sender, "admin-flow-total",
                    "&eLast 24 hours: &7players sold &f{sold} &7for &f{paid}&7 and bought &f{bought} &7for &f{charged}&7. Coins created: &e{net}",
                    flowValues("", flow.values().stream().reduce(BazaarDatabase.Flow.NONE, BazaarDatabase.Flow::plus)));
            flow.entrySet().stream()
                    .filter(entry -> entry.getValue().net() > 0)
                    .sorted(Comparator.comparingDouble(entry -> -entry.getValue().net()))
                    .limit(FLOW_ITEMS)
                    .forEach(entry -> flowItem(sender, entry.getKey(), entry.getValue()));
        });
    }

    private void flowItem(CommandSender sender, String id, BazaarDatabase.Flow flow) {
        messages.send(sender, "admin-flow-item",
                "&f{item}&7: sold &f{sold} &7for &f{paid}&7, bought &f{bought} &7for &f{charged}&7, coins created &e{net}",
                flowValues(id, flow));
    }

    private static Map<String, String> flowValues(String id, BazaarDatabase.Flow flow) {
        return Map.of(
                "item", id,
                "sold", String.format("%,d", flow.sold()),
                "paid", fmt(flow.paidToPlayers()),
                "bought", String.format("%,d", flow.bought()),
                "charged", fmt(flow.paidByPlayers()),
                "net", (flow.net() > 0 ? "+" : "") + fmt(flow.net()));
    }

    @Override
    public boolean reload(CommandSender sender) {
        if (!allowed(sender)) {
            return false;
        }
        List<String> problems = reload.get();
        for (String problem : problems) {
            messages.send(sender, "reload-failed", "&cNot reloaded: {problem}. The version from before stays in use.",
                    Map.of("problem", problem));
        }
        if (!problems.isEmpty()) {
            return false;
        }
        messages.send(sender, "reloaded", "&aRoyalBazaar reloaded.");
        return true;
    }

    /** False after telling the sender, when they lack {@link #PERMISSION}. */
    public boolean allowed(CommandSender sender) {
        if (sender.hasPermission(PERMISSION)) {
            return true;
        }
        messages.send(sender, "no-permission", "&cNo permission.");
        return false;
    }

    private Listing listing(MarketItem item) {
        return new Listing(
                item.id(),
                item.categoryId(),
                item.displayName(),
                eco.resolve(item.id(), 1),
                item.basePrice(),
                item.mid(),
                PricingEngine.buyPrice(item),
                PricingEngine.sellPrice(item),
                item.floor(),
                item.ceiling(),
                item.tradeMode().allows(TradeSide.BUY),
                item.tradeMode().allows(TradeSide.SELL),
                item.frozen());
    }

    private ItemStack icon(CategoryConfig cat) {
        try {
            return ItemSpec.parse(cat.icon()).build(eco, Map.of(), List.of());
        } catch (RuntimeException unbuildable) {
            return null;
        }
    }

    // the item after the permission check, or null once the sender has been told why not
    private MarketItem item(CommandSender sender, String id) {
        if (!allowed(sender)) {
            return null;
        }
        MarketItem item = market.lookup(id);
        if (item == null) {
            messages.send(sender, "unknown-item", "&cUnknown item: {item}", Map.of("item", String.valueOf(id)));
        }
        return item;
    }

    // the item was listed by a reload whose database row isn't written yet
    private boolean missing(CommandSender sender, MarketItem item, StateRow row) {
        if (row != null) {
            return false;
        }
        messages.send(sender, "admin-missing", "&cThe change to {item} was not saved. Try again in a moment.",
                Map.of("item", item.id()));
        return true;
    }

    private static CompletableFuture<Boolean> done(boolean value) {
        return CompletableFuture.completedFuture(value);
    }

    private static String fmt(double v) {
        return String.format("%,.2f", v);
    }
}
