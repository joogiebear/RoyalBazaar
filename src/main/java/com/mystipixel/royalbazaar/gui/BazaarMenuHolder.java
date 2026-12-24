package com.mystipixel.royalbazaar.gui;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.jetbrains.annotations.NotNull;

/**
 * Marks an inventory as a bazaar menu. Click handling checks this, not only the per-player view map,
 * because the map can go stale and an untracked menu would otherwise act as a real chest.
 */
public final class BazaarMenuHolder implements InventoryHolder {

    private final Component title;
    private Inventory inventory;

    private BazaarMenuHolder(Component title) {
        this.title = title;
    }

    public static Inventory create(int size, Component title) {
        BazaarMenuHolder holder = new BazaarMenuHolder(title);
        holder.inventory = Bukkit.createInventory(holder, size, title);
        return holder.inventory;
    }

    public static boolean isMenu(Inventory inventory) {
        return inventory != null && inventory.getHolder() instanceof BazaarMenuHolder;
    }

    /**
     * Puts a freshly built menu into the one the player has open, so nothing closes and the cursor stays put.
     * False when it has to be opened instead: the size differs, or the title does and {@code sameTitle} is set.
     */
    static boolean repaint(Inventory open, Inventory built, boolean sameTitle) {
        if (!(open.getHolder() instanceof BazaarMenuHolder shown) || !(built.getHolder() instanceof BazaarMenuHolder next)
                || open.getSize() != built.getSize() || sameTitle && !shown.title.equals(next.title)) {
            return false;
        }
        open.setContents(built.getContents());
        return true;
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }
}
