package com.mystipixel.royalbazaar.gui;

import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.Order;
import com.mystipixel.royalbazaar.gui.menu.MenuEffect;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.service.SellSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-player state for the open bazaar inventory. Rebuilt on every open so click handlers never need
 * to be serialised onto the ItemStacks.
 */
public final class OpenView {

    private final String menuId;
    private final String categoryId;   // nullable
    private final String groupId;      // nullable (group menu)
    private final String itemId;       // nullable (product menu)
    private int page = 1;

    private final Map<Integer, List<MenuEffect>> leftHandlers = new HashMap<>();
    private final Map<Integer, List<MenuEffect>> rightHandlers = new HashMap<>();

    public OpenView(String menuId, String categoryId, String itemId) {
        this(menuId, categoryId, null, itemId);
    }

    public OpenView(String menuId, String categoryId, String groupId, String itemId) {
        this.menuId = menuId;
        this.categoryId = categoryId;
        this.groupId = groupId;
        this.itemId = itemId;
    }

    // search text when this view is a search result set, else null
    private String query;

    public String query() { return query; }

    public void setQuery(String query) { this.query = query; }

    private List<BazaarDatabase.LoggedTrade> history;

    /** The trades a history screen pages through, else null. */
    public List<BazaarDatabase.LoggedTrade> history() { return history; }

    public void setHistory(List<BazaarDatabase.LoggedTrade> history) { this.history = history; }

    private List<Order> orders;

    /** The orders an orders screen pages through, else null. */
    public List<Order> orders() { return orders; }

    public void setOrders(List<Order> orders) { this.orders = orders; }

    /** An order waiting for the player's click. */
    public record OrderDraft(TradeSide side, long amount, double price) {
    }

    private OrderDraft draft;

    public OrderDraft draft() { return draft; }

    public void setDraft(OrderDraft draft) { this.draft = draft; }

    /**
     * What a sell-all screen covers. {@code shown} and {@code shownStored} are what it listed from the inventory and
     * from sacks, item to amount: a click sells no more than that.
     */
    public record SellAllScope(String name, List<String> ids, SellSource source, Map<String, Long> shown,
                               Map<String, Long> shownStored) {
    }

    private SellAllScope sellAll;

    public SellAllScope sellAll() { return sellAll; }

    public void setSellAll(SellAllScope sellAll) { this.sellAll = sellAll; }

    public String menuId() { return menuId; }
    public String categoryId() { return categoryId; }
    public String groupId() { return groupId; }
    public String itemId() { return itemId; }
    public int page() { return page; }
    public void setPage(int page) { this.page = page; }

    public void bind(int slot, List<MenuEffect> left, List<MenuEffect> right) {
        if (left != null && !left.isEmpty()) {
            leftHandlers.put(slot, left);
        }
        if (right != null && !right.isEmpty()) {
            rightHandlers.put(slot, right);
        }
    }

    public void clearHandlers() {
        leftHandlers.clear();
        rightHandlers.clear();
    }

    public List<MenuEffect> left(int slot) {
        return leftHandlers.get(slot);
    }

    public List<MenuEffect> right(int slot) {
        return rightHandlers.get(slot);
    }
}
