package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalcommon.hooks.VaultEconomy;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The server's Vault economy as the bazaar uses it. Main thread only. */
public class VaultHook {

    private final VaultEconomy economy;
    private final Logger logger;

    public VaultHook(Plugin plugin) {
        this(new VaultEconomy(plugin), plugin.getLogger());
    }

    VaultHook(VaultEconomy economy, Logger logger) {
        this.economy = economy;
        this.logger = logger;
    }

    public boolean isReady() {
        return economy.isReady();
    }

    public double balance(OfflinePlayer player) {
        return economy.isReady() ? economy.balance(player) : 0;
    }

    public boolean has(OfflinePlayer player, double amount) {
        return economy.isReady() && economy.has(player, amount);
    }

    /** {@code amount} as a player is charged it: rounded up to the digits the economy keeps. */
    public double charge(double amount) {
        return round(amount, RoundingMode.CEILING);
    }

    /**
     * {@code amount} as a player is paid it: rounded down to the digits the economy keeps, so buying one at a
     * time and selling in bulk never gains the rounding.
     */
    public double payout(double amount) {
        return round(amount, RoundingMode.FLOOR);
    }

    /** The least the economy can pay; a cent when it doesn't say. */
    public double smallestCoin() {
        int digits = economy.fractionalDigits();
        return digits < 0 ? 0.01 : Math.pow(10, -digits);
    }

    private double round(double amount, RoundingMode mode) {
        int digits = economy.fractionalDigits();
        if (digits < 0 || !Double.isFinite(amount)) {
            return amount;
        }
        // the first step drops double noise, so 12.300000000000001 isn't charged as 12.31
        return BigDecimal.valueOf(amount).setScale(digits + 6, RoundingMode.HALF_UP).setScale(digits, mode).doubleValue();
    }

    public boolean withdraw(OfflinePlayer player, double amount) {
        return settled("withdraw", player, -amount, () -> economy.withdraw(player, amount));
    }

    public boolean deposit(OfflinePlayer player, double amount) {
        return settled("deposit", player, amount, () -> economy.deposit(player, amount));
    }

    // An economy that throws may or may not have moved the money. The balance tells: treating a payment that
    // went through as refused would hand the items back as well. Rethrown when even that can't be told.
    private boolean settled(String what, OfflinePlayer player, double change, BooleanSupplier call) {
        double before = balanceOrNaN(player);
        try {
            return call.getAsBoolean();
        } catch (RuntimeException | LinkageError e) {
            double moved = balanceOrNaN(player) - before;
            boolean unchanged = Math.abs(moved) < Math.abs(change) / 2;
            boolean done = Math.abs(moved - change) < Math.abs(change) / 2;
            if (!unchanged && !done) {
                throw e;
            }
            logger.log(Level.WARNING, "The economy failed on a " + what + " of " + Math.abs(change) + " for "
                    + player.getName() + " (" + player.getUniqueId() + "); going by their balance, the money "
                    + (done ? "moved." : "did not move."), e);
            return done;
        }
    }

    private double balanceOrNaN(OfflinePlayer player) {
        try {
            return economy.balance(player);
        } catch (RuntimeException | LinkageError e) {
            return Double.NaN;
        }
    }

    /**
     * Format a bazaar price. Not the economy's own format: many print whole coins, which hides the
     * spread on cheap goods. Two decimals below 100, whole coins above.
     */
    public String formatPrice(double amount) {
        if (Math.abs(amount) < 100) {
            return String.format("%,.2f", amount);
        }
        return String.format("%,.0f", amount);
    }

    /** Format what a trade charges or pays: like {@link #formatPrice}, but never rounded to whole coins. */
    public String formatTotal(double amount) {
        double cents = Math.round(amount * 100) / 100.0;
        return Math.abs(cents) >= 100 && cents == Math.rint(cents)
                ? String.format("%,.0f", cents) : String.format("%,.2f", cents);
    }

    /** The economy's own text, with the decimals written out where it would hide them. */
    public String format(double amount) {
        return economy.format(Math.round(amount * 100) / 100.0);
    }
}
