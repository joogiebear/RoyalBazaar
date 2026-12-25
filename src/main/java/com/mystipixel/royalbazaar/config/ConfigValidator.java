package com.mystipixel.royalbazaar.config;

import com.mystipixel.royalbazaar.hooks.LevelsHook;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Set;

/** Warns about config values that would silently misbehave. Warn-only: {@link PluginConfig} applies the fallbacks. */
public final class ConfigValidator {

    private static final Set<String> INVENTORY_POLICIES = Set.of("refund", "drop", "partial");

    private final JavaPlugin plugin;
    private final PluginConfig config;

    public ConfigValidator(JavaPlugin plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    /** Everything, for the start. */
    public void validate() {
        validateSettings();
        if (config.loadCategories().isEmpty()) {
            warn("no categories/*.yml loaded; the bazaar will have nothing to trade.");
        }
    }

    /** Only {@code config.yml}, for a reload, which reads the categories itself. */
    public void validateSettings() {
        double alpha = config.emaAlpha();
        if (alpha <= 0 || alpha > 1) {
            warn("engine.trend-ema-alpha is " + alpha + "; expected a fraction in (0, 1] (e.g. 0.2). "
                    + "The trend arrow will misbehave.");
        }

        String policy = config.inventoryFullPolicy();
        if (!INVENTORY_POLICIES.contains(policy)) {
            warn("trading.inventory-full is '" + policy + "'; expected one of refund, drop, partial. "
                    + "Buys that overflow the inventory may not behave as intended.");
        }

        String conflict = config.npcArbitrageConflict();
        if (!conflict.equals("keep") && !conflict.equals("skip")) {
            warn("trading.npc-arbitrage-conflict is '" + conflict + "'; expected keep or skip. Using keep.");
        }

        double minSpread = config.yaml().getDouble("trading.min-spread-multiplier", 0.5);
        if (!(minSpread > 0)) {
            warn("trading.min-spread-multiplier is " + minSpread + "; it must be above 0 so trades always pay"
                    + " some spread. Using 0.5.");
        } else if (minSpread > 1) {
            warn("trading.min-spread-multiplier is " + minSpread + "; mayor perks only lower the spread, so"
                    + " the most is 1. Using 1.");
        }

        atLeastOne("orders.max-open", 7, Integer.MAX_VALUE);
        atLeastOne("orders.max-amount", 71_680, 1_000_000);
        atLeastOne("orders.check-seconds", 10, 3600);
        if (!(config.yaml().getDouble("orders.expire-days", 7) >= 0)) {
            warn("orders.expire-days is " + config.yaml().get("orders.expire-days") + "; expected a number of days, or 0"
                    + " for never. Using " + (config.orderLifetime() == null ? "never." : "7."));
        }

        if (config.minLevel() > 0 && !LevelsHook.installed()) {
            warn("trading.min-level is " + config.minLevel() + ", but RoyalLevels is not installed. It is ignored.");
        }

        double tax = config.yaml().getDouble("trading.sell-tax-percent", 0);
        if (!(tax >= 0 && tax <= 90)) {
            warn("trading.sell-tax-percent is " + tax + "; expected 0 to 90. Using "
                    + Math.round(config.sellTax() * 100) + ".");
        }

        if (config.yaml().isSet("engine.flush-interval-seconds")) {
            warn("engine.flush-interval-seconds is no longer used: every trade is saved as it happens. "
                    + "You can delete the line.");
        }
    }

    private void atLeastOne(String key, long fallback, long most) {
        long value = config.yaml().getLong(key, fallback);
        if (value < 1 || value > most) {
            warn(key + " is " + value + "; expected 1 to " + most + ". Using " + Math.clamp(value, 1L, most) + ".");
        }
    }

    private void warn(String message) {
        plugin.getLogger().warning("Config warning: " + message);
    }
}
