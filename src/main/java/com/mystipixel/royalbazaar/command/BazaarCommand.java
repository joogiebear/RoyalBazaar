package com.mystipixel.royalbazaar.command;

import com.mystipixel.royalbazaar.RoyalBazaarPlugin;
import com.mystipixel.royalbazaar.api.BazaarMenu;
import com.mystipixel.royalbazaar.config.CategoryConfig;
import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.data.OrderMove;
import com.mystipixel.royalbazaar.data.TradeStore;
import com.mystipixel.royalbazaar.gui.EffectDispatcher;
import com.mystipixel.royalbazaar.gui.GuiManager;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.PricingEngine;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.service.BazaarMarketService;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.OrderService;
import com.mystipixel.royalbazaar.service.SellSource;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.util.StringUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** {@code /bazaar [<category>|reload|price|sellall|history|orders|order|admin]}. */
public final class BazaarCommand implements CommandExecutor, TabCompleter {

    private static final int HISTORY_LINES = 10;

    private final RoyalBazaarPlugin plugin;
    private final GuiManager gui;
    private final MarketManager market;
    private final BazaarService service;
    private final OrderService orders;
    private final BazaarMarketService admin;
    private final ProfileCommands profileCommands;
    private Predicate<Player> mayOpen = player -> true;

    public BazaarCommand(RoyalBazaarPlugin plugin, GuiManager gui, MarketManager market, BazaarService service,
                         OrderService orders, BazaarMarketService admin, ProfileCommands profileCommands) {
        this.plugin = plugin;
        this.gui = gui;
        this.market = market;
        this.service = service;
        this.orders = orders;
        this.admin = admin;
        this.profileCommands = profileCommands;
    }

    /** Asked before the bazaar opens; whoever refuses tells the player why. */
    public void mayOpen(Predicate<Player> mayOpen) {
        this.mayOpen = mayOpen;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        // every way into the bazaar goes through this command, so royalbazaar.use is checked here
        if (!sender.hasPermission("royalbazaar.use") && !sender.hasPermission("royalbazaar.admin")) {
            plugin.messages().send(sender, "no-permission", "&cNo permission.");
            return true;
        }
        if (args.length == 0) {
            if (sender instanceof Player player) {
                openShop(player, null);
            } else {
                plugin.messages().send(sender, "players-only", "Only players can open the bazaar.");
            }
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "reload" -> admin.reload(sender);
            case "price" -> {
                if (args.length < 2) {
                    plugin.messages().send(sender, "price-usage", "&cUsage: /bazaar price <item>");
                    return true;
                }
                MarketItem item = market.lookup(args[1]);
                if (item == null) {
                    plugin.messages().send(sender, "unknown-item", "&cUnknown item: {item}",
                            Map.of("item", args[1]));
                    return true;
                }
                plugin.messages().send(sender, "price-line",
                        "&e{item}&7: buy &a${buy} &7sell &e${sell} &7(mid {mid})",
                        Map.of(
                                "item", item.id(),
                                "buy", item.tradeMode().allows(TradeSide.BUY)
                                        ? fmt(PricingEngine.buyPrice(item)) : service.unavailablePrice(),
                                "sell", item.tradeMode().allows(TradeSide.SELL)
                                        ? fmt(PricingEngine.sellPrice(item)) : service.unavailablePrice(),
                                "mid", fmt(item.mid())));
            }
            case "sellall" -> sellAll(sender, args);
            case "history" -> {
                if (sender instanceof Player player) {
                    // its buttons lead into the rest of the bazaar
                    if (mayOpen.test(player)) {
                        gui.openHistory(player);
                    }
                } else {
                    plugin.messages().send(sender, "players-only", "Only players can open the bazaar.");
                }
            }
            // at any level and also with orders turned off, so nobody is kept from their own items and coins
            case "orders" -> {
                if (sender instanceof Player player) {
                    gui.openOrders(player);
                } else {
                    plugin.messages().send(sender, "players-only", "Only players can open the bazaar.");
                }
            }
            case "order" -> order(sender, args);
            case "admin" -> admin(sender, args);
            default -> {
                if (sender instanceof Player player) {
                    // /bazaar <category id or alias>; anything else opens the default category and says so
                    CategoryConfig named = market.categoryNamed(args[0]);
                    if (named == null) {
                        plugin.messages().send(player, "category-not-found",
                                "&cNo category is called {category}. Opening the bazaar instead.",
                                Map.of("category", args[0]));
                    }
                    openShop(player, named);
                }
            }
        }
        return true;
    }

