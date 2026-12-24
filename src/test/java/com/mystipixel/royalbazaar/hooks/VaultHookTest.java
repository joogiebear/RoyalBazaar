package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalcommon.hooks.VaultEconomy;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VaultHookTest {

    private final VaultEconomy economy = mock(VaultEconomy.class);
    private final OfflinePlayer player = mock(OfflinePlayer.class);
    private final VaultHook vault = new VaultHook(economy, Logger.getLogger("VaultHookTest"));

    @ParameterizedTest
    @CsvSource({"-1, 1.2345, 1.2345, 1.2345", "2, 1.231, 1.24, 1.23", "2, 12.300000000000001, 12.3, 12.3",
            "2, 12.299999999999999, 12.3, 12.3", "0, 0.4, 1, 0", "0, 7, 7, 7"})
    void chargesRoundUpAndPayoutsDown(int digits, double amount, double charge, double payout) {
        when(economy.fractionalDigits()).thenReturn(digits);
        assertEquals(charge, vault.charge(amount));
        assertEquals(payout, vault.payout(amount));
    }

    @Test
    void aThrowingDepositThatPaidNothingCountsAsRefused() {
        when(economy.balance(player)).thenReturn(50.0);
        when(economy.deposit(eq(player), anyDouble())).thenThrow(new IllegalStateException("not loaded"));
        assertFalse(vault.deposit(player, 10));
    }

    @Test
    void aThrowingDepositThatPaidCountsAsPaid() {
        when(economy.balance(player)).thenReturn(50.0, 60.0);
        when(economy.deposit(eq(player), anyDouble())).thenThrow(new IllegalStateException("listener failed"));
        assertTrue(vault.deposit(player, 10));
    }

    @Test
    void aThrowingWithdrawalIsJudgedByTheBalanceToo() {
        when(economy.balance(player)).thenReturn(50.0, 40.0);
        when(economy.withdraw(eq(player), anyDouble())).thenThrow(new IllegalStateException("listener failed"));
        assertTrue(vault.withdraw(player, 10));
    }

    @Test
    void anOutcomeTheBalanceCannotTellIsThrownOn() {
        when(economy.balance(player)).thenThrow(new IllegalStateException("not loaded"));
        when(economy.deposit(eq(player), anyDouble())).thenThrow(new IllegalStateException("not loaded"));
        assertThrows(IllegalStateException.class, () -> vault.deposit(player, 10));
    }

    @Test
    void totalsShowTheCentsThatPricesRoundAway() {
        assertEquals("273", vault.formatPrice(272.95));
        assertEquals("272.95", vault.formatTotal(272.95));
        assertEquals("1,234.50", vault.formatTotal(1234.5));
        assertEquals("900", vault.formatTotal(900));
        assertEquals("5.00", vault.formatTotal(5));
    }
}
