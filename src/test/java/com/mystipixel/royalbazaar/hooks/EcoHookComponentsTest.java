package com.mystipixel.royalbazaar.hooks;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFactory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EcoHookComponentsTest {
    private static final String ID = "minecraft:potion[minecraft:potion_contents={potion:\"minecraft:healing\"}]";

    @Test
    void preservesComponentsOnPurchaseAndCountsOnlyMatchingStacks() {
        Material potionType = mock(Material.class);
        ItemFactory factory = mock(ItemFactory.class);
        PluginManager plugins = mock(PluginManager.class);
        ItemStack template = mock(ItemStack.class);
        ItemStack purchase = mock(ItemStack.class);
        ItemStack healing = mock(ItemStack.class);
        ItemStack otherPotion = mock(ItemStack.class);
        when(template.getType()).thenReturn(potionType);
        when(template.clone()).thenReturn(purchase);
        when(template.isSimilar(healing)).thenReturn(true);
        when(healing.getType()).thenReturn(potionType);
        when(otherPotion.getType()).thenReturn(potionType);
        when(healing.getAmount()).thenReturn(3);
        when(factory.createItemStack(ID)).thenReturn(template);
        Player player = mock(Player.class);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getStorageContents()).thenReturn(new ItemStack[]{healing, otherPotion, null});

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            bukkit.when(Bukkit::getItemFactory).thenReturn(factory);
            EcoHook hook = new EcoHook();
            assertSame(purchase, hook.resolve(ID, 2));
            verify(purchase).setAmount(2);
            verify(template, never()).setAmount(anyInt());
            assertTrue(hook.matches(ID, healing));
            assertFalse(hook.matches(ID, otherPotion));
            assertEquals(3, hook.countHeld(player, ID));
            verify(factory, times(1)).createItemStack(ID);
        }
    }

    @Test
    void invalidComponentsNeverFallBackToPlainMaterial() {
        Material potionType = mock(Material.class);
        ItemFactory factory = mock(ItemFactory.class);
        PluginManager plugins = mock(PluginManager.class);
        ItemStack potion = mock(ItemStack.class);
        when(potion.getType()).thenReturn(potionType);
        when(factory.createItemStack(ID)).thenThrow(new IllegalArgumentException("Invalid component"));
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            bukkit.when(Bukkit::getItemFactory).thenReturn(factory);
            EcoHook hook = new EcoHook();
            assertNull(hook.resolve(ID, 1));
            assertFalse(hook.matches(ID, potion));
        }
    }
}