    // /bazaar sellall [category]: same sell path as the menu button (price impact, audit, EconGuard veto)
    private void sellAll(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "sell-all.players-only", "Only players can sell to the bazaar.");
            return;
        }
        if (!mayOpen.test(player)) {
            return;
        }
        Collection<MarketItem> scope;
        String what;
        SellSource source = service.sellAllSource();
        if (args.length >= 2) {
            CategoryConfig cat = market.category(args[1].toLowerCase());
            if (cat == null) {
                plugin.messages().send(sender, "unknown-category", "&cUnknown category: {category}",
                        Map.of("category", args[1]));
                return;
            }
            scope = market.itemsIn(cat.id());
            what = cat.displayName();
        } else {
            scope = market.all();
            what = EffectDispatcher.scopeName(plugin.messages(), source);
        }
        if (service.config().sellAllConfirm()) {
            String category = args.length >= 2 ? args[1].toLowerCase() : null;
            if (!gui.openSellAll(player, what, scope.stream().map(MarketItem::id).toList(), source, category,
                    null, 1)) {
                plugin.messages().send(player, "sell-all.nothing", "&eNothing in {scope} could be sold here.",
                        Map.of("scope", what));
            }
            return;
        }
        service.sellAll(player, scope, source).thenAccept(result ->
                EffectDispatcher.sendSellAllSummary(plugin.messages(), player, what, result));
    }

    // /bazaar order <buy|sell> <item> <amount> <price each>
    private void order(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "players-only", "Only players can open the bazaar.");
            return;
        }
        boolean buy = args.length == 5 && args[1].equalsIgnoreCase("buy");
        if (args.length != 5 || !buy && !args[1].equalsIgnoreCase("sell")) {
            plugin.messages().send(sender, "orders.usage", "&cUsage: /bazaar order <buy|sell> <item> <amount> <price for one>");
            return;
        }
        MarketItem item = market.lookup(args[2]);
        if (item == null) {
            plugin.messages().send(sender, "unknown-item", "&cUnknown item: {item}", Map.of("item", args[2]));
            return;
        }
        double amount = OrderService.typed(args[3]);
        double price = OrderService.typed(args[4]);
        if (amount != Math.rint(amount) || Double.isNaN(price)) {
            plugin.messages().send(sender, "not-a-number", "&cNot a number.");
            return;
        }
        orders.place(player, buy ? TradeSide.BUY : TradeSide.SELL, item.id(), (long) amount, price);
    }

    // /bazaar admin orders <player>
    private void playerOrders(CommandSender sender, String name) {
        Player online = plugin.getServer().getPlayerExact(name);
        OfflinePlayer who = online != null ? online : plugin.getServer().getOfflinePlayerIfCached(name);
        if (who == null) {
            plugin.messages().send(sender, "history.unknown-player", "&cNo player called {player} has been here.",
                    Map.of("player", name));
            return;
        }
        orders.inspect(who.getUniqueId()).whenComplete((found, failure) -> {
            if (failure != null) {
                plugin.messages().send(sender, "orders.admin.failed", "&cCould not read the orders. The console says why.");
                return;
            }
            if (found.getKey().isEmpty()) {
                plugin.messages().send(sender, "orders.admin.none", "&7{player} has no orders.", Map.of("player", name));
            }
            for (Order order : found.getKey()) {
                Map<String, String> shown = orders.placeholders(order);
                plugin.messages().send(sender, "orders.admin.line", "&e#{id} {side}&7: &f{filled}/{amount} {item} &7at &e${price}&7,"
                                + " to collect: &f{items} &7and &e${coins}&7. {status} &8{profile}",
                        Map.of("id", String.valueOf(order.id()), "side", shown.get("rbazaar_order_side"),
                                "filled", String.valueOf(order.filled()), "amount", String.valueOf(order.qty()),
                                "item", order.itemId(), "price", shown.get("rbazaar_order_price"),
                                "items", shown.get("rbazaar_order_items_ready"), "coins", shown.get("rbazaar_order_coins_ready"),
                                "status", shown.get("rbazaar_order_status"),
                                "profile", order.profile() == null ? "" : order.profile().toString()));
            }
            for (OrderMove move : found.getValue()) {
                plugin.messages().send(sender, "orders.admin.move-line", "&cHand-over {id} of order #{order} is open: &f{items} items"
                                + " &cand &e${coins} {direction}&c, purse before it &e${purse}&c, on {server}. {state}",
                        Map.of("id", move.id(), "order", String.valueOf(move.orderId()), "items", String.valueOf(move.items()),
                                "coins", fmt(move.coins()), "purse", fmt(move.purse()), "server", move.server(),
                                "state", move.held() ? plugin.messages().get("orders.admin.held", "Staff have to settle it.")
                                        : plugin.messages().get("orders.admin.waiting", "It settles by itself."),
                                "direction", move.place() ? plugin.messages().get("orders.admin.into", "into the order")
                                        : plugin.messages().get("orders.admin.out", "to the player")));
            }
        });
        service.checks(who.getUniqueId()).thenAccept(checks -> {
            for (TradeStore.Check check : checks) {
                plugin.messages().send(sender, "orders.admin.trade-line", "&cTrade {id}: &f{text}. &cSettle it with"
                                + " &f/bazaar admin order-settle {id} <done|undo>&c: done &e${done}&c, undo &e${undo} &cto the player.",
                        Map.of("id", check.id(), "text", check.text(), "done", fmt(check.ifDone()), "undo", fmt(check.ifNot())));
            }
        });
    }

    private void giveOrder(CommandSender sender, String typedId, String name) {
        Player to = plugin.getServer().getPlayerExact(name);
        if (to == null) {
            plugin.messages().send(sender, "orders.admin.not-online", "&c{player} is not online here.", Map.of("player", name));
            return;
        }
        try {
            orders.giveByStaff(sender, Long.parseLong(typedId), to);
        } catch (NumberFormatException e) {
            plugin.messages().send(sender, "not-a-number", "&cNot a number.");
        }
    }

    // the actions live in BazaarMarketService, shared with the BazaarMarket API
    private void admin(CommandSender sender, String[] args) {
        if (!admin.allowed(sender)) {
            return;
        }
        if (args.length == 1 && sender instanceof Player player && menu() != null && menu().openAdmin(player)) {
            return;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("flow")) {
            admin.flow(sender, args.length >= 3 ? args[2] : null);
            return;
        }
        if (args.length >= 3 && args[1].equalsIgnoreCase("history")) {
            history(sender, args[2], args.length >= 4 ? args[3] : "1");
            return;
        }
        if (args.length >= 3 && args[1].equalsIgnoreCase("orders")) {
            playerOrders(sender, args[2]);
            return;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("order-settle")) {
            boolean confirm = args.length == 5 && args[4].equalsIgnoreCase("confirm");
            if ((args.length == 4 || confirm) && (args[3].equalsIgnoreCase("done") || args[3].equalsIgnoreCase("undo"))) {
                orders.settleByStaff(sender, args[2], args[3].equalsIgnoreCase("done"), confirm);
            } else {
                plugin.messages().send(sender, "orders.admin.settle-usage", "&cUsage: /bazaar admin order-settle <hand-over> <done|undo>");
            }
            return;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("order-give")) {
            if (args.length == 4) {
                giveOrder(sender, args[2], args[3]);
            } else {
                plugin.messages().send(sender, "orders.admin.give-usage", "&cUsage: /bazaar admin order-give <order> <player>");
            }
            return;
        }
        if (args.length >= 2 && profileCommands.run(sender, Arrays.copyOfRange(args, 1, args.length))) {
            return;
        }
        if (args.length < 3) {
            plugin.messages().send(sender, "admin-usage",
                    "&cUsage: /bazaar admin <set|freeze|unfreeze|reset|flow|history|orders|order-settle|order-give|old-data"
                            + "|skyblock-removed|hand-back> <item|player> [mid|page|profile]");
            return;
        }
        String item = args[2];
        switch (args[1].toLowerCase()) {
            case "set" -> {
                if (args.length < 4) {
                    plugin.messages().send(sender, "admin-set-usage",
                            "&cUsage: /bazaar admin set <item> <mid>");
                    return;
                }
                double mid;
                try {
                    mid = Double.parseDouble(args[3].replace(",", ""));
                } catch (NumberFormatException bad) {
                    plugin.messages().send(sender, "not-a-number", "&cNot a number.");
                    return;
                }
                admin.setPrice(sender, item, mid);
            }
            case "reset" -> admin.resetPrice(sender, item);
            case "freeze" -> admin.setFrozen(sender, item, true);
            case "unfreeze" -> admin.setFrozen(sender, item, false);
            default -> plugin.messages().send(sender, "admin-usage",
                    "&cUsage: /bazaar admin <set|freeze|unfreeze|reset|flow|history|orders|order-settle|order-give|old-data"
                            + "|skyblock-removed|hand-back> <item|player> [mid|page|profile]");
        }
    }

    // /bazaar admin history <player> [page]
    private void history(CommandSender sender, String name, String typedPage) {
        Player online = plugin.getServer().getPlayerExact(name);
        OfflinePlayer who = online != null ? online : plugin.getServer().getOfflinePlayerIfCached(name);
        if (who == null) {
            plugin.messages().send(sender, "history.unknown-player", "&cNo player called {player} has been here.",
                    Map.of("player", name));
            return;
        }
        int page;
        try {
            page = Math.clamp(Long.parseLong(typedPage), 1, 100_000);
        } catch (NumberFormatException e) {
            plugin.messages().send(sender, "not-a-number", "&cNot a number.");
            return;
        }
        // one more than shown tells whether there is a next page
        service.history(who.getUniqueId(), HISTORY_LINES + 1, (page - 1) * HISTORY_LINES).whenComplete((trades, failure) -> {
            if (failure != null) {
                plugin.messages().send(sender, "history.admin-failed", "&cCould not read the trades. The console says why.");
                return;
            }
            if (trades.isEmpty()) {
                plugin.messages().send(sender, "history.none", "&7No trades by {player} on page {page}.",
                        Map.of("player", name, "page", String.valueOf(page)));
                return;
            }
            plugin.messages().send(sender, "history.header", "&eTrades by {player}, page {page}:",
                    Map.of("player", name, "page", String.valueOf(page)));
            for (BazaarDatabase.LoggedTrade trade : trades.subList(0, Math.min(HISTORY_LINES, trades.size()))) {
                plugin.messages().send(sender, "history.line", "&7{ago}: {side} &f{amount} {item} &7for &e${total}",
                        Map.of("ago", service.ago(trade.ts()), "side", service.sideName(trade.side()),
                                "amount", String.valueOf(trade.quantity()), "item", trade.itemId(),
                                "total", fmt(trade.total())));
            }
            if (trades.size() > HISTORY_LINES) {
                plugin.messages().send(sender, "history.more", "&7More: /bazaar admin history {player} {page}",
                        Map.of("player", name, "page", String.valueOf(page + 1)));
            }
        });
    }

    // the menu another plugin registered first, else the Bazaar's own
    private void openShop(Player player, CategoryConfig category) {
        if (!mayOpen.test(player)) {
            return;
        }
        BazaarMenu menu = menu();
        if (menu != null && menu.open(player, category == null ? null : category.id())) {
            return;
        }
        if (category != null) {
            gui.openCategory(player, category.id(), 1);
        } else {
            gui.openDefault(player);
        }
    }

    private BazaarMenu menu() {
        return plugin.getServer().getServicesManager().load(BazaarMenu.class);
    }

    private String fmt(double v) {
        return String.format("%,.2f", v);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            if ("reload".startsWith(args[0].toLowerCase()) && sender.hasPermission("royalbazaar.admin")) {
                out.add("reload");
            }
            if ("admin".startsWith(args[0].toLowerCase()) && sender.hasPermission("royalbazaar.admin")) {
                out.add("admin");
            }
            if ("price".startsWith(args[0].toLowerCase())) {
                out.add("price");
            }
            if ("history".startsWith(args[0].toLowerCase())) {
                out.add("history");
            }
            if ("orders".startsWith(args[0].toLowerCase())) {
                out.add("orders");
            }
            if (orders.enabled() && "order".startsWith(args[0].toLowerCase())) {
                out.add("order");
            }
            if ("sellall".startsWith(args[0].toLowerCase())) {
                out.add("sellall");
            }
            // a category with aliases is offered by its aliases, otherwise by its id
            for (CategoryConfig cat : market.categories()) {
                for (String name : cat.aliases().isEmpty() ? List.of(cat.id()) : cat.aliases()) {
                    if (StringUtil.startsWithIgnoreCase(name, args[0])) {
                        out.add(name);
                    }
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("sellall")) {
            for (CategoryConfig cat : market.categories()) {
                if (cat.id().startsWith(args[1].toLowerCase())) {
                    out.add(cat.id());
                }
            }
        } else if (args[0].equalsIgnoreCase("order")) {
            if (args.length == 2) {
                for (String side : List.of("buy", "sell")) {
                    if (side.startsWith(args[1].toLowerCase())) {
                        out.add(side);
                    }
                }
            } else if (args.length == 3) {
                for (MarketItem item : market.all()) {
                    if (item.id().startsWith(args[2])) {
                        out.add(item.id());
                    }
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("price")) {
            for (MarketItem item : market.all()) {
                if (item.id().startsWith(args[1])) {
                    out.add(item.id());
                }
            }
        } else if (args[0].equalsIgnoreCase("admin") && sender.hasPermission("royalbazaar.admin")) {
            if (args.length == 2) {
                for (String verb : List.of("set", "freeze", "unfreeze", "reset", "flow", "history", "orders", "order-settle",
                        "order-give")) {
                    if (verb.startsWith(args[1].toLowerCase())) {
                        out.add(verb);
                    }
                }
                ProfileCommands.NAMES.stream().filter(name -> name.startsWith(args[1].toLowerCase())).forEach(out::add);
            } else if (args[1].equalsIgnoreCase("skyblock-removed")) {
                if (args.length == 3) {
                    out.add("confirm");
                }
            } else if (args.length == 3 && (args[1].equalsIgnoreCase("history") || args[1].equalsIgnoreCase("orders")
                            || args[1].equalsIgnoreCase("old-data") || args[1].equalsIgnoreCase("hand-back"))
                    || args.length == 4 && args[1].equalsIgnoreCase("order-give")) {
                return null;    // player names
            } else if (args.length == 4 && args[1].equalsIgnoreCase("order-settle")) {
                out.addAll(List.of("done", "undo"));
            } else if (args.length == 3 && !args[1].toLowerCase().startsWith("order-")) {
                for (MarketItem item : market.all()) {
                    if (item.id().startsWith(args[2])) {
                        out.add(item.id());
                    }
                }
            }
        }
        return out;
    }
}
