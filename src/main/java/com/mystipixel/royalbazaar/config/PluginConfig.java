package com.mystipixel.royalbazaar.config;

import com.mystipixel.royalcommon.config.MissingKeys;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;

/** Wraps {@code config.yml} and the {@code categories/} folder, writing the defaults on first run. */
public final class PluginConfig {

    private static final String[] DEFAULT_CATEGORIES = {"farming.yml", "mining.yml", "combat.yml", "oddities.yml", "woods_fishes.yml"};

    static final double MAX_SELL_TAX = 0.9;
    static final double DEFAULT_MIN_SPREAD = 0.5;

    private static final String MAYORS = "RoyalMayors";

    private final JavaPlugin plugin;
    private final ConfigFile config;
    private final YamlFiles files;

    /** @throws BadYamlException when config.yml can't be read; the plugin must not start on the defaults then */
    public PluginConfig(JavaPlugin plugin) throws BadYamlException {
        this.plugin = plugin;
        this.config = ConfigFile.of(plugin, "config.yml").build();
        this.files = new YamlFiles(plugin.getDataFolder(), plugin::getResource, plugin.getLogger());
        config.load();
        MissingKeys.in(config).applyAndLog();
        writeDefaultCategories();
    }

    /** Reads config.yml again. Returns what is wrong with it, the values from before then staying in use, or null. */
    public String reload() {
        return config.reload().problem();
    }

    public FileConfiguration yaml() {
        return config.yaml();
    }

    /** Reads the plugin's other YAML files. */
    public YamlFiles files() {
        return files;
    }

    public long tickIntervalTicks() {
        return Math.max(20L, config.yaml().getLong("engine.tick-interval-seconds", 60L) * 20L);
    }

    public long historyIntervalTicks() {
        return Math.max(20L, config.yaml().getLong("engine.history-interval-seconds", 300L) * 20L);
    }

    public long historyIntervalMs() {
        return historyIntervalTicks() * 50L;
    }

    public long tickIntervalMs() {
        return tickIntervalTicks() * 50L;
    }

    /** How often prices changed by another server are picked up. 0 or less turns the check off. */
    public long refreshTicks() {
        return Math.max(0L, config.yaml().getLong("storage.refresh-seconds", 5L) * 20L);
    }

    /** This server's name in the shared database; blank means a generated one kept in server-id.txt. */
    public String serverId() {
        return config.yaml().getString("storage.server-id", "");
    }

    /** Days of price history to keep. 0 or less disables pruning (keep everything). */
    public int historyRetentionDays() {
        return config.yaml().getInt("engine.history-retention-days", 30);
    }

    /** Days every snapshot is kept before the history is thinned to one point an hour. 0 or less never thins it. */
    public int fullHistoryDays() {
        return config.yaml().getInt("engine.history-full-days", 2);
    }

    public double emaAlpha() {
        return config.yaml().getDouble("engine.trend-ema-alpha", 0.2);
    }

    /** Category that {@code /bazaar} opens directly; null means the first configured category. */
    public String defaultCategory() {
        String id = config.yaml().getString("default-category", "");
        return id == null || id.isBlank() ? null : id;
    }

    /** Keep items EcoShop also trades inside EcoShop's buy/sell bracket (see CategoryConfig). */
    public boolean npcArbitrageGuard() {
        return config.yaml().getBoolean("trading.npc-arbitrage-guard", true);
    }

    /** Unlist items whose EcoShop prices leave no arbitrage-free range, instead of listing them unguarded. */
    public boolean skipNpcArbitrageConflicts() {
        return "skip".equals(npcArbitrageConflict());
    }

    // keep | skip; anything else is reported by ConfigValidator and treated as keep
    public String npcArbitrageConflict() {
        return config.yaml().getString("trading.npc-arbitrage-conflict", "keep").trim().toLowerCase(Locale.ROOT);
    }

    /**
     * {@code trading.min-spread-multiplier}: the lowest a RoyalMayors perk may cut a spread to, as a fraction
     * of it. In (0, 1]; zero, negative or unreadable falls back to 0.5 and above 1 to 1 (ConfigValidator warns).
     */
    public double minSpreadMultiplier() {
        return minSpreadMultiplier(config.yaml().getDouble("trading.min-spread-multiplier", DEFAULT_MIN_SPREAD));
    }

    static double minSpreadMultiplier(double raw) {
        if (!(raw > 0)) {
            return DEFAULT_MIN_SPREAD;
        }
        return Math.min(raw, 1.0);
    }

    /**
     * The multiplier categories are loaded with. Without RoyalMayors no perk can cut a spread, so this is 1
     * and the EcoShop guard stays exactly as configured; with it, the guard is built for the lowest spread.
     */
    public double guardSpreadMultiplier() {
        return mayorsInstalled() ? minSpreadMultiplier() : 1.0;
    }

    /** Whether RoyalMayors is on the server, enabled or not yet. */
    public static boolean mayorsInstalled() {
        return Bukkit.getPluginManager().getPlugin(MAYORS) != null;
    }

    /** How money is written in menus and messages, see {@link Currency}. */
    public String currency() {
        return config.yaml().getString("currency", Currency.DEFAULT);
    }

    /** How often the prices on open product and buy menus are updated. 0 or less turns that off. */
    public long menuRefreshTicks() {
        return Math.max(0L, config.yaml().getLong("gui.refresh-seconds", 2L) * 20L);
    }

    /** Largest quantity one buy may request. 0 or less means no limit. */
    public long maxOrder() {
        return config.yaml().getLong("trading.max-order", 2304L);
    }

