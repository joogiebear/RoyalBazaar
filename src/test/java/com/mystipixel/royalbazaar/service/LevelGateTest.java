package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.hooks.LevelsHook;
import com.mystipixel.royalbazaar.message.MessageManager;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LevelGateTest {

    private final MessageManager messages = mock(MessageManager.class);
    private final Player player = mock(Player.class);

    private boolean allows(int needed, int level) {
        return new LevelGate(() -> needed, p -> level, messages).allows(player);
    }

    @Test
    void offByDefaultAndWithoutRoyalLevels() {
        assertTrue(allows(0, 0));
        assertTrue(allows(-3, LevelsHook.LOADING));
        assertTrue(allows(10, LevelsHook.ABSENT));
        verifyNoInteractions(messages);
    }

    @Test
    void belowTheLevelIsRefusedWithAReason() {
        assertTrue(allows(10, 10));
        assertFalse(allows(10, 9));
        verify(messages).send(eq(player), eq("level-too-low"), anyString(), eq(Map.of("level", "10", "current", "9")));
        assertFalse(allows(10, LevelsHook.LOADING));
        verify(messages).send(eq(player), eq("level-loading"), any());
    }

    @Test
    void adminsAreNeverKeptOut() {
        when(player.hasPermission("royalbazaar.admin")).thenReturn(true);
        assertTrue(allows(10, 0));
    }
}
