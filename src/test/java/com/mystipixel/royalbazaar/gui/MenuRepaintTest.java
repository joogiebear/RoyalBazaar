package com.mystipixel.royalbazaar.gui;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MenuRepaintTest {

    private final ItemStack[] items = new ItemStack[27];

    private Inventory menu(int size, String title) {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            Inventory inventory = mock(Inventory.class);
            bukkit.when(() -> Bukkit.createInventory(any(InventoryHolder.class), eq(size), any(Component.class)))
                    .thenAnswer(call -> {
                        when(inventory.getHolder()).thenReturn(call.getArgument(0));
                        when(inventory.getSize()).thenReturn(size);
                        when(inventory.getContents()).thenReturn(items);
                        return inventory;
                    });
            return BazaarMenuHolder.create(size, Component.text(title));
        }
    }

    @Test
    void theSameMenuIsPaintedIntoTheOpenWindow() {
        Inventory open = menu(27, "Wheat");
        assertTrue(BazaarMenuHolder.repaint(open, menu(27, "Wheat"), true));
        verify(open).setContents(items);
    }

    @Test
    void aNewTitleNeedsANewWindowUnlessThePricesAreOnlyBeingUpdated() {
        Inventory open = menu(27, "Wheat 10");
        assertFalse(BazaarMenuHolder.repaint(open, menu(27, "Wheat 11"), true));
        assertTrue(BazaarMenuHolder.repaint(open, menu(27, "Wheat 11"), false));
    }

    @Test
    void anotherSizeOrAnotherPluginsWindowIsNeverPaintedInto() {
        assertFalse(BazaarMenuHolder.repaint(menu(27, "a"), menu(36, "a"), false));
        Inventory chest = mock(Inventory.class);
        when(chest.getSize()).thenReturn(27);
        assertFalse(BazaarMenuHolder.repaint(chest, menu(27, "a"), false));
        verify(chest, never()).setContents(any());
    }
}
