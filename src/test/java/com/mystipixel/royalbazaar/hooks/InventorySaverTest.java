package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalskyblock.api.RoyalSkyblockApi;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InventorySaverTest {

    private final Map<String, Plugin> installed = new HashMap<>();
    private final Player player = mock(Player.class);
    private final UUID id = UUID.randomUUID();
    private final InventorySaver saver = new InventorySaver(Logger.getLogger("InventorySaverTest"), installed::get);

    @BeforeEach
    void setup() {
        when(player.getUniqueId()).thenReturn(id);
        RoyalSkyblockApi.SAVED.clear();
        RoyalSkyblockApi.answer = true;
    }

    @AfterEach
    void cleanup() {
        RoyalSkyblockApi.SAVED.clear();
    }

    private void skyblock(boolean enabled) {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(enabled);
        installed.put(InventorySaver.SKYBLOCK, plugin);
    }

    @Test
    void withoutSkyblockTheVanillaFileIsSaved() {
        saver.save(player);
        verify(player).saveData();
        assertTrue(RoyalSkyblockApi.SAVED.isEmpty());
    }

    @Test
    void withSkyblockTheProfileIsSavedInsteadOfTheVanillaFile() {
        skyblock(true);
        saver.save(player);
        assertEquals(List.of(id), RoyalSkyblockApi.SAVED);
        verify(player, never()).saveData();
    }

    @Test
    void disabledSkyblockFallsBackToTheVanillaFile() {
        skyblock(false);
        saver.save(player);
        verify(player).saveData();
        assertTrue(RoyalSkyblockApi.SAVED.isEmpty());
    }

    @Test
    void skyblockThatCannotSaveThePlayerFallsBackToTheVanillaFile() {
        skyblock(true);
        RoyalSkyblockApi.answer = false;
        saver.save(player);
        assertEquals(List.of(id), RoyalSkyblockApi.SAVED);
        verify(player).saveData();
    }

    @Test
    void aFailingVanillaSaveDoesNotThrow() {
        doThrow(new IllegalStateException("disk full")).when(player).saveData();
        assertDoesNotThrow(() -> saver.save(player));
    }
}
