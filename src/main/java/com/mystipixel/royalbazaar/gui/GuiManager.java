package com.mystipixel.royalbazaar.gui;

import com.mystipixel.royalbazaar.config.CategoryConfig;
import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.gui.menu.ItemSpec;
import com.mystipixel.royalbazaar.gui.menu.MenuEffect;
import com.mystipixel.royalbazaar.gui.menu.MenuManager;
import com.mystipixel.royalbazaar.gui.menu.MenuSlot;
import com.mystipixel.royalbazaar.gui.menu.MenuTemplate;
import com.mystipixel.royalbazaar.hooks.EcoHook;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.OrderService;
import com.mystipixel.royalbazaar.service.SellSource;
import com.mystipixel.royalbazaar.util.ItemNames;
import com.mystipixel.royalbazaar.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Opens and renders the bazaar menus and tracks each viewer's {@link OpenView}. Rendering paints the
 * mask filler, places fixed {@code slots}, then pages entries into the mask's {@code 0} slots.
 */
public final class GuiManager {

    // enough to look back over without reading a busy player's whole month
    private static final int HISTORY_LENGTH = 200;

    private final MenuManager menus;
    private final MarketManager market;
    private final BazaarService service;
    private final OrderService orders;
    private final EcoHook eco;
    private final ItemNames itemNames;
    private final MessageManager messages;

    private boolean closed;
    private final Map<UUID, OpenView> views = new HashMap<>();

    /** How a menu that is already open is drawn again. */
    private enum Redraw { AFTER_ACTION, LIVE }

    // players whose open menu is being drawn again: painted into the same window, without its open sound
    private final Map<UUID, Redraw> refreshing = new HashMap<>();
    // Menus re-render after every trade. Keyed by the source text, so a reload that renames a category
    // or item simply misses; main thread only.
    private final Map<String, ItemSpec> railIcons = new HashMap<>();
    private final Map<String, String> normalizedNames = new HashMap<>();

    public GuiManager(MenuManager menus, MarketManager market, BazaarService service,
                      OrderService orders, EcoHook eco,
                      ItemNames itemNames, MessageManager messages) {
        this.menus = menus;
        this.itemNames = itemNames;
        this.messages = messages;
        this.market = market;
        this.service = service;
        this.orders = orders;
        this.eco = eco;
    }

    /** Opens nothing from now on. For onDisable: without the click listener a menu is a free chest. */
    public void close() {
        closed = true;
    }

    public OpenView viewOf(Player player) {
        return views.get(player.getUniqueId());
    }

    public void forget(Player player) {
        views.remove(player.getUniqueId());
    }

    /** Opens the configured default category, or the first one if it's unset or no longer exists. */
    public void openDefault(Player player) {
        String preferred = service.config().defaultCategory();
        if (preferred != null && market.category(preferred) != null) {
            openCategory(player, preferred, 1);
            return;
        }
        for (CategoryConfig cat : market.categories()) {
            openCategory(player, cat.id(), 1);
            return;
        }
        messages.send(player, "no-categories", "&cThe bazaar has no categories configured.");
    }

    /**
     * Whether {@code item}'s display name, id or a translated name contains {@code needle}, which must
     * already be {@link ItemNames#normalize normalised}.
     */
    public boolean matches(MarketItem item, String needle) {
        return normalizedNames.computeIfAbsent(item.displayName(), ItemNames::normalize).contains(needle)
                || item.id().toLowerCase(Locale.ROOT).contains(needle)
                || itemNames.translatedNameContains(item.id(), needle);
    }

