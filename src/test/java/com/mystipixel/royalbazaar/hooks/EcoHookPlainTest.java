package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalcommon.hooks.RoyalItemsCheck;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// a vanilla listing must never buy a plugin item, yet an annotation-only tag must not block a sale
class EcoHookPlainTest {

    private static final NamespacedKey OWNER = new NamespacedKey("antidupepro", "adp_owner");
    private static final NamespacedKey CUSTOM = new NamespacedKey("someplugin", "item_id");

    private final RoyalItemsCheck items = mock(RoyalItemsCheck.class);

    private EcoHook hook() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            return new EcoHook(items);
        }
    }

    @Test
    void aVanillaListingTakesOnlyWhatIsPlain() {
        Material wheat = mock(Material.class);
        Material carrot = mock(Material.class);
        ItemStack plain = stack(wheat);
        ItemStack unbreakableOrRemodelled = stack(wheat);
        when(items.isPlain(plain)).thenReturn(true);
        EcoHook hook = hook();
        try (MockedStatic<Material> materials = mockStatic(Material.class)) {
            materials.when(() -> Material.matchMaterial("wheat")).thenReturn(wheat);
            materials.when(() -> Material.matchMaterial("carrot")).thenReturn(carrot);
            assertTrue(hook.matches("minecraft:wheat", plain));
            assertFalse(hook.matches("minecraft:wheat", unbreakableOrRemodelled));
            assertFalse(hook.matches("minecraft:carrot", plain));
        }
    }

    @Test
    void ignoredNamespacesReachTheCheck() {
        hook().setIgnoredDataNamespaces(Set.of("antidupepro"));
        verify(items).ignoreDataFrom(Set.of("antidupepro"));
    }

    // a RoyalItems-dressed stack is compared without its ignored marks
    @Test
    void onlyIgnoredDataIsRemovedBeforeTheDressedComparison() {
        PersistentDataContainer data = mock(PersistentDataContainer.class);
        when(data.getKeys()).thenReturn(Set.of(OWNER, CUSTOM));
        EcoHook.removeIgnoredData(data, Set.of("antidupepro"));
        verify(data).remove(OWNER);
        verify(data, never()).remove(CUSTOM);
    }

    private static ItemStack stack(Material type) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(type);
        return stack;
    }
}