    /** The RoyalLevels level a player needs to use the Bazaar. 0 or less means none. */
    public int minLevel() {
        return config.yaml().getInt("trading.min-level", 0);
    }

    /** Whether players can place buy and sell orders. Off in a config from before orders. */
    public boolean ordersEnabled() {
        return config.yaml().getBoolean("orders.enabled", false);
    }

    /** How many orders a player (with RoyalSkyblock: a profile) can have at once. */
    public int maxOpenOrders() {
        return Math.max(1, config.yaml().getInt("orders.max-open", 7));
    }

    /** The most items one order can be for. */
    public int maxOrderAmount() {
        return Math.clamp(config.yaml().getLong("orders.max-amount", 71_680L), 1, 1_000_000);
    }

    /** How long an order stays open, or null when it never ends by itself. */
    public Duration orderLifetime() {
        double days = config.yaml().getDouble("orders.expire-days", 7);
        return days > 0 ? Duration.ofMinutes(Math.max(1, Math.round(Math.min(days, 36_500) * 24 * 60))) : null;
    }

    /** How often open orders are compared with the prices. */
    public Duration orderCheckInterval() {
        return Duration.ofSeconds(Math.clamp(config.yaml().getLong("orders.check-seconds", 10L), 1, 3600));
    }

    /** {@code trading.sell-tax-percent} as a fraction, at most {@link #MAX_SELL_TAX}. */
    public double sellTax() {
        return sellTax(config.yaml().getDouble("trading.sell-tax-percent", 0));
    }

    static double sellTax(double percent) {
        return percent > 0 ? Math.min(percent / 100.0, MAX_SELL_TAX) : 0;
    }

    /** Whether "sell all" shows what it is about to sell and waits for a click. */
    public boolean sellAllConfirm() {
        return config.yaml().getBoolean("trading.sell-all.confirm", false);
    }

    /** Whether "sell all" also sells what is in the player's sacks (RoyalSacks). */
    public boolean sellAllIncludesSacks() {
        return config.yaml().getBoolean("trading.sell-all.include-sacks", false);
    }

    /** Whether "sell all" leaves the hotbar alone. */
    public boolean sellAllSkipsHotbar() {
        return config.yaml().getBoolean("trading.sell-all.skip-hotbar", false);
    }

    /** Data namespaces ignored when deciding whether a sold stack is the plain vanilla item. */
    public Set<String> ignoredDataNamespaces() {
        Set<String> namespaces = new HashSet<>();
        for (String namespace : config.yaml().getStringList("trading.ignored-data-namespaces")) {
            namespaces.add(namespace.trim().toLowerCase(Locale.ROOT));
        }
        return namespaces;
    }

    /** What to do when a buy can't fully fit in the player's inventory: refund | drop | partial. */
    public String inventoryFullPolicy() {
        return config.yaml().getString("trading.inventory-full", "refund").toLowerCase();
    }

    public ConfigurationSection storageSection() {
        ConfigurationSection s = config.yaml().getConfigurationSection("storage");
        return s != null ? s : config.yaml().createSection("storage");
    }

    /** Every {@code categories/*.yml}, ordered by {@code slot}. */
    public List<CategoryConfig> loadCategories() {
        List<CategoryConfig> out = new ArrayList<>();
        File dir = new File(plugin.getDataFolder(), "categories");
        File[] found = dir.listFiles((d, n) -> n.toLowerCase().endsWith(".yml"));
        if (found == null) {
            plugin.getLogger().warning("No categories/ folder found.");
            return out;
        }
        double minSpreadMultiplier = guardSpreadMultiplier();
        for (File file : found) {
            String id = file.getName().substring(0, file.getName().length() - 4);
            YamlConfiguration cfg = files.readOwn("categories/" + file.getName());
            if (cfg == null) {
                continue;
            }
            out.add(CategoryConfig.load(id, cfg, plugin.getLogger(), npcArbitrageGuard(),
                    skipNpcArbitrageConflicts(), minSpreadMultiplier));
        }
        out.sort((a, b) -> Integer.compare(a.slot(), b.slot()));
        return out;
    }

    /** How long a stopping server waits for trades in progress: past one lock wait, short of a hung shutdown. */
    public Duration shutdownWait(boolean mysql) {
        if (!mysql) {
            return Duration.ofSeconds(10);
        }
        int lockWait = yaml().getInt("storage.mysql.lock-wait-seconds", 10);
        return Duration.ofSeconds(Math.clamp(lockWait + 5L, 15, 60));
    }

    private void writeDefaultCategories() {
        File dir = new File(plugin.getDataFolder(), "categories");
        if (dir.exists()) {
            return; // never clobber user edits
        }
        if (!dir.mkdirs()) {
            plugin.getLogger().warning("Could not create categories/ folder.");
            return;
        }
        for (String name : DEFAULT_CATEGORIES) {
            copyResource("categories/" + name, new File(dir, name));
        }
    }

    private void copyResource(String resourcePath, File target) {
        try (InputStream in = plugin.getResource(resourcePath)) {
            if (in == null) {
                return;
            }
            StringBuilder sb = new StringBuilder();
            try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                char[] buf = new char[1024];
                int read;
                while ((read = reader.read(buf)) != -1) {
                    sb.append(buf, 0, read);
                }
            }
            java.nio.file.Files.writeString(target.toPath(), sb.toString());
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Failed writing default resource " + resourcePath, e);
        }
    }
}