    /**
     * Search results, rendered with the category template. Matches display name, id and translated
     * names from {@link ItemNames}, ignoring case and accents.
     */
    public void openSearch(Player player, String query, int page) {
        String needle = ItemNames.normalize(query);
        List<MarketItem> hits = new ArrayList<>();
        if (!needle.isEmpty()) {
            for (MarketItem item : market.all()) {
                if (matches(item, needle)) {
                    hits.add(item);
                }
            }
        }

        MenuTemplate tmpl = menus.get("bazaar_category");
        OpenView view = new OpenView("bazaar_search", null, null);
        view.setQuery(query);
        view.setPage(Math.max(1, page));

        Map<String, String> base = new HashMap<>();
        // count first, so a query that contains "{count}" is shown as typed
        Map<String, String> searchValues = new LinkedHashMap<>();
        searchValues.put("count", String.valueOf(hits.size()));
        searchValues.put("query", query);
        base.put("rbazaar_category",
                messages.format("gui.search-title", "Search: {query} ({count})", searchValues));
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(applyMap(tmpl.title(), base)));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, base);
        placeArrows(tmpl, inv, view);
        placeCategoryRail(tmpl, inv, view, null);
        paginateItems(tmpl, inv, view, player, hits);

        show(player, tmpl, inv, view);
    }

    public void openCategory(Player player, String categoryId, int page) {
        CategoryConfig cat = market.category(categoryId);
        if (cat == null) {
            return;
        }
        MenuTemplate tmpl = menus.get("bazaar_category");
        OpenView view = new OpenView("bazaar_category", categoryId, null);
        view.setPage(Math.max(1, page));

        Map<String, String> base = new HashMap<>();
        base.put("rbazaar_category", cat.displayName());
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(applyMap(tmpl.title(), base)));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, base);
        placeArrows(tmpl, inv, view);
        placeCategoryRail(tmpl, inv, view, cat.id());
        if (cat.hasGroups()) {
            paginateGroups(tmpl, inv, view, player, cat);
        } else {
            paginateItems(tmpl, inv, view, player, market.itemsIn(cat.id()));
        }

        show(player, tmpl, inv, view);
    }

    private void show(Player player, MenuTemplate tmpl, Inventory built, OpenView view) {
        if (closed) {
            return;
        }
        Redraw redraw = refreshing.get(player.getUniqueId());
        // a live update keeps the old title: a new one means a new window, which moves the cursor
        OpenView before = views.get(player.getUniqueId());
        boolean sameMenu = before != null && before.menuId().equals(view.menuId());
        if (redraw == null || !sameMenu || !BazaarMenuHolder.repaint(player.getOpenInventory().getTopInventory(), built,
                redraw == Redraw.AFTER_ACTION)) {
            player.openInventory(built);
        }
        if (!BazaarMenuHolder.isMenu(player.getOpenInventory().getTopInventory())) {
            forget(player);     // another plugin refused the menu
            return;
        }
        if (redraw == null) {
            playOpen(player, tmpl);
        }
        views.put(player.getUniqueId(), view);
    }

    private void playOpen(Player player, MenuTemplate tmpl) {
        MenuTemplate.SoundSpec spec = tmpl == null ? null : tmpl.sound("open");
        if (spec == null) {
            return;
        }
        try {
            player.playSound(player.getLocation(), spec.name(), spec.volume(), spec.pitch());
        } catch (Throwable ignored) {
            // bad sound key: never let it stop a menu opening
        }
    }

    public void openGroup(Player player, String categoryId, String groupId, int page) {
        CategoryConfig cat = market.category(categoryId);
        if (cat == null) {
            return;
        }
        CategoryConfig.Group group = cat.groups().stream()
                .filter(g -> g.id().equals(groupId))
                .findFirst().orElse(null);
        if (group == null) {
            openCategory(player, categoryId, 1); // stale or mistyped group, don't strand the player
            return;
        }
        MenuTemplate tmpl = menus.get("bazaar_group");
        OpenView view = new OpenView("bazaar_group", categoryId, groupId, null);
        view.setPage(Math.max(1, page));

        List<MarketItem> items = market.itemsInGroup(categoryId, groupId);
        Map<String, String> base = service.groupPlaceholders(cat, group, items);
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(applyMap(tmpl.title(), base)));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, base);
        placeArrows(tmpl, inv, view);
        paginateItems(tmpl, inv, view, player, items);

        show(player, tmpl, inv, view);
    }

    /** Instant-buy menu for one item: fixed quantities, "fill my inventory" and a custom amount. */
    public void openBuy(Player player, String itemId) {
        MarketItem item = itemId == null ? null : market.get(itemId);
        if (item == null) {
            return;
        }
        if (!item.tradeMode().allows(TradeSide.BUY)) {
            openProduct(player, itemId);   // e.g. refreshing a buy menu after a reload made the item sell-only
            return;
        }
        MenuTemplate tmpl = menus.get("bazaar_buy");
        if (tmpl == null) {
            openProduct(player, itemId);   // menu file missing, don't strand the player
            return;
        }
        OpenView view = new OpenView("bazaar_buy", item.categoryId(), itemId);
        Map<String, String> ph = service.placeholders(item, player);

        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(applyMap(tmpl.title(), ph)));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, ph);

        show(player, tmpl, inv, view);
    }

    /**
     * The screen that lists what a sell-all would sell, for {@code ids} (all of them, or a category's or
     * group's). Back leads to the group or category given. False when there is nothing to sell.
     */
    public boolean openSellAll(Player player, String scopeName, List<String> ids, SellSource source, String categoryId,
                               String groupId, int page) {
        MenuTemplate tmpl = menus.get("bazaar_sell_all");
        List<MarketItem> scope = ids.stream().map(market::get).filter(Objects::nonNull).toList();
        List<BazaarService.SellAllLine> plan = service.sellAllPlan(player, scope, source);
        if (plan.isEmpty()) {
            return false;
        }
        OpenView view = new OpenView("bazaar_sell_all", categoryId, groupId, null);
        view.setPage(Math.max(1, page));
        Map<String, Long> shown = new LinkedHashMap<>();
        Map<String, Long> shownStored = new LinkedHashMap<>();
        for (BazaarService.SellAllLine line : plan) {
            if (line.held() > 0) {
                shown.put(line.item().id(), line.held());
            }
            if (line.stored() > 0) {
                shownStored.put(line.item().id(), line.stored());
            }
        }
        view.setSellAll(new OpenView.SellAllScope(scopeName, ids, source, shown, shownStored));

        Map<String, String> ph = new HashMap<>();
        ph.put("rbazaar_sell_all_scope", scopeName);
        ph.put("rbazaar_sell_all_types", String.valueOf(plan.size()));
        ph.put("rbazaar_sell_all_units", String.format("%,d", plan.stream().mapToLong(BazaarService.SellAllLine::amount).sum()));
        ph.put("rbazaar_sell_all_total", service.formatTotal(plan.stream().mapToDouble(BazaarService.SellAllLine::value).sum()));
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(applyMap(tmpl.title(), ph)));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, ph);
        placeArrows(tmpl, inv, view);
        MenuTemplate.Content content = tmpl.content();
        if (content != null) {
            paginate(tmpl, inv, view, plan.size(), index -> -1, (index, slot) -> {
                BazaarService.SellAllLine line = plan.get(index);
                Map<String, String> item = service.placeholders(line.item(), player);
                // the hotbar may be left out, so not what the player holds in all
                item.put("rbazaar_held_amount", String.valueOf(line.amount()));
                item.put("rbazaar_sell_value_all", service.formatTotal(line.value()));
                inv.setItem(slot, content.template().build(eco, item, content.lore()));
            });
        }
        show(player, tmpl, inv, view);
        return true;
    }

    /** Reads the player's newest trades, then opens them unless the player has opened something else since. */
    public void openHistory(Player player) {
        OpenView from = viewOf(player);
        service.ownHistory(player, HISTORY_LENGTH).whenComplete((trades, failure) -> {
            if (failure != null) {
                messages.send(player, "history.failed", "&cCould not read your trades. Please try again.");
                return;
            }
            if (trades != null && nothingElse(player, from)) {
                openHistory(player, trades, 1);
            }
        });
    }

    // false once the player closed the menu they came from, or opened something else, while the database was read
    private boolean nothingElse(Player player, OpenView from) {
        boolean free = from == null ? player.getOpenInventory().getType() == InventoryType.CRAFTING
                || player.getOpenInventory().getType() == InventoryType.CREATIVE : viewOf(player) != null;
        return player.isOnline() && !player.isDead() && free;
    }

    /** Reads the player's orders, then opens them unless the player has opened something else since. */
    public void openOrders(Player player) {
        openOrders(player, 1, false);
    }

    /** Reads the orders again if the player still has them open, e.g. after collecting one. */
    public void refreshOrders(Player player) {
        OpenView open = viewOf(player);
        if (open != null && open.orders() != null) {
            openOrders(player, open.page(), true);
        }
    }

    private void openOrders(Player player, int page, boolean again) {
        OpenView from = viewOf(player);
        orders.list(player).thenAccept(found -> {
            OpenView now = viewOf(player);
            if (found == null || !nothingElse(player, from) || again && (now == null || now.orders() == null)) {
                return;
            }
            if (again) {
                refreshing.put(player.getUniqueId(), Redraw.AFTER_ACTION);
            }
            try {
                openOrders(player, found, page);
            } finally {
                refreshing.remove(player.getUniqueId());
            }
        });
    }

    void openOrders(Player player, List<Order> found, int page) {
        MenuTemplate tmpl = menus.get("bazaar_orders");
        OpenView view = new OpenView("bazaar_orders", null, null);
        view.setPage(Math.max(1, page));
        view.setOrders(found);
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(tmpl.title()));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, Map.of());
        placeArrows(tmpl, inv, view);
        MenuTemplate.Content content = tmpl.content();
        if (content != null) {
            paginate(tmpl, inv, view, found.size(), index -> -1, (index, slot) -> {
                Map<String, String> ph = orders.placeholders(found.get(index));
                inv.setItem(slot, content.template().build(eco, ph, content.lore()));
                view.bind(slot, resolveEffects(content.leftClick(), ph), resolveEffects(content.rightClick(), ph));
            });
        }
        show(player, tmpl, inv, view);
    }

    /** The screen that shows an order before it is placed. */
    public void openOrderConfirm(Player player, String itemId, OpenView.OrderDraft draft) {
        MarketItem item = market.get(itemId);
        if (item == null) {
            return;
        }
        MenuTemplate tmpl = menus.get("bazaar_order_confirm");
        OpenView view = new OpenView("bazaar_order_confirm", item.categoryId(), itemId);
        view.setDraft(draft);
        Map<String, String> ph = orders.draftPlaceholders(item, draft.side(), draft.amount(), draft.price(), player);
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(applyMap(tmpl.title(), ph)));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, ph);
        show(player, tmpl, inv, view);
    }

    void openHistory(Player player, List<BazaarDatabase.LoggedTrade> trades, int page) {
        MenuTemplate tmpl = menus.get("bazaar_history");
        OpenView view = new OpenView("bazaar_history", null, null);
        view.setPage(Math.max(1, page));
        view.setHistory(trades);
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(tmpl.title()));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, Map.of());
        placeArrows(tmpl, inv, view);
        MenuTemplate.Content content = tmpl.content();
        if (content != null) {
            paginate(tmpl, inv, view, trades.size(), index -> -1, (index, slot) -> {
                BazaarDatabase.LoggedTrade trade = trades.get(index);
                Map<String, String> ph = Map.of(
                        "rbazaar_item", trade.itemId(),
                        "rbazaar_item_display", service.displayName(trade.itemId()),
                        "rbazaar_history_side", service.sideName(trade.side()),
                        "rbazaar_history_amount", String.format("%,d", trade.quantity()),
                        "rbazaar_history_total", service.formatTotal(trade.total()),
                        "rbazaar_history_ago", service.ago(trade.ts()));
                inv.setItem(slot, content.template().build(eco, ph, content.lore()));
                view.bind(slot, resolveEffects(content.leftClick(), ph), resolveEffects(content.rightClick(), ph));
            });
        }
        show(player, tmpl, inv, view);
    }

    public void openProduct(Player player, String itemId) {
        MarketItem item = market.get(itemId);
        if (item == null) {
            return;
        }
        MenuTemplate tmpl = menus.get("bazaar_product");
        OpenView view = new OpenView("bazaar_product", item.categoryId(), itemId);
        Map<String, String> ph = service.placeholders(item, player);

        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(applyMap(tmpl.title(), ph)));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, ph);

        show(player, tmpl, inv, view);
    }

    /**
     * Market overview from in-memory state. The content slots are split into three equal runs in mask
     * order: risers, fallers, most traded.
     */
    public void openTrends(Player player) {
        MenuTemplate tmpl = menus.get("bazaar_trends");
        if (tmpl == null) {
            openDefault(player);                 // menu file missing, don't strand the player
            return;
        }
        OpenView view = new OpenView("bazaar_trends", null, null);
        Inventory inv = BazaarMenuHolder.create(tmpl.size(), Text.color(tmpl.title()));
        tmpl.applyFiller(inv);
        placeFixedSlots(tmpl, inv, view, Map.of());
        placeCategoryRail(tmpl, inv, view, null);

        MenuTemplate.Content content = tmpl.content();
        List<Integer> slots = tmpl.contentSlots();
        if (content != null && slots.size() >= 3) {
            int per = slots.size() / 3;
            renderTrendRun(inv, view, player, content, slots.subList(0, per), byDayChange(false));
            renderTrendRun(inv, view, player, content, slots.subList(per, 2 * per), byDayChange(true));
            renderTrendRun(inv, view, player, content, slots.subList(2 * per, 3 * per), byVolume());
        }

        show(player, tmpl, inv, view);
    }

    private void renderTrendRun(Inventory inv, OpenView view, Player player, MenuTemplate.Content content,
                                List<Integer> slots, List<MarketItem> items) {
        for (int i = 0; i < slots.size() && i < items.size(); i++) {
            MarketItem item = items.get(i);
            Map<String, String> ph = service.placeholders(item, player);
            inv.setItem(slots.get(i), content.template().build(eco, ph, content.lore()));
            view.bind(slots.get(i), resolveEffects(content.leftClick(), ph),
                    resolveEffects(content.rightClick(), ph));
        }
    }

    // biggest move first; flat items are left out
    private List<MarketItem> byDayChange(boolean falling) {
        List<MarketItem> out = new ArrayList<>();
        for (MarketItem item : market.all()) {
            double pct = dayChange(item);
            if (falling ? pct < 0 : pct > 0) {
                out.add(item);
            }
        }
        out.sort((a, b) -> falling
                ? Double.compare(dayChange(a), dayChange(b))
                : Double.compare(dayChange(b), dayChange(a)));
        return out;
    }

    private List<MarketItem> byVolume() {
        List<MarketItem> out = new ArrayList<>();
        for (MarketItem item : market.all()) {
            if (item.volume().bought24h() + item.volume().sold24h() > 0) {
                out.add(item);
            }
        }
        out.sort((a, b) -> Long.compare(
                b.volume().bought24h() + b.volume().sold24h(),
                a.volume().bought24h() + a.volume().sold24h()));
        return out;
    }

    private double dayChange(MarketItem item) {
        return item.midYesterday() <= 0 ? 0.0 : (item.mid() - item.midYesterday()) / item.midYesterday();
    }

    /** The group, category or default menu a view belongs under. */
    public void openParent(Player player, OpenView view) {
        if (view.categoryId() == null) {
            openDefault(player);
        } else if (view.groupId() != null) {
            openGroup(player, view.categoryId(), view.groupId(), 1);
        } else {
            openCategory(player, view.categoryId(), 1);
        }
    }

    /** Re-render whatever the player has open, e.g. after a trade moves prices. */
    public void refresh(Player player) {
        redraw(player, Redraw.AFTER_ACTION);
    }

    /** Brings the prices on every open product, buy and sell-all menu up to date. */
    public void refreshPrices() {
        for (Map.Entry<UUID, OpenView> open : List.copyOf(views.entrySet())) {
            Player player = Bukkit.getPlayer(open.getKey());
            if (player != null && !BazaarMenuHolder.isMenu(player.getOpenInventory().getTopInventory())) {
                forget(player);     // never open a menu over whatever they have open instead
            } else if (player != null && (open.getValue().itemId() != null || open.getValue().sellAll() != null)) {
                redraw(player, Redraw.LIVE);
            }
        }
    }

    private void redraw(Player player, Redraw how) {
        OpenView v = views.get(player.getUniqueId());
        if (v == null) {
            return;
        }
        refreshing.put(player.getUniqueId(), how);
        try {
            switch (v.menuId()) {
                case "bazaar_category" -> openCategory(player, v.categoryId(), v.page());
                case "bazaar_group" -> openGroup(player, v.categoryId(), v.groupId(), v.page());
                case "bazaar_product" -> openProduct(player, v.itemId());
                case "bazaar_buy" -> openBuy(player, v.itemId());
                case "bazaar_search" -> openSearch(player, v.query(), v.page());
                case "bazaar_trends" -> openTrends(player);
                case "bazaar_orders" -> openOrders(player, v.orders(), v.page());
                case "bazaar_order_confirm" -> openOrderConfirm(player, v.itemId(), v.draft());
                case "bazaar_history" -> openHistory(player, v.history(), v.page());
                case "bazaar_sell_all" -> {
                    if (!openSellAll(player, v.sellAll().name(), v.sellAll().ids(), v.sellAll().source(),
                            v.categoryId(), v.groupId(), v.page())) {
                        openParent(player, v);
                    }
                }
                default -> openDefault(player);
            }
        } finally {
            refreshing.remove(player.getUniqueId());
        }
    }

    private void placeCategoryRail(MenuTemplate tmpl, Inventory inv, OpenView view, String selectedId) {
        MenuTemplate.Rail rail = tmpl.rail();
        if (rail == null) {
            return;
        }
        int i = 0;
        for (CategoryConfig cat : market.categories()) {
            if (i >= rail.indices().size()) {
                break;
            }
            int index = rail.indices().get(i++);
            if (!inBounds(index, inv)) {
                continue;
            }
            boolean selected = cat.id().equalsIgnoreCase(selectedId);
            Map<String, String> ph = new HashMap<>();
            ph.put("rbazaar_category", cat.displayName());
            List<String> lore = new ArrayList<>();
            for (String line : rail.lore()) {
                lore.add(applyMap(line, ph));
            }
            if (selected) {
                lore.add(messages.get("gui.currently-viewing", "&aCurrently viewing"));
            }
            ItemStack icon = railIcons.computeIfAbsent(cat.icon() + " name:\"" + cat.displayName() + "\"", ItemSpec::parse)
                    .build(eco, ph, lore);
            if (selected && rail.glintSelected()) {
                ItemMeta meta = icon.getItemMeta();
                if (meta != null) {
                    meta.setEnchantmentGlintOverride(true);
                    icon.setItemMeta(meta);
                }
            }
            inv.setItem(index, icon);
            view.bind(index, List.of(new MenuEffect("open_menu",
                    Map.of("menu", "bazaar_category", "category", cat.id()))), List.of());
        }
    }

    private void placeFixedSlots(MenuTemplate tmpl, Inventory inv, OpenView view, Map<String, String> ph) {
        for (MenuSlot slot : tmpl.slots()) {
            if (slot.index() < 0 || slot.index() >= inv.getSize()) {
                continue;
            }
            List<MenuEffect> left = resolveEffects(slot.leftClick(), ph);
            List<MenuEffect> right = resolveEffects(slot.rightClick(), ph);
            if (forOrders(left, right) && !orders.enabled()) {
                continue;       // buttons for something that is turned off are not drawn
            }
            boolean disabled = tradeTurnedOff(left, right, view.itemId());
            ItemSpec spec = disabled && slot.disabledItem() != null ? slot.disabledItem() : slot.item();
            List<String> lore = disabled && slot.disabledLore() != null ? slot.disabledLore() : slot.lore();
            inv.setItem(slot.index(), spec.build(eco, ph, lore));
            // still bound: a click on a turned-off button is refused with a message by the dispatcher
            view.bind(slot.index(), left, right);
        }
    }

    private static boolean forOrders(List<MenuEffect> left, List<MenuEffect> right) {
        return Stream.concat(nullToEmpty(left).stream(), nullToEmpty(right).stream()).anyMatch(MenuEffect::forOrders);
    }

    // true when the slot trades and every trade on it is in a direction its item has turned off
    boolean tradeTurnedOff(List<MenuEffect> left, List<MenuEffect> right, String openItem) {
        boolean trades = false;
        for (List<MenuEffect> effects : List.of(nullToEmpty(left), nullToEmpty(right))) {
            for (MenuEffect effect : effects) {
                TradeSide side = effect.tradeSide();
                if (side == null) {
                    continue;
                }
                MarketItem item = market.get(effect.tradeItem(openItem));
                if (item == null || item.tradeMode().allows(side)) {
                    return false;
                }
                trades = true;
            }
        }
        return trades;
    }

    private static List<MenuEffect> nullToEmpty(List<MenuEffect> effects) {
        return effects == null ? List.of() : effects;
    }

    private void placeArrows(MenuTemplate tmpl, Inventory inv, OpenView view) {
        // forwards is placed by paginate, which knows whether a next page exists
        MenuTemplate.Arrow back = tmpl.backwards();
        if (back != null && back.enabled() && view.page() > 1 && inBounds(back.index(), inv)) {
            inv.setItem(back.index(), back.item().build(eco, Map.of(), List.of()));
            view.bind(back.index(), List.of(new MenuEffect("rbazaar_prev_page", Map.of())), null);
        }
    }

    private void paginateItems(MenuTemplate tmpl, Inventory inv, OpenView view, Player player,
                               List<MarketItem> items) {
        MenuTemplate.Content content = tmpl.content();
        List<Integer> slots = tmpl.contentSlots();
        if (content == null || slots.isEmpty()) {
            return;
        }
        paginate(tmpl, inv, view, items.size(), idx -> items.get(idx).pinnedSlot(), (idx, slot) -> {
            MarketItem item = items.get(idx);
            Map<String, String> ph = service.placeholders(item, player);
            inv.setItem(slot, content.template().build(eco, ph, content.lore()));
            view.bind(slot, resolveEffects(content.leftClick(), ph), resolveEffects(content.rightClick(), ph));
        });
    }

    // group icons, then any un-grouped items so they can't disappear from the category
    private void paginateGroups(MenuTemplate tmpl, Inventory inv, OpenView view, Player player,
                                CategoryConfig cat) {
        MenuTemplate.Content groupContent = tmpl.groupContent();
        MenuTemplate.Content content = tmpl.content();
        if (groupContent == null || tmpl.contentSlots().isEmpty()) {
            // no group-content template: fall back to a flat listing
            paginateItems(tmpl, inv, view, player, market.itemsIn(cat.id()));
            return;
        }
        List<CategoryConfig.Group> groups = cat.groups();
        List<MarketItem> loose = market.ungroupedItemsIn(cat.id());

        paginate(tmpl, inv, view, groups.size() + loose.size(),
                idx -> idx < groups.size() ? groups.get(idx).slot() : loose.get(idx - groups.size()).pinnedSlot(),
                (idx, slot) -> {
            if (idx < groups.size()) {
                CategoryConfig.Group group = groups.get(idx);
                Map<String, String> ph = service.groupPlaceholders(
                        cat, group, market.itemsInGroup(cat.id(), group.id()));
                inv.setItem(slot, groupContent.template().build(eco, ph, groupContent.lore()));
                view.bind(slot, resolveEffects(groupContent.leftClick(), ph),
                        resolveEffects(groupContent.rightClick(), ph));
            } else if (content != null) {
                MarketItem item = loose.get(idx - groups.size());
                Map<String, String> ph = service.placeholders(item, player);
                inv.setItem(slot, content.template().build(eco, ph, content.lore()));
                view.bind(slot, resolveEffects(content.leftClick(), ph), resolveEffects(content.rightClick(), ph));
            }
        });
    }

    // pinned entries (pinnedSlotOf != -1) go on page 1 at their slot, flowing ones fill the rest;
    // later pages have the whole grid. Shows the forwards arrow only when a next page exists.
    private void paginate(MenuTemplate tmpl, Inventory inv, OpenView view, int total,
                          java.util.function.IntUnaryOperator pinnedSlotOf, SlotRenderer renderer) {
        List<Integer> slots = tmpl.contentSlots();
        if (slots.isEmpty()) {
            return;
        }

        List<Integer> pinned = new ArrayList<>();
        List<Integer> flowing = new ArrayList<>();
        Set<Integer> reserved = new HashSet<>();
        for (int i = 0; i < total; i++) {
            int pin = pinnedSlotOf.applyAsInt(i);
            if (pin >= 0 && inBounds(pin, inv)) {
                pinned.add(i);
                reserved.add(pin);
            } else {
                flowing.add(i);
            }
        }

        List<Integer> firstPageSlots = new ArrayList<>();
        for (int slot : slots) {
            if (!reserved.contains(slot)) {
                firstPageSlots.add(slot);
            }
        }

        int page = Math.max(1, view.page());
        if (page == 1) {
            for (int index : pinned) {
                renderer.render(index, pinnedSlotOf.applyAsInt(index));
            }
        }

        List<Integer> pageSlots = page == 1 ? firstPageSlots : slots;
        int from = page == 1 ? 0 : firstPageSlots.size() + (page - 2) * slots.size();
        for (int i = 0; i < pageSlots.size(); i++) {
            int idx = from + i;
            if (idx >= flowing.size()) {
                break;
            }
            renderer.render(flowing.get(idx), pageSlots.get(i));
        }

        int nextFrom = from + pageSlots.size();
        MenuTemplate.Arrow fwd = tmpl.forwards();
        if (fwd != null && fwd.enabled() && inBounds(fwd.index(), inv) && nextFrom < flowing.size()) {
            inv.setItem(fwd.index(), fwd.item().build(eco, Map.of(), List.of()));
            view.bind(fwd.index(), List.of(new MenuEffect("rbazaar_next_page", Map.of())), null);
        }
    }

    @FunctionalInterface
    private interface SlotRenderer {
        void render(int entryIndex, int slot);
    }

    // bake %placeholders% into effect args before binding, so buttons carry the concrete item id
    private List<MenuEffect> resolveEffects(List<MenuEffect> effects, Map<String, String> ph) {
        if (effects == null || effects.isEmpty()) {
            return effects;
        }
        List<MenuEffect> out = new java.util.ArrayList<>(effects.size());
        for (MenuEffect e : effects) {
            Map<String, Object> args = new HashMap<>(e.args());
            args.replaceAll((k, v) -> resolveValue(v, ph));
            out.add(new MenuEffect(e.id(), args));
        }
        return out;
    }

    private Object resolveValue(Object value, Map<String, String> ph) {
        if (!(value instanceof String s) || s.indexOf('%') < 0) {
            return value;
        }
        for (Map.Entry<String, String> e : ph.entrySet()) {
            s = s.replace("%" + e.getKey() + "%", e.getValue());
        }
        return s;
    }

    private boolean inBounds(int index, Inventory inv) {
        return index >= 0 && index < inv.getSize();
    }

    private String applyMap(String input, Map<String, String> ph) {
        String out = input == null ? "" : input;
        for (Map.Entry<String, String> e : ph.entrySet()) {
            out = out.replace("%" + e.getKey() + "%", e.getValue());
        }
        return out;
    }
}
