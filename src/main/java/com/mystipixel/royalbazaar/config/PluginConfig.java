package com.mystipixel.royalbazaar.config;

import com.mystipixel.royalbazaar.hooks.RoyalMayorsBridge;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;

/** Wraps {@code config.yml} and the {@code categories/} folder, writing the defaults on first run. */
public final class PluginConfig {

    private static final String[] DEFAULT_CATEGORIES = {"farming.yml", "mining.yml", "combat.yml", "oddities.yml", "woods_fishes.yml"};

    static final double DEFAULT_MIN_SPREAD = 0.5;

    private final JavaPlugin plugin;

    public PluginConfig(JavaPlugin plugin) {
        this.plugin = plugin;
        plugin.saveDefaultConfig();
        writeDefaultCategories();
    }

    public void reload() {
        plugin.reloadConfig();
    }

    public long tickIntervalTicks() {
        return Math.max(20L, plugin.getConfig().getLong("engine.tick-interval-seconds", 60L) * 20L);
    }

    public long historyIntervalTicks() {
        return Math.max(20L, plugin.getConfig().getLong("engine.history-interval-seconds", 300L) * 20L);
    }

    public long historyIntervalMs() {
        return historyIntervalTicks() * 50L;
    }

    public long tickIntervalMs() {
        return tickIntervalTicks() * 50L;
    }

    /** How often prices changed by another server are picked up. 0 or less turns the check off. */
    public long refreshTicks() {
        return Math.max(0L, plugin.getConfig().getLong("storage.refresh-seconds", 5L) * 20L);
    }

    /** This server's name in the shared database; blank means a generated one kept in server-id.txt. */
    public String serverId() {
        return plugin.getConfig().getString("storage.server-id", "");
    }

    /** Days of price history to keep. 0 or less disables pruning (keep everything). */
    public int historyRetentionDays() {
        return plugin.getConfig().getInt("engine.history-retention-days", 30);
    }

    public double emaAlpha() {
        return plugin.getConfig().getDouble("engine.trend-ema-alpha", 0.2);
    }

    /** Category that {@code /bazaar} opens directly; null means the first configured category. */
    public String defaultCategory() {
        String id = plugin.getConfig().getString("default-category", "");
        return id == null || id.isBlank() ? null : id;
    }

    /** Keep items EcoShop also trades inside EcoShop's buy/sell bracket (see CategoryConfig). */
    public boolean npcArbitrageGuard() {
        return plugin.getConfig().getBoolean("trading.npc-arbitrage-guard", true);
    }

    /** Unlist items whose EcoShop prices leave no arbitrage-free range, instead of listing them unguarded. */
    public boolean skipNpcArbitrageConflicts() {
        return "skip".equals(npcArbitrageConflict());
    }

    // keep | skip; anything else is reported by ConfigValidator and treated as keep
    public String npcArbitrageConflict() {
        return plugin.getConfig().getString("trading.npc-arbitrage-conflict", "keep").trim().toLowerCase(Locale.ROOT);
    }

    /**
     * {@code trading.min-spread-multiplier}: the lowest a RoyalMayors perk may cut a spread to, as a fraction
     * of it. In (0, 1]; zero, negative or unreadable falls back to 0.5 and above 1 to 1 (ConfigValidator warns).
     */
    public double minSpreadMultiplier() {
        return minSpreadMultiplier(plugin.getConfig().getDouble("trading.min-spread-multiplier", DEFAULT_MIN_SPREAD));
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
        return RoyalMayorsBridge.installed() ? minSpreadMultiplier() : 1.0;
    }

    /** Largest quantity one buy may request. 0 or less means no limit. */
    public long maxOrder() {
        return plugin.getConfig().getLong("trading.max-order", 2304L);
    }

    /** Data namespaces ignored when deciding whether a sold stack is the plain vanilla item. */
    public Set<String> ignoredDataNamespaces() {
        Set<String> namespaces = new HashSet<>();
        for (String namespace : plugin.getConfig().getStringList("trading.ignored-data-namespaces")) {
            namespaces.add(namespace.trim().toLowerCase(Locale.ROOT));
        }
        return namespaces;
    }

    /** What to do when a buy can't fully fit in the player's inventory: refund | drop | partial. */
    public String inventoryFullPolicy() {
        return plugin.getConfig().getString("trading.inventory-full", "refund").toLowerCase();
    }

    public ConfigurationSection storageSection() {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("storage");
        return s != null ? s : plugin.getConfig().createSection("storage");
    }

    /** Every {@code categories/*.yml}, ordered by {@code slot}. */
    public List<CategoryConfig> loadCategories() {
        List<CategoryConfig> out = new ArrayList<>();
        File dir = new File(plugin.getDataFolder(), "categories");
        File[] files = dir.listFiles((d, n) -> n.toLowerCase().endsWith(".yml"));
        if (files == null) {
            plugin.getLogger().warning("No categories/ folder found.");
            return out;
        }
        double minSpreadMultiplier = guardSpreadMultiplier();
        for (File file : files) {
            String id = file.getName().substring(0, file.getName().length() - 4);
            YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);
            out.add(CategoryConfig.load(id, cfg, plugin.getLogger(), npcArbitrageGuard(),
                    skipNpcArbitrageConflicts(), minSpreadMultiplier));
        }
        out.sort((a, b) -> Integer.compare(a.slot(), b.slot()));
        return out;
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
