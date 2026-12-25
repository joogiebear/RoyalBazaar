package com.mystipixel.royalbazaar.gui.menu;

import com.mystipixel.royalbazaar.config.Currency;
import com.mystipixel.royalbazaar.config.YamlFiles;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Loads (and, on first run, writes out) every {@code gui/*.yml} template. Reloadable. */
public final class MenuManager {

    private final JavaPlugin plugin;
    private final YamlFiles files;
    private final Supplier<String> currency;
    private final StringBuilder text = new StringBuilder();
    private final Map<String, MenuTemplate> byId = new LinkedHashMap<>();

    public MenuManager(JavaPlugin plugin, YamlFiles files, Supplier<String> currency) {
        this.plugin = plugin;
        this.files = files;
        this.currency = currency;
        reload();
    }

    public void reload() {
        byId.clear();
        text.setLength(0);
        // no bazaar_main: /bazaar opens a category directly and the category rail is the navigation
        byId.put("bazaar_category", load("bazaar_category.yml", "&8Bazaar &7» &f%rbazaar_category%", 6));
        byId.put("bazaar_group", load("bazaar_group.yml", "&f%rbazaar_category% &7» &f%rbazaar_group_name%", 6));
        byId.put("bazaar_product", load("bazaar_product.yml", "&f%rbazaar_category% &7» &f%rbazaar_item_display%", 6));
        byId.put("bazaar_buy", load("bazaar_buy.yml", "&f%rbazaar_item_display% &7» &fInstant Buy", 3));
        byId.put("bazaar_sell_all", load("bazaar_sell_all.yml", "&fSell All &7» &f%rbazaar_sell_all_scope%", 6));
        byId.put("bazaar_history", load("bazaar_history.yml", "&fBazaar &7» &fYour Trades", 6));
        byId.put("bazaar_orders", load("bazaar_orders.yml", "&fBazaar &7» &fYour Orders", 6));
        byId.put("bazaar_order_confirm", load("bazaar_order_confirm.yml", "&f%rbazaar_item_display% &7» &fPlace Order", 3));
        byId.put("bazaar_trends", load("bazaar_trends.yml", "&8Bazaar &7» &fMarket Trends", 6));
    }

    private MenuTemplate load(String fileName, String defaultTitle, int defaultRows) {
        String path = "gui/" + fileName;
        if (!new File(plugin.getDataFolder(), path).exists()) {
            plugin.saveResource(path, false);
        }
        YamlConfiguration menu = Currency.apply(currency.get(), files.read(path));
        text.append(menu.saveToString());
        return MenuTemplate.load(menu, defaultTitle, defaultRows);
    }

    /** Whether any menu uses {@code placeholder}, for figures that are only worth reading when one does. */
    public boolean mention(String placeholder) {
        return text.indexOf(placeholder) >= 0;
    }

    public MenuTemplate get(String id) {
        return byId.get(id);
    }
}
