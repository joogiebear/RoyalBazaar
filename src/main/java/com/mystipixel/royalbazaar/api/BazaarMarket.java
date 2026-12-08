package com.mystipixel.royalbazaar.api;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * The Bazaar for another plugin's menus, registered with Bukkit's {@code ServicesManager} once the Bazaar is
 * ready: what is listed, a player's trades and the {@code /bazaar admin} tools. Only JDK and Bukkit types
 * cross it. Trades go through the same path as the Bazaar's own menus and check {@code royalbazaar.use};
 * admin actions check {@code royalbazaar.admin} and answer the sender with the command's messages. Call it
 * from the main thread; futures complete on it.
 */
public interface BazaarMarket {

    /** A category in its configured order. {@code name} keeps its {@code &} colour codes. */
    record Category(String id, String name, ItemStack icon) {
    }

    /**
     * One listed item as this server last read it. {@code name} is the configured display name with its
     * {@code &} codes, empty to use the item's own name; {@code icon} is null when the item can't be built.
     * {@code price} is the mid, {@code buy} and {@code sell} what players pay and get for one; {@code buys}
     * and {@code sells} say whether players may trade that side at all.
     */
    record Listing(String id, String category, String name, ItemStack icon, double base, double price,
                   double buy, double sell, double floor, double ceiling, boolean buys, boolean sells,
                   boolean frozen) {
    }

    /**
     * How a buy or sell ended. {@code amount} is how many moved and {@code total} the money paid or
     * received; on a refusal both are 0 and {@code message} is the reason, worded for the player.
     */
    record Trade(boolean ok, long amount, double total, String message) {
    }

    /**
     * What a sell-all did: {@code items} distinct items sold, {@code amount} units for {@code total};
     * {@code skipped} items held back (frozen, blocked, or the price moved). {@code message} is set only
     * when nothing could start, worded for the player.
     */
    record SellAll(int items, long amount, double total, int skipped, String message) {
    }

    List<Category> categories();

    /** Every listed item, category by category in configured order. */
    List<Listing> listings();

    /** The item with this exact id, or null when it is no longer listed. */
    Listing listing(String id);

    /** Whether the item's name, id or a translated name contains {@code query}, ignoring case and accents. */
    boolean matches(String id, String query);

    // -- A player's trades

    /** How many of the item the player carries, as a sell counts them. */
    int held(Player player, String id);

    /** How many more of the item fit in the player's inventory. */
    long room(Player player, String id);

    /** The player's balance in the economy the Bazaar charges. */
    double balance(Player player);

    /**
     * What buying {@code amount} costs right now, the price rising with quantity, or -1 when the Bazaar
     * refuses that buy whatever the player has: not listed, buying turned off, frozen, over the order limit.
     */
    double buyQuote(String id, long amount);

    /** What selling {@code amount} pays right now, or -1 when selling it is refused (not listed, off, frozen). */
    double sellQuote(String id, long amount);

    /** The most the player can buy at once: what fits, what they can afford and the order limit. */
    long maxBuy(Player player, String id);

    /**
     * Buys exactly {@code amount} into the player's inventory, or nothing: refused when it doesn't all fit,
     * or when the price at the moment of buying is above {@code maxCost} (pass the figure the player saw).
     */
    CompletableFuture<Trade> buy(Player player, String id, long amount, double maxCost);

    /** Sells {@code amount} from the player's inventory, or all they hold when they hold fewer. */
    CompletableFuture<Trade> sell(Player player, String id, long amount);

    /** Sells everything the player holds of these items, one after another. */
    CompletableFuture<SellAll> sellAll(Player player, Collection<String> ids);

    // -- Admin tools

    /**
     * Sets the item's mid on every server, held between its floor and ceiling. False when refused (no
     * permission, unknown item, not a positive number) or when its price isn't stored yet.
     */
    CompletableFuture<Boolean> setPrice(CommandSender sender, String id, double price);

    /** Puts the item back to its starting price. */
    CompletableFuture<Boolean> resetPrice(CommandSender sender, String id);

    /** Frozen: trades refused and price held on every server until unfrozen. */
    CompletableFuture<Boolean> setFrozen(CommandSender sender, String id, boolean frozen);

    /** Reloads config, categories and menus, like {@code /bazaar reload}. False without permission. */
    boolean reload(CommandSender sender);
}
