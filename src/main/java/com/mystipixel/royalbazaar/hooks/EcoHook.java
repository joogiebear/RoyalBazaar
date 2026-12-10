package com.mystipixel.royalbazaar.hooks;

import com.willfp.eco.core.items.Items;
import com.willfp.eco.core.items.TestableItem;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * Item resolution. A bazaar id is an eco lookup key ({@code minecraft:diamond},
 * {@code ecoitem:enchanted_cobblestone}). eco types are only touched behind the {@link #present} guard,
 * so without eco the JVM never links {@code com.willfp.*} and this works vanilla-only.
 */
public final class EcoHook {

    private final boolean present;
    private final Map<String, Optional<ItemStack>> componentItems = new ConcurrentHashMap<>();
    private final Map<String, Optional<Material>> vanillaMaterials = new ConcurrentHashMap<>();
    private volatile Set<String> ignoredDataNamespaces = Set.of();
    // RoyalItems' dressing of a plain vanilla stack; identity when RoyalItems is absent
    private final UnaryOperator<ItemStack> dress = new RoyalItemsBridge();

    public EcoHook() {
        this.present = Bukkit.getPluginManager().isPluginEnabled("eco");
    }

    public boolean isPresent() {
        return present;
    }

    /** Data namespaces that never make a stack non-plain (trading.ignored-data-namespaces). */
    public void setIgnoredDataNamespaces(Set<String> namespaces) {
        this.ignoredDataNamespaces = Set.copyOf(namespaces);
    }

    /** A fresh display stack for the id, or null if unknown. */
    public ItemStack resolve(String id, int amount) {
        if (id.contains("[")) {
            ItemStack template = componentItem(id);
            if (template == null) {
                return null;
            }
            ItemStack item = template.clone();
            item.setAmount(amount);
            return item;
        }
        // vanilla ids go straight to Bukkit: eco's lookup doesn't reliably resolve minecraft:
        Material vanilla = vanillaMaterial(id);
        if (vanilla != null) {
            return new ItemStack(vanilla, amount);
        }
        if (present) {
            try {
                TestableItem test = Items.lookup(id);
                ItemStack item = test.getItem();
                if (item != null && !item.getType().isAir()) {
                    item = item.clone();
                    item.setAmount(amount);
                    return item;
                }
            } catch (Throwable ignored) {
                // unknown id
            }
        }
        return null;
    }

    /** Vanilla ids match by material (plain stacks only), custom ids by eco. */
    public boolean matches(String id, ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return false;
        }
        if (id.contains("[")) {
            ItemStack template = componentItem(id);
            return template != null && stack.getType() == template.getType() && template.isSimilar(withoutIgnoredData(stack));
        }
        Material vanilla = vanillaMaterial(id);
        if (vanilla != null) {
            if (stack.getType() != vanilla || !(isPlain(stack, ignoredDataNamespaces) || isDressed(stack))) {
                return false;
            }
            // A custom eco item can sit on the same material (e.g. enchanted_wheat on WHEAT);
            // don't let it be sold as the plain vanilla item.
            if (present) {
                try {
                    if (Items.isCustomItem(stack)) {
                        return false;
                    }
                } catch (Throwable ignored) {
                    // treat as vanilla
                }
            }
            return true;
        }
        if (present) {
            try {
                return Items.lookup(id).matches(stack);
            } catch (Throwable ignored) {
                // unknown id
            }
        }
        return false;
    }

    // exactly RoyalItems' dressing of the plain material and nothing else: a renamed or enchanted stack isn't
    private boolean isDressed(ItemStack stack) {
        try {
            ItemStack dressed = dress.apply(new ItemStack(stack.getType()));
            return dressed != null && dressed.hasItemMeta() && withoutIgnoredData(stack).isSimilar(dressed);
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    // a vanilla listing prices the plain item, so sell must never take an enchanted, damaged,
    // renamed or plugin-tagged stack at that price
    static boolean isPlain(ItemStack stack, Set<String> ignoredDataNamespaces) {
        if (!stack.hasItemMeta()) {
            return true;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta.hasDisplayName() || meta.hasItemName() || meta.hasLore() || meta.hasEnchants()
                || meta.hasCustomModelData()
                || hasForeignData(meta.getPersistentDataContainer().getKeys(), ignoredDataNamespaces)) {
            return false;
        }
        if (meta instanceof Damageable damageable && damageable.hasDamage()) {
            return false;
        }
        if (meta instanceof EnchantmentStorageMeta storage && storage.hasStoredEnchants()) {
            return false;
        }
        if (meta instanceof ArmorMeta armor && armor.hasTrim()) {
            return false;
        }
        return !(meta instanceof BlockStateMeta blockState && blockState.hasBlockState());
    }

    // Tags that only annotate a stack (an anti-dupe ownership mark) leave the item what it is.
    static boolean hasForeignData(Set<NamespacedKey> keys, Set<String> ignoredDataNamespaces) {
        for (NamespacedKey key : keys) {
            if (!ignoredDataNamespaces.contains(key.getNamespace())) {
                return true;
            }
        }
        return false;
    }

    // the stack as compared with a listing: a copy without ignored data, or the stack itself
    private ItemStack withoutIgnoredData(ItemStack stack) {
        if (ignoredDataNamespaces.isEmpty() || !stack.hasItemMeta()) {
            return stack;
        }
        ItemStack copy = stack.clone();
        copy.editMeta(meta -> removeIgnoredData(meta.getPersistentDataContainer(), ignoredDataNamespaces));
        return copy;
    }

    static void removeIgnoredData(PersistentDataContainer data, Set<String> ignoredDataNamespaces) {
        for (NamespacedKey key : Set.copyOf(data.getKeys())) {
            if (ignoredDataNamespaces.contains(key.getNamespace())) {
                data.remove(key);
            }
        }
    }

    public int countHeld(Player player, String id) {
        if (id.contains("[")) {
            int total = 0;
            for (ItemStack stack : player.getInventory().getStorageContents()) {
                if (matches(id, stack)) {
                    total += stack.getAmount();
                }
            }
            return total;
        }
        Material vanilla = vanillaMaterial(id);
        TestableItem custom = vanilla == null ? customItem(id) : null;
        if (vanilla == null && custom == null) {
            return 0;
        }
        int total = 0;
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.getType().isAir()) {
                continue;
            }
            // cheap type check first: most slots hold something else
            if (vanilla != null ? stack.getType() == vanilla && matches(id, stack) : matchesCustom(custom, stack)) {
                total += stack.getAmount();
            }
        }
        return total;
    }

    // Paper parses the same item/component syntax as /give; never match only the material.
    private ItemStack componentItem(String id) {
        return componentItems.computeIfAbsent(id, input -> {
            try {
                ItemStack item = Bukkit.getItemFactory().createItemStack(input);
                return item.getType().isAir() ? Optional.empty() : Optional.of(item);
            } catch (IllegalArgumentException invalid) {
                // once per id: the result is cached, and a silent miss leaves a listing nobody can trade
                java.util.logging.Logger log = Bukkit.getLogger();
                if (log != null) {
                    log.warning("[RoyalBazaar] Item '" + input + "' is not valid /give syntax, so its listing"
                            + " cannot be traded: " + invalid.getMessage());
                }
                return Optional.empty();
            }
        }).orElse(null);
    }

    // looked up once per count rather than once per slot
    private TestableItem customItem(String id) {
        if (!present) {
            return null;
        }
        try {
            return Items.lookup(id);
        } catch (Throwable ignored) {
            return null; // unknown id
        }
    }

    private static boolean matchesCustom(TestableItem custom, ItemStack stack) {
        try {
            return custom.matches(stack);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // Material.matchMaterial upper-cases and runs two regex replaces; ids are few and fixed, so remember them
    private Material vanillaMaterial(String id) {
        return vanillaMaterials.computeIfAbsent(id, EcoHook::parseVanilla).orElse(null);
    }

    private static Optional<Material> parseVanilla(String id) {
        String raw = id;
        if (id.contains(":")) {
            String ns = id.substring(0, id.indexOf(':'));
            if (!ns.equalsIgnoreCase("minecraft")) {
                return Optional.empty(); // custom namespace, resolved via eco
            }
            raw = id.substring(id.indexOf(':') + 1);
        }
        Material material = Material.matchMaterial(raw);
        return (material != null && !material.isAir()) ? Optional.of(material) : Optional.empty();
    }
}
