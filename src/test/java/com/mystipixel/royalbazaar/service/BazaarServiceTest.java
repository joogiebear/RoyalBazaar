package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.config.PluginConfig;
import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.hooks.*;
import com.mystipixel.royalbazaar.market.*;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.MainQueue;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

// provider failure tests drive the real service, inventory planning, pricing, a real SQLite database
// and the audit path; the test thread plays the main thread by draining the main queue
class BazaarServiceTest {
    private static final Logger LOG = Logger.getLogger("BazaarServiceTest");

    private final MarketManager market = mock(MarketManager.class);
    private final VaultHook vault = mock(VaultHook.class);
    private final EcoHook eco = mock(EcoHook.class);
    private final EconGuardHook guard = mock(EconGuardHook.class);
    private final Player player = mock(Player.class);
    private final PlayerInventory inventory = mock(PlayerInventory.class);
    private final PluginConfig config = mock(PluginConfig.class);
    private final MessageManager messages = mock(MessageManager.class);
    private final AtomicReference<ItemStack[]> storage = new AtomicReference<>();
    private final ItemMeta customMetadata = mock(ItemMeta.class);
    private final MarketItem item = new MarketItem("ecoitem:test", "test", null, "Custom item",
            100, 0.05, 1000, 0.01, 1, 1000, TradeMode.BOTH);
    private final MainQueue main = new MainQueue(task -> { }, LOG);
    private final Server server = mock(Server.class);
    private final SkyblockSave saver = mock(SkyblockSave.class);

    @TempDir
    Path dir;
    private BazaarDatabase database;
    private DbExecutor db;
    private BazaarService service;

    @BeforeEach
    void setup() throws SQLException {
        YamlConfiguration storageConfig = new YamlConfiguration();
        storageConfig.set("type", "SQLITE");
        database = new BazaarDatabase(dir.toFile(), storageConfig, LOG);
        database.init();
        database.seed(List.of(item.curve(), stoneBricks(TradeMode.BUY_ONLY).curve()));
        db = new DbExecutor("BazaarServiceTest", main, LOG);
        PriceRefresher prices = new PriceRefresher(market, database, db);
        service = new BazaarService(market, database, db, prices, vault, eco, guard, config, messages, LOG,
                id -> 1.0, saver);
        when(vault.charge(anyDouble())).thenAnswer(i -> i.getArgument(0));
        when(vault.payout(anyDouble())).thenAnswer(i -> i.getArgument(0));
        when(messages.get(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(market.get(item.id())).thenReturn(item);
        doAnswer(i -> {
            com.mystipixel.royalbazaar.market.StateRow row = i.getArgument(0);
            MarketItem listed = market.get(row.id());
            if (listed != null) listed.apply(row);
            return null;
        }).when(market).apply(any(com.mystipixel.royalbazaar.market.StateRow.class));
        when(player.getInventory()).thenReturn(inventory);
        UUID playerId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.getServer()).thenReturn(server);
        when(server.getPlayer(playerId)).thenReturn(player);
        // Storage arrays are copied, but their stacks are shared, just as a shallow snapshot can be.
        when(inventory.getStorageContents()).thenAnswer(i -> storage.get().clone());
        doAnswer(i -> { storage.set(i.getArgument(0)); return null; })
                .when(inventory).setStorageContents(any(ItemStack[].class));
        // returned items go into the first empty slot
        when(inventory.addItem(any(ItemStack[].class))).thenAnswer(i -> {
            ItemStack[] slots = storage.get();
            for (Object given : i.getArguments()) {
                for (int s = 0; s < slots.length; s++) {
                    if (slots[s] == null) {
                        slots[s] = (ItemStack) given;
                        break;
                    }
                }
            }
            return new HashMap<Integer, ItemStack>();
        });
        when(eco.matches(eq(item.id()), any())).thenAnswer(i -> {
            ItemStack stack = i.getArgument(1);
            return stack != null && stack.getItemMeta() == customMetadata;
        });
        when(eco.countHeld(player, item.id())).thenAnswer(i -> {
            int count = 0;
            for (ItemStack stack : storage.get()) {
                if (eco.matches(item.id(), stack)) count += stack.getAmount();
            }
            return count;
        });
        when(guard.allow(eq(player), eq(TradeSide.SELL), eq(item.id()), anyLong(), anyDouble()))
                .thenReturn(true);
        storage.set(new ItemStack[] { stack(5, customMetadata), stack(9, customMetadata),
                stack(3, mock(ItemMeta.class)), null });
    }

    @AfterEach
    void close() {
        main.finish(db, Duration.ofSeconds(5));
        database.close();
    }

    // runs main-thread callbacks until the future is done, as server ticks would
    private <T> T await(CompletableFuture<T> future) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!future.isDone()) {
            if (!main.drain()) {
                Thread.onSpinWait();
            }
            assertTrue(System.nanoTime() < deadline, "trade did not finish");
        }
        main.drain();
        return future.join();
    }

    private static MarketItem stoneBricks(TradeMode mode) {
        return new MarketItem("minecraft:stone_bricks", "test", null, "", 10, 0.05, 1000, 0.01, 1, 100, mode);
    }

    // Stateful stack doubles avoid booting Paper. clone preserves metadata and isolates quantity.
    private ItemStack stack(int amount, ItemMeta metadata) {
        ItemStack stack = mock(ItemStack.class);
        AtomicInteger count = new AtomicInteger(amount);
        when(stack.getAmount()).thenAnswer(i -> count.get());
        doAnswer(i -> { count.set(i.getArgument(0)); return null; }).when(stack).setAmount(anyInt());
        when(stack.getItemMeta()).thenReturn(metadata);
        when(stack.clone()).thenAnswer(i -> stack(count.get(), metadata));
        return stack;
    }

    private int heldCustom() {
        return eco.countHeld(player, item.id());
    }

    private double storedMid(String id) throws SQLException {
        return database.rows(List.of(id)).getFirst().mid();
    }

    private int loggedTrades() throws SQLException {
        try (Connection c = database.dataSource().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM rb_transactions")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void assertNoSaleRecorded() throws SQLException {
        assertEquals(100, item.mid(), 1e-9);
        assertEquals(100, storedMid(item.id()), 1e-9);
        assertEquals(0, loggedTrades());
        assertEquals(0, item.volume().sold24h());
        verify(guard, never()).observe(any(), any(), any(), anyString(), anyLong(), anyDouble());
    }

    @Test
    void rejectedPaymentReturnsTheItemsAndTakesTheSaleBackOutOfTheMarket() throws SQLException {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        TradeResult result = await(service.sell(player, item.id(), 8));
        assertEquals(TradeResult.Status.ERROR, result.status());
        assertEquals("Payment failed. Your items have been returned.", result.message());
        assertEquals(0, result.filled());
        assertEquals(14, heldCustom(), "the 8 taken come back");
        assertEquals(3, storage.get()[2].getAmount());
        for (ItemStack slot : storage.get()) {
            if (slot != null && slot != storage.get()[2]) {
                assertSame(customMetadata, slot.getItemMeta(), "returned stacks keep their metadata");
            }
        }
        assertNoSaleRecorded();
    }

    @Test
    void acceptedPaymentRemovesExactlyTheQuotedQuantityAndPreservesMetadata() throws SQLException {
        ItemStack[] before = storage.get().clone();
        double quote = PricingEngine.sellProceeds(item, 8);
        when(vault.deposit(player, quote)).thenAnswer(i -> {
            assertNull(storage.get()[0], "sold items are reserved during the provider call");
            assertEquals(6, storage.get()[1].getAmount());
            return true;
        });
        TradeResult result = await(service.sell(player, item.id(), 8));
        assertTrue(result.ok());
        assertEquals(8, result.filled());
        assertEquals(quote, result.total());
        assertNull(storage.get()[0]);
        assertEquals(6, storage.get()[1].getAmount());
        assertSame(customMetadata, storage.get()[1].getItemMeta());
        assertEquals(3, storage.get()[2].getAmount());
        assertSame(before[2].getItemMeta(), storage.get()[2].getItemMeta());
        assertEquals(8, item.volume().sold24h());
        assertTrue(item.mid() < 100);
        assertEquals(item.mid(), storedMid(item.id()), 1e-9, "the cache shows the price the database holds");
        assertEquals(1, loggedTrades());
        verify(vault).deposit(player, quote);
        verify(guard).observe(player, null, TradeSide.SELL, item.id(), 8, quote);
    }

    @Test
    void completedSaleSavesTheSellersInventory() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertTrue(await(service.sell(player, item.id(), 8)).ok());
        verify(saver).saveNowAsync(player.getUniqueId());
    }

    @Test
    void refusedSaleDoesNotSave() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        assertFalse(await(service.sell(player, item.id(), 8)).ok());
        verify(saver, never()).saveNowAsync(any());
    }

    @Test
    void sellAllSavesAfterEachSale() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        var result = await(service.sellAll(player, List.of(item)));
        assertEquals(1, result.distinctItems());
        verify(saver, times(1)).saveNowAsync(player.getUniqueId());
        // a later single sale still saves on its own
        storage.set(new ItemStack[] { stack(5, customMetadata), null, null });
        assertTrue(await(service.sell(player, item.id(), 5)).ok());
        verify(saver, times(2)).saveNowAsync(player.getUniqueId());
    }

    @Test
    void sellAllThatSoldNothingDoesNotSave() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        assertTrue(await(service.sellAll(player, List.of(item))).soldNothing());
        verify(saver, never()).saveNowAsync(any());
    }

    @Test
    void failedSellAllIsNotReportedAsSoldAndCanBeRetriedOnceProviderRecovers() throws SQLException {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false, true);
        var first = await(service.sellAll(player, List.of(item)));
        assertTrue(first.soldNothing());
        assertEquals(0, first.units());
        assertEquals(0, first.proceeds());
        assertNoSaleRecorded();
        var second = await(service.sellAll(player, List.of(item)));
        assertEquals(1, second.distinctItems());
        assertEquals(14, second.units());
        assertEquals(0, heldCustom());
        assertEquals(3, storage.get()[2].getAmount());
        assertEquals(14, item.volume().sold24h());
    }

    @Test
    void nonPositiveSaleAmountsNeverReachEconomyOrInventoryMutation() throws SQLException {
        assertEquals(TradeResult.Status.ERROR, await(service.sell(player, item.id(), 0)).status());
        assertEquals(TradeResult.Status.ERROR, await(service.sell(player, item.id(), -8)).status());
        verifyNoInteractions(vault);
        verify(inventory, never()).setStorageContents(any());
        assertNoSaleRecorded();
    }

    @Test
    void staleInventoryCountDoesNotPayForItemsThatCannotBeReserved() throws SQLException {
        doReturn(100).when(eco).countHeld(player, item.id());
        assertEquals(TradeResult.Status.INSUFFICIENT_ITEMS,
                await(service.sell(player, item.id(), 100)).status());
        verify(vault, never()).deposit(any(), anyDouble());
        verify(inventory, never()).setStorageContents(any());
        assertNoSaleRecorded();
    }

    @Test
    void exceptionIsNotTreatedAsAnExplicitRejectionOrAutomaticallyRetried() throws SQLException {
        // An exception may occur after a provider moved money. Do not return items automatically
        // and turn an unknown outcome into a duplicate; this path still needs manual reconciliation.
        when(vault.deposit(eq(player), anyDouble())).thenThrow(new IllegalStateException("unknown outcome"));
        TradeResult result = await(service.sell(player, item.id(), 8));
        assertEquals(TradeResult.Status.ERROR, result.status(), "logged and reported, not thrown at the menu");
        verify(vault).deposit(eq(player), anyDouble());
        verify(inventory, never()).addItem(any(ItemStack[].class));
        assertEquals(6, heldCustom());
        assertEquals(1, loggedTrades(), "the sale stays on record for reconciliation");
        verify(guard, never()).observe(any(), any(), any(), anyString(), anyLong(), anyDouble());
        // the player's busy slot is free again
        doReturn(true).when(vault).deposit(eq(player), anyDouble());
        assertTrue(await(service.sell(player, item.id(), 1)).ok());
    }

    @Test
    void failedAdminWriteAnswersWithNoRowInsteadOfFailing() {
        // admin menus reopen from this future; an exceptional one would skip them
        database.close();
        CompletableFuture<StateRow> price = service.setMid(item.id(), 5);
        CompletableFuture<StateRow> freeze = service.setFrozen(item.id(), true);
        assertNull(await(price));
        assertNull(await(freeze));
        assertFalse(price.isCompletedExceptionally());
        assertFalse(freeze.isCompletedExceptionally());
    }

    @Test
    void guardRejectionNeverChargesOrConsumesItems() throws SQLException {
        when(guard.allow(eq(player), eq(TradeSide.SELL), eq(item.id()), anyLong(), anyDouble()))
                .thenReturn(false);
        assertEquals(TradeResult.Status.REJECTED_BY_GUARD, await(service.sell(player, item.id(), 8)).status());
        verify(vault, never()).deposit(any(), anyDouble());
        verify(inventory, never()).setStorageContents(any());
        assertNoSaleRecorded();
    }

    @Test
    void cancelledPreTradeRefusesSilentlyBeforeAnythingMoves() throws SQLException {
        List<TradeSide> asked = new java.util.ArrayList<>();
        service.gate((p, side, id) -> {
            asked.add(side);
            return false;
        });
        TradeResult sale = await(service.sell(player, item.id(), 8));
        assertEquals(TradeResult.Status.CANCELLED, sale.status());
        assertEquals("", sale.message(), "the plugin that cancelled explains");
        assertEquals(14, heldCustom());
        var all = await(service.sellAll(player, List.of(item)));
        assertEquals(TradeResult.Status.CANCELLED, all.refusal().status());
        assertEquals(List.of(TradeSide.SELL, TradeSide.SELL), asked);
        verify(vault, never()).deposit(any(), anyDouble());
        assertNoSaleRecorded();
        // nothing was left holding the one-trade-at-a-time guard
        service.gate(TradeGate.OPEN);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertTrue(await(service.sell(player, item.id(), 8)).ok());
    }

    @Test
    void cancelledPreTradeRefusesABuyWithoutCharging() {
        readyToBuy(TradeMode.BOTH);
        service.gate((p, side, id) -> side != TradeSide.BUY);
        TradeResult result = await(service.buy(player, item.id(), 10));
        assertEquals(TradeResult.Status.CANCELLED, result.status());
        verify(vault, never()).withdraw(any(), anyDouble());
    }

    // -- selling from another plugin's storage

    private final List<Long> taken = new java.util.ArrayList<>();
    private final List<Long> returned = new java.util.ArrayList<>();

    private java.util.function.LongFunction<CompletableFuture<Boolean>> storage(boolean removes) {
        return n -> {
            taken.add(n);
            return CompletableFuture.completedFuture(removes);
        };
    }

    @Test
    void saleFromStorageTakesOncePaysAndLeavesTheInventoryAlone() throws SQLException {
        ItemStack[] before = storage.get().clone();
        double quote = PricingEngine.sellProceeds(item, 50);
        when(vault.deposit(player, quote)).thenReturn(true);
        TradeResult result = await(service.sellFrom(player, item.id(), 50, storage(true), returned::add));
        assertTrue(result.ok());
        assertEquals(50, result.filled());
        assertEquals(quote, result.total());
        assertEquals(List.of(50L), taken);
        assertTrue(returned.isEmpty());
        assertArrayEquals(before, storage.get(), "the inventory is not touched");
        assertEquals(1, loggedTrades());
        assertEquals(50, item.volume().sold24h());
        verify(guard).observe(player, null, TradeSide.SELL, item.id(), 50, quote);
    }

    @Test
    void storageThatCannotRemoveRefusesTheSaleWithNothingPaid() throws SQLException {
        TradeResult result = await(service.sellFrom(player, item.id(), 50, storage(false), returned::add));
        assertEquals(TradeResult.Status.INSUFFICIENT_ITEMS, result.status());
        assertTrue(returned.isEmpty(), "nothing was removed, so nothing goes back");
        verify(vault, never()).deposit(any(), anyDouble());
        assertNoSaleRecorded();
    }

    @Test
    void failedPaymentGivesTheItemsBackToStorageOnce() throws SQLException {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        TradeResult result = await(service.sellFrom(player, item.id(), 50, storage(true), returned::add));
        assertEquals(TradeResult.Status.ERROR, result.status());
        assertEquals(List.of(50L), returned);
        assertNoSaleRecorded();
    }

    @Test
    void storageThatThrowsSellsNothingAndGivesNothingBack() throws SQLException {
        TradeResult result = await(service.sellFrom(player, item.id(), 50,
                n -> { throw new IllegalStateException("sack database down"); }, returned::add));
        assertFalse(result.ok());
        assertTrue(returned.isEmpty());
        verify(vault, never()).deposit(any(), anyDouble());
        assertNoSaleRecorded();
        // the one-trade guard was released
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertTrue(await(service.sellFrom(player, item.id(), 5, storage(true), returned::add)).ok());
    }

    @Test
    void storageAnsweringLaterFromItsOwnThreadStillSellsOnTheMainThread() {
        when(vault.deposit(eq(player), anyDouble())).thenAnswer(i -> {
            assertEquals("main", Thread.currentThread().getName());
            return true;
        });
        String before = Thread.currentThread().getName();
        Thread.currentThread().setName("main");
        try {
            TradeResult result = await(service.sellFrom(player, item.id(), 50, n -> CompletableFuture.supplyAsync(
                    () -> true, CompletableFuture.delayedExecutor(30, java.util.concurrent.TimeUnit.MILLISECONDS)),
                    returned::add));
            assertTrue(result.ok());
        } finally {
            Thread.currentThread().setName(before);
        }
    }

    @Test
    void storageThatFailsLaterSellsNothing() throws SQLException {
        TradeResult result = await(service.sellFrom(player, item.id(), 50,
                n -> CompletableFuture.failedFuture(new IllegalStateException("rolled back")), returned::add));
        assertEquals(TradeResult.Status.INSUFFICIENT_ITEMS, result.status());
        assertTrue(returned.isEmpty());
        assertNoSaleRecorded();
    }

    @Test
    void storageThatNeverAnswersFreesThePlayerAndALateRemovalIsGivenBack() throws SQLException {
        service.storageTimeout(Duration.ofMillis(50));
        CompletableFuture<Boolean> removal = new CompletableFuture<>();
        assertFalse(await(service.sellFrom(player, item.id(), 50, n -> removal, returned::add)).ok());
        assertTrue(returned.isEmpty(), "nothing was removed yet");
        assertNoSaleRecorded();
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertTrue(await(service.sell(player, item.id(), 1)).ok(), "the player can trade again");

        removal.complete(true);
        main.drain();
        assertEquals(List.of(50L), returned);
    }

    @Test
    void aSecondSaleWhileTheStorageIsBusyNeverAsksIt() {
        CompletableFuture<Boolean> removal = new CompletableFuture<>();
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        var first = service.sellFrom(player, item.id(), 50, n -> removal, returned::add);
        assertEquals(TradeResult.Status.BUSY,
                await(service.sellFrom(player, item.id(), 50, storage(true), returned::add)).status());
        assertTrue(taken.isEmpty());
        removal.complete(true);
        assertTrue(await(first).ok());
    }

    @Test
    void refusedTradeAfterTheRemovalGivesTheItemsBackOnce() throws SQLException {
        database.setFrozen(item.id(), true);   // frozen on another server, not known here yet
        TradeResult result = await(service.sellFrom(player, item.id(), 50, storage(true), returned::add));
        assertFalse(result.ok());
        assertEquals(List.of(50L), returned);
        verify(vault, never()).deposit(any(), anyDouble());
        assertEquals(0, loggedTrades());
    }

    @Test
    void aGiveBackThatThrowsDoesNotHoldThePlayer() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false, true);
        assertFalse(await(service.sellFrom(player, item.id(), 50, storage(true),
                n -> { throw new IllegalStateException("sacks gone"); })).ok());
        assertTrue(await(service.sellFrom(player, item.id(), 5, storage(true), returned::add)).ok());
    }

    @Test
    void shutdownWaitsForARemovalAndPaysForIt() throws SQLException {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        var sale = service.sellFrom(player, item.id(), 50, n -> CompletableFuture.supplyAsync(() -> true,
                CompletableFuture.delayedExecutor(50, java.util.concurrent.TimeUnit.MILLISECONDS)), returned::add);
        service.close();
        service.finishStorageTakes(main::drain, Duration.ofSeconds(5));
        main.finish(db, Duration.ofSeconds(5));
        service.stopped();
        assertTrue(sale.join().ok());
        assertEquals(1, loggedTrades());
        assertTrue(returned.isEmpty());
    }

    @Test
    void aRemovalFinishedAfterShutdownIsGivenBack() throws SQLException {
        CompletableFuture<Boolean> removal = new CompletableFuture<>();
        var sale = service.sellFrom(player, item.id(), 50, n -> removal, returned::add);
        service.close();
        service.finishStorageTakes(main::drain, Duration.ofMillis(30));
        main.finish(db, Duration.ofSeconds(5));
        service.stopped();
        assertFalse(sale.join().ok());
        removal.complete(true);
        assertEquals(List.of(50L), returned);
        assertNoSaleRecorded();
    }

    @Test
    void cancelledPreTradeNeverTouchesTheStorage() {
        service.gate((p, side, id) -> false);
        TradeResult result = await(service.sellFrom(player, item.id(), 50, storage(true), returned::add));
        assertEquals(TradeResult.Status.CANCELLED, result.status());
        assertTrue(taken.isEmpty());
        var all = await(service.sellAllFrom(player, java.util.Map.of(item.id(), 50L), (id, n) -> {
            taken.add(n);
            return CompletableFuture.completedFuture(true);
        }, (id, n) -> returned.add(n)));
        assertEquals(TradeResult.Status.CANCELLED, all.refusal().status());
        assertTrue(taken.isEmpty());
    }

    @Test
    void storageRunSellsWhatItCanAndNamesTheRest() {
        MarketItem buyOnly = stoneBricks(TradeMode.BUY_ONLY);
        when(market.get(buyOnly.id())).thenReturn(buyOnly);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        java.util.Map<String, Long> amounts = new java.util.LinkedHashMap<>();
        amounts.put("unknown:thing", 10L);
        amounts.put(buyOnly.id(), 10L);
        amounts.put(item.id(), 30L);
        List<String> takenIds = new java.util.ArrayList<>();
        var result = await(service.sellAllFrom(player, amounts, (id, n) -> {
            takenIds.add(id + "x" + n);
            return CompletableFuture.completedFuture(true);
        }, (id, n) -> returned.add(n)));
        assertEquals(1, result.distinctItems());
        assertEquals(30, result.units());
        assertEquals(List.of(item.id() + "x30"), takenIds);
        assertEquals(List.of("unknown:thing", buyOnly.id()), result.skippedIds());
        assertTrue(returned.isEmpty());
    }

    @Test
    void buyOverTheOrderCapIsRefusedBeforeAnyMoneyMoves() {
        when(config.maxOrder()).thenReturn(64L);
        TradeResult result = await(service.buy(player, item.id(), 65));
        assertEquals(TradeResult.Status.ERROR, result.status());
        verifyNoInteractions(vault);
        assertEquals(100, item.mid());
    }

    @Test
    void buyOfAnItemThatNoLongerResolvesIsRefusedNotThrown() {
        when(guard.allow(any(), any(), anyString(), anyLong(), anyDouble())).thenReturn(true);
        when(eco.create(item.id(), 1)).thenReturn(null);
        TradeResult result = await(service.buy(player, item.id(), 5));
        assertEquals(TradeResult.Status.DISABLED, result.status());
        verifyNoInteractions(vault);
        assertEquals(100, item.mid());
        assertEquals(0, service.fillAmount(player, item.id()));
    }

    private MarketItem withMode(TradeMode mode) {
        MarketItem fresh = new MarketItem(item.id(), "test", null, "Custom item",
                100, 0.05, 1000, 0.01, 1, 1000, mode);
        when(market.get(item.id())).thenReturn(fresh);
        return fresh;
    }

    // a buyable item, an empty inventory and enough money
    private MarketItem readyToBuy(TradeMode mode) {
        MarketItem buyable = withMode(mode);
        storage.set(new ItemStack[4]);
        ItemStack prototype = mock(ItemStack.class);
        when(prototype.getMaxStackSize()).thenReturn(64);
        when(eco.resolve(eq(item.id()), anyInt())).thenReturn(prototype);
        when(eco.create(eq(item.id()), anyInt())).thenReturn(prototype);
        when(guard.allow(eq(player), eq(TradeSide.BUY), eq(item.id()), anyLong(), anyDouble())).thenReturn(true);
        when(vault.has(eq(player), anyDouble())).thenReturn(true);
        when(vault.withdraw(eq(player), anyDouble())).thenReturn(true);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        when(vault.balance(player)).thenReturn(1_000_000.0);
        return buyable;
    }

    @ParameterizedTest
    @EnumSource(value = TradeMode.class, names = {"BUY_ONLY", "SELL_ONLY"})
    void turnedOffDirectionIsRefusedBeforeAnythingMoves(TradeMode mode) throws SQLException {
        MarketItem fresh = withMode(mode);
        ItemStack[] before = storage.get().clone();
        for (long amount : new long[]{1, 64, Long.MAX_VALUE, 0, -1}) {
            TradeResult result = await(mode == TradeMode.BUY_ONLY
                    ? service.sell(player, item.id(), amount) : service.buy(player, item.id(), amount));
            assertEquals(TradeResult.Status.DISABLED, result.status());
            assertEquals(0, result.filled());
            assertEquals(mode == TradeMode.BUY_ONLY
                    ? "This item can't be sold here, only bought." : "This item can't be bought here, only sold.",
                    result.message());
        }
        assertEquals(100, fresh.mid());
        assertEquals(0, fresh.volume().bought24h());
        assertEquals(0, fresh.volume().sold24h());
        assertEquals(0, loggedTrades());
        assertArrayEquals(before, storage.get());
        verifyNoInteractions(vault, eco, guard, inventory);
    }

    @Test
    void refusalReasonComesFromMessages() {
        withMode(TradeMode.SELL_ONLY);
        when(messages.get(eq("trade.reasons.buy-disabled"), anyString())).thenReturn("Achat impossible");
        assertEquals("Achat impossible", await(service.buy(player, item.id(), 1)).message());
        assertEquals("Achat impossible", service.tradeModeRefusal(item.id(), TradeSide.BUY).message());
        assertNull(service.tradeModeRefusal(item.id(), TradeSide.SELL));
        assertNull(service.tradeModeRefusal("minecraft:not_listed", TradeSide.BUY));
        assertNull(service.tradeModeRefusal(null, TradeSide.BUY));
    }

    @Test
    void bothDirectionsStayOpenByDefault() {
        assertNull(service.tradeModeRefusal(item.id(), TradeSide.BUY));
        assertNull(service.tradeModeRefusal(item.id(), TradeSide.SELL));
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertTrue(await(service.sell(player, item.id(), 8)).ok());
    }

    @Test
    void fillOnASellOnlyItemIsZeroWithoutReadingBalanceOrInventory() {
        withMode(TradeMode.SELL_ONLY);
        assertEquals(0, service.fillAmount(player, item.id()));
        verifyNoInteractions(vault, eco, inventory);
    }

    @Test
    void sellAllSkipsBuyOnlyItemsEvenFromACollectionOlderThanTheReload() throws SQLException {
        withMode(TradeMode.BUY_ONLY);
        var result = await(service.sellAll(player, List.of(item)));   // item itself is still BOTH
        assertTrue(result.soldNothing());
        assertEquals(0, result.blocked(), "a buy-only item isn't a blocked sale, it isn't sellable at all");
        assertEquals(0, loggedTrades());
        verifyNoInteractions(vault, eco, guard, inventory);
    }

    @Test
    void sellAllStopsOnceThePlayerHasLeft() throws SQLException {
        when(server.getPlayer(player.getUniqueId())).thenReturn(null);
        var result = await(service.sellAll(player, List.of(item)));
        assertTrue(result.soldNothing());
        assertEquals(14, heldCustom());
        assertNoSaleRecorded();
        verifyNoInteractions(vault);
    }

    @Test
    void sellAllSellsTheSellableItemsAndLeavesBuyOnlyOnes() {
        MarketItem sellable = withMode(TradeMode.SELL_ONLY);
        MarketItem buyOnly = stoneBricks(TradeMode.BUY_ONLY);
        when(market.get(buyOnly.id())).thenReturn(buyOnly);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        var result = await(service.sellAll(player, List.of(buyOnly, item)));
        assertEquals(1, result.distinctItems());
        assertEquals(14, result.units());
        assertEquals(14, sellable.volume().sold24h());
        verify(eco, never()).countHeld(player, buyOnly.id());
        assertEquals(10, buyOnly.mid());
    }

    private void hotbar(int slots) {
        when(eco.countHeld(eq(player), eq(item.id()), anyInt())).thenAnswer(i -> {
            int count = 0;
            ItemStack[] all = storage.get();
            for (int slot = i.getArgument(2); slot < all.length; slot++) {
                if (eco.matches(item.id(), all[slot])) count += all[slot].getAmount();
            }
            return count;
        });
        ItemStack[] all = new ItemStack[36];
        all[0] = stack(slots, customMetadata);
        all[20] = stack(7, customMetadata);
        storage.set(all);
    }

    @Test
    void sellAllCanLeaveTheHotbarAloneWhileASingleSaleDoesNot() {
        when(config.sellAllSkipsHotbar()).thenReturn(true);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        hotbar(30);
        assertEquals(7, service.sellAllPlan(player, List.of(item)).getFirst().amount());
        assertEquals(7, await(service.sellAll(player, List.of(item))).units());
        assertEquals(30, storage.get()[0].getAmount());
        assertNull(storage.get()[20]);
        assertTrue(service.sellAllPlan(player, List.of(item)).isEmpty());
        assertEquals(30, await(service.sell(player, item.id(), Long.MAX_VALUE)).filled());
    }

    @Test
    void sellAllLeavesOutItemsMarkedInTheirCategory() {
        item.setInSellAll(false);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertTrue(service.sellAllPlan(player, List.of(item)).isEmpty());
        assertTrue(await(service.sellAll(player, List.of(item))).soldNothing());
        assertEquals(14, heldCustom());
        assertTrue(await(service.sell(player, item.id(), 14)).ok(), "selling it on its own still works");
    }

    @Test
    void aTaxedSalePaysAndQuotesTheTaxedPriceWithTheSellersPerk() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        MarketItem taxed = org.mockito.Mockito.spy(item);
        when(taxed.curve()).thenReturn(item.curve().withSellTax(0.2));
        when(taxed.curveFor(1.0, 0.5)).thenReturn(item.curve().withSellTax(0.1));
        when(market.get(item.id())).thenReturn(taxed);
        service.taxModifier(id -> 0.5);
        double untaxed = PricingEngine.sellProceeds(item, 14);
        assertEquals(untaxed * 0.8, service.sellQuote(item.id(), 14), 1e-9, "no player, no perk");
        TradeResult sold = await(service.sell(player, item.id(), 14));
        assertEquals(untaxed * 0.9, sold.total(), 1e-9);
        verify(vault).deposit(player, sold.total());
    }

    @Test
    void theSellAllPlanPricesWhatWouldBePaid() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        var line = service.sellAllPlan(player, List.of(item)).getFirst();
        assertEquals(14, line.amount());
        assertEquals(line.value(), await(service.sellAll(player, List.of(item))).proceeds(), 1e-9);
    }

    @Test
    void aFinishedTradeIsAnnouncedOnceAndAListenerCannotBreakIt() {
        List<String> heard = new ArrayList<>();
        service.onTrade((who, profile, side, id, amount, total) -> {
            heard.add(side + " " + id + " " + amount);
            throw new IllegalStateException("listener");
        });
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertTrue(await(service.sell(player, item.id(), 14)).ok());
        assertEquals(List.of("SELL " + item.id() + " 14"), heard);
    }

    @Test
    void aRefusedTradeIsNotAnnounced() {
        service.onTrade((who, profile, side, id, amount, total) -> fail("announced"));
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        assertFalse(await(service.sell(player, item.id(), 14)).ok());
    }

    @Test
    void buyOnlyItemBuysNormally() throws SQLException {
        MarketItem buyable = readyToBuy(TradeMode.BUY_ONLY);
        assertTrue(service.fillAmount(player, item.id()) > 0);
        double cost = PricingEngine.buyCost(buyable, 64);
        TradeResult result = await(service.buy(player, item.id(), 64));
        assertTrue(result.ok());
        assertEquals(cost, result.total());
        assertEquals(64, buyable.volume().bought24h());
        assertTrue(buyable.mid() > 100);
        assertEquals(buyable.mid(), storedMid(item.id()), 1e-9);
        verify(vault).withdraw(player, cost);
        verify(vault, never()).deposit(any(), anyDouble());
        verify(inventory).addItem(any(ItemStack[].class));
        verify(saver).saveNowAsync(player.getUniqueId());
    }

    @Test
    void buyAboveTheAgreedCostIsRefusedBeforeAnyMoneyMoves() throws SQLException {
        MarketItem buyable = readyToBuy(TradeMode.BOTH);
        double cost = PricingEngine.buyCost(buyable, 10);
        TradeResult result = await(service.buy(player, item.id(), 10,
                new BazaarService.BuyTerms(1.0, cost * 0.99, true)));
        assertEquals(TradeResult.Status.PRICE_MOVED, result.status());
        verify(vault, never()).withdraw(any(), anyDouble());
        assertEquals(100, buyable.mid(), 1e-9);
        assertEquals(0, loggedTrades());
    }

    @Test
    void buyAtExactlyTheQuotedCostGoesThrough() {
        MarketItem buyable = readyToBuy(TradeMode.BOTH);
        double quote = service.buyQuote(item.id(), 10);
        assertEquals(PricingEngine.buyCost(buyable, 10), quote);
        TradeResult result = await(service.buy(player, item.id(), 10, new BazaarService.BuyTerms(1.0, quote, true)));
        assertTrue(result.ok());
        verify(vault).withdraw(player, quote);
    }

    // an item whose spread a mayor perk may halve, and a service that reads the given perk
    private MarketItem mayorItem() {
        MarketItem fresh = new MarketItem(item.id(), "test", null, "Custom item",
                100, 0.05, 0.025, 1000, 0.01, 1, 1000, TradeMode.BOTH);
        when(market.get(item.id())).thenReturn(fresh);
        return fresh;
    }

    private BazaarService withModifier(double modifier) {
        return new BazaarService(market, database, db, new PriceRefresher(market, database, db), vault, eco,
                guard, config, messages, LOG, id -> modifier, saver);
    }

    @Test
    void mayorPerkLowersTheBuyChargeDownToTheMinimumSpread() throws SQLException {
        readyToBuy(TradeMode.BOTH);
        MarketItem mayor = mayorItem();
        double plain = PricingEngine.buyCost(mayor, 10);
        double lowest = PricingEngine.buyCost(mayor.curve().withSpread(0.025), 100, 10);
        double midAfter = PricingEngine.midAfterBuy(mayor, 10);
        // 0.1 asks for more than the minimum allows, so it lands on half the spread
        TradeResult result = await(withModifier(0.1).buy(player, item.id(), 10,
                new BazaarService.BuyTerms(1.0, plain, true)));
        assertTrue(result.ok());
        assertEquals(lowest, result.total(), 1e-9);
        assertTrue(lowest < plain);
        verify(vault).withdraw(player, lowest);
        assertEquals(midAfter, storedMid(item.id()), 1e-9, "the perk changes the charge, not the market move");
    }

    @Test
    void mayorPerkRaisesSaleProceeds() {
        MarketItem mayor = mayorItem();
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        double plain = PricingEngine.sellProceeds(mayor, 8);
        double discounted = PricingEngine.sellProceeds(mayor.curveFor(0.8), 100, 8);
        TradeResult result = await(withModifier(0.8).sell(player, item.id(), 8));
        assertTrue(result.ok());
        assertEquals(discounted, result.total(), 1e-9);
        assertTrue(discounted > plain);
        verify(vault).deposit(player, discounted);
    }

    @Test
    void noPerkChargesExactlyThePlainPrice() {
        readyToBuy(TradeMode.BOTH);
        MarketItem mayor = mayorItem();
        double plain = PricingEngine.buyCost(mayor, 10);
        TradeResult result = await(withModifier(1.0).buy(player, item.id(), 10));
        assertTrue(result.ok());
        assertEquals(plain, result.total());
        verify(vault).withdraw(player, plain);
    }

    @Test
    void markupRaisesTheChargeButNotTheMarketMove() throws SQLException {
        MarketItem buyable = readyToBuy(TradeMode.BOTH);
        double cost = PricingEngine.buyCost(buyable, 10);
        double midAfter = PricingEngine.midAfterBuy(buyable, 10);
        TradeResult result = await(service.buy(player, item.id(), 10,
                new BazaarService.BuyTerms(1.5, Double.POSITIVE_INFINITY, true)));
        assertTrue(result.ok());
        assertEquals(cost * 1.5, result.total(), 1e-9);
        verify(vault).withdraw(player, cost * 1.5);
        assertEquals(midAfter, buyable.mid(), 1e-9);
        assertEquals(midAfter, storedMid(item.id()), 1e-9);
    }

    @Test
    void exactBuyThatDoesNotFitIsRefusedWhateverThePolicy() {
        readyToBuy(TradeMode.BOTH);
        when(config.inventoryFullPolicy()).thenReturn("partial");
        TradeResult result = await(service.buy(player, item.id(), 300,
                new BazaarService.BuyTerms(1.0, Double.POSITIVE_INFINITY, true)));
        assertEquals(TradeResult.Status.INVENTORY_FULL, result.status());
        verify(vault, never()).withdraw(any(), anyDouble());
        assertEquals(256, service.fillAmount(player, item.id()), "the same order fills partly without exact");
    }

    @Test
    void quoteIsMinusOneWhenTheBuyWouldBeRefused() {
        MarketItem buyable = readyToBuy(TradeMode.BOTH);
        assertEquals(-1, service.buyQuote("minecraft:nothing", 1));
        assertEquals(-1, service.buyQuote(item.id(), 0));
        when(config.maxOrder()).thenReturn(64L);
        assertEquals(-1, service.buyQuote(item.id(), 65));
        assertTrue(service.buyQuote(item.id(), 64) > 0);
        Rows.setFrozen(buyable, true);
        assertEquals(-1, service.buyQuote(item.id(), 1));
        withMode(TradeMode.SELL_ONLY);
        assertEquals(-1, service.buyQuote(item.id(), 1));
    }

    @Test
    void sellOnlyItemStillHonoursFreeze() {
        MarketItem sellable = withMode(TradeMode.SELL_ONLY);
        Rows.setFrozen(sellable, true);
        assertEquals("This item is temporarily frozen.", await(service.sell(player, item.id(), 8)).message());
    }

    @Test
    void freezeFromAnotherServerRefundsABuyAndShowsTheFreeze() throws SQLException {
        MarketItem buyable = readyToBuy(TradeMode.BOTH);
        database.setFrozen(item.id(), true);       // this server's cache hasn't seen it yet
        double cost = PricingEngine.buyCost(buyable, 10);
        TradeResult result = await(service.buy(player, item.id(), 10));
        assertEquals(TradeResult.Status.DISABLED, result.status());
        verify(vault).withdraw(player, cost);
        verify(vault).deposit(player, cost);
        verify(inventory, never()).addItem(any(ItemStack[].class));
        assertTrue(buyable.frozen(), "the refused trade brings the freeze into the cache");
        assertEquals(0, loggedTrades());
    }

    @Test
    void priceMovedByAnotherServerRefusesTheBuyAndRefundsIt() throws SQLException {
        MarketItem buyable = readyToBuy(TradeMode.BOTH);
        database.setMid(item.id(), 150);           // far past half the spread
        double cost = PricingEngine.buyCost(buyable, 10);
        TradeResult result = await(service.buy(player, item.id(), 10));
        assertEquals(TradeResult.Status.PRICE_MOVED, result.status());
        verify(vault).deposit(player, cost);
        assertEquals(150, buyable.mid(), 1e-9, "the player sees the new price before trying again");
        assertEquals(0, loggedTrades());
    }

    @Test
    void smallMoveByAnotherServerStillTradesAtTheQuotedPrice() throws SQLException {
        MarketItem buyable = readyToBuy(TradeMode.BOTH);
        database.setMid(item.id(), 101);           // within half the 5% spread
        double cost = PricingEngine.buyCost(buyable, 10);
        TradeResult result = await(service.buy(player, item.id(), 10));
        assertTrue(result.ok());
        assertEquals(cost, result.total());
        assertTrue(buyable.mid() > 101, "the impact lands on the database price, not the stale one");
    }

    @Test
    void sellAllAfterAnotherServerMovedThePriceHandsTheItemsBack() throws SQLException {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        database.setMid(item.id(), 60);            // dumped on another server
        var result = await(service.sellAll(player, List.of(item)));
        assertTrue(result.soldNothing());
        assertEquals(1, result.retry());
        assertEquals(14, heldCustom());
        assertEquals(60, item.mid(), 1e-9, "the next sell-all quotes the new price");
        verify(vault, never()).deposit(any(), anyDouble());
        assertEquals(1, await(service.sellAll(player, List.of(item))).distinctItems());
    }

    @Test
    void buyerWhoLeftBeforeDeliveryIsRefundedAndTheTradeTakenBack() throws SQLException {
        readyToBuy(TradeMode.BOTH);
        when(server.getPlayer(player.getUniqueId())).thenReturn(null);
        TradeResult result = await(service.buy(player, item.id(), 10));
        assertFalse(result.ok());
        verify(vault).deposit(eq(player), anyDouble());
        verify(inventory, never()).addItem(any(ItemStack[].class));
        assertEquals(100, storedMid(item.id()), 1e-9);
        assertEquals(0, loggedTrades());
    }

    @Test
    void buyerWhoRejoinedDuringTheTradeGetsTheItemsOnTheirNewHandle() {
        readyToBuy(TradeMode.BOTH);
        Player rejoined = mock(Player.class);
        PlayerInventory fresh = mock(PlayerInventory.class);
        when(rejoined.getInventory()).thenReturn(fresh);
        when(fresh.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());
        CompletableFuture<TradeResult> trade = service.buy(player, item.id(), 10);
        when(server.getPlayer(player.getUniqueId())).thenReturn(rejoined);
        assertTrue(await(trade).ok());
        verify(fresh).addItem(any(ItemStack[].class));
        verify(inventory, never()).addItem(any(ItemStack[].class));
    }

    @Test
    void anUnreadableKeptStackDoesNotTakeTheOthersWithIt() throws SQLException {
        byte[] unreadable = {1};
        byte[] readable = {2};
        database.addReturns(player.getUniqueId(), List.of(
                new BazaarDatabase.PendingReturn("ecoitem:gone", unreadable, null),
                new BazaarDatabase.PendingReturn(item.id(), readable, null)));
        ItemStack kept = stack(7, customMetadata);
        try (var stacks = mockStatic(ItemStack.class)) {
            stacks.when(() -> ItemStack.deserializeBytes(unreadable)).thenThrow(new IllegalArgumentException("unknown item"));
            stacks.when(() -> ItemStack.deserializeBytes(readable)).thenReturn(kept);
            service.deliverReturns(player);
            await(db.submit("wait for the returns", () -> null));
        }
        verify(inventory).addItem(kept);
        verify(saver).saveNowAsync(player.getUniqueId());
    }

    @Test
    void returnsKeptAgainWhenThePlayerLeftAgainKeepTheirOwnItemIds() throws SQLException {
        byte[] wheat = {1};
        byte[] custom = {2};
        byte[] unreadable = {3};
        database.addReturns(player.getUniqueId(), List.of(
                new BazaarDatabase.PendingReturn("minecraft:wheat", wheat, null),
                new BazaarDatabase.PendingReturn("ecoitem:gone", unreadable, null),
                new BazaarDatabase.PendingReturn(item.id(), custom, null)));
        when(server.getPlayer(player.getUniqueId())).thenReturn(null);
        ItemStack wheatStack = stack(3, customMetadata);
        ItemStack customStack = stack(7, customMetadata);
        try (var stacks = mockStatic(ItemStack.class)) {
            stacks.when(() -> ItemStack.deserializeBytes(wheat)).thenReturn(wheatStack);
            stacks.when(() -> ItemStack.deserializeBytes(custom)).thenReturn(customStack);
            stacks.when(() -> ItemStack.deserializeBytes(unreadable)).thenThrow(new IllegalArgumentException("unknown item"));
            service.deliverReturns(player);
            await(db.submit("wait for the returns", () -> null));
            await(db.submit("wait for the keep", () -> null));
        }
        List<BazaarDatabase.PendingReturn> kept = database.takeReturns(player.getUniqueId(), null, stack -> { });
        assertEquals(List.of("minecraft:wheat", item.id()), kept.stream().map(BazaarDatabase.PendingReturn::itemId).toList());
        assertArrayEquals(wheat, kept.get(0).stack());
        assertArrayEquals(custom, kept.get(1).stack());
        verify(inventory, never()).addItem(any(ItemStack[].class));
    }

    // sacks holding {@code amount} of the item; what is taken and given back adds up in the returned counter
    private AtomicInteger inSacks(int amount) {
        AtomicInteger left = new AtomicInteger(amount);
        service.sacks((who, ids) -> new Sacks.Stored() {
            @Override
            public java.util.Map<String, Long> amounts() {
                return ids.contains(item.id()) ? java.util.Map.of(item.id(), (long) amount) : java.util.Map.of();
            }

            @Override
            public CompletableFuture<Boolean> take(String id, long n) {
                boolean enough = left.get() >= n;
                if (enough) {
                    left.addAndGet((int) -n);
                }
                return CompletableFuture.completedFuture(enough);
            }

            @Override
            public void giveBack(String id, long n) {
                left.addAndGet((int) n);
            }
        });
        return left;
    }

    @Test
    void sellAllCanSellTheInventoryTheSacksOrBoth() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        AtomicInteger sacks = inSacks(100);
        assertEquals(14, service.sellAllPlan(player, List.of(item)).getFirst().amount(), "the inventory alone by default");
        var line = service.sellAllPlan(player, List.of(item), SellSource.BOTH).getFirst();
        assertEquals(114, line.amount());
        assertEquals(100, service.sellAllPlan(player, List.of(item), SellSource.SACKS).getFirst().amount());

        var both = await(service.sellAll(player, List.of(item), SellSource.BOTH));
        assertEquals(1, both.distinctItems(), "one item type, though from two places");
        assertEquals(114, both.units());
        assertEquals(line.value(), both.proceeds(), 1e-6);
        assertEquals(0, sacks.get());
        assertEquals(0, heldCustom());

        sacks = inSacks(30);
        storage.set(new ItemStack[] { stack(5, customMetadata), null });
        assertEquals(5, await(service.sellAll(player, List.of(item))).units());
        assertEquals(30, sacks.get());
        storage.set(new ItemStack[] { stack(5, customMetadata), null });
        assertEquals(20, await(service.sellAll(player, java.util.Map.of(), java.util.Map.of(item.id(), 20L))).units(),
                "no more than was listed");
        assertEquals(10, sacks.get());
        assertEquals(5, heldCustom());
    }

    @Test
    void sacksGetTheirItemsBackWhenTheSaleIsRefused() throws SQLException {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        AtomicInteger sacks = inSacks(100);
        assertTrue(await(service.sellAll(player, List.of(item), SellSource.SACKS)).soldNothing());
        assertEquals(100, sacks.get());
        var both = await(service.sellAll(player, List.of(item), SellSource.BOTH));
        assertTrue(both.soldNothing());
        assertEquals(1, both.retry(), "not tried again from the sacks once the inventory's part was refused");
        assertEquals(100, sacks.get());
        assertEquals(14, heldCustom());
        assertNoSaleRecorded();
    }

    private boolean closedForStaff;
    private UUID paidOutTo;

    // a profile the test can change, as RoyalSkyblock's switches and joins do
    private AtomicReference<UUID> onProfile(UUID first) {
        AtomicReference<UUID> active = new AtomicReference<>(first);
        service.profiles(new Profiles() {
            @Override
            public boolean used() {
                return true;
            }

            @Override
            public UUID active(UUID player) {
                return active.get();
            }

            @Override
            public boolean closed(UUID player) {
                return closedForStaff;
            }

            @Override
            public Owner whereNow(UUID player, UUID profile) {
                return new Owner(player, paidOutTo == null ? profile : paidOutTo);
            }
        });
        return active;
    }

    @Test
    void itemsOfARefusedSaleGoBackToTheProfileTheyCameFrom() throws SQLException {
        UUID first = UUID.randomUUID();
        AtomicReference<UUID> active = onProfile(first);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        ItemStack[] slots = storage.get();
        for (ItemStack stack : slots) {
            if (stack != null) when(stack.serializeAsBytes()).thenReturn(new byte[]{7});
            if (stack != null) when(stack.clone()).thenReturn(stack);
        }
        failNextTrade();
        CompletableFuture<TradeResult> sale = service.sell(player, item.id(), Long.MAX_VALUE);
        assertTrue(service.trading(player.getUniqueId()));
        active.set(UUID.randomUUID());
        assertFalse(await(sale).ok());
        await(db.submit("wait for the keep", () -> null));
        await(db.submit("wait for the delivery to the other profile", () -> null));
        verify(inventory, never()).addItem(any(ItemStack[].class));
        assertFalse(service.trading(player.getUniqueId()));

        active.set(null);
        service.deliverReturns(player);     // still loading
        await(db.submit("wait", () -> null));
        verify(inventory, never()).addItem(any(ItemStack[].class));

        active.set(first);
        ItemStack kept = stack(14, customMetadata);
        try (var stacks = mockStatic(ItemStack.class)) {
            stacks.when(() -> ItemStack.deserializeBytes(any())).thenReturn(kept);
            service.deliverReturns(player);
            await(db.submit("wait for the returns", () -> null));
        }
        verify(inventory, atLeastOnce()).addItem(kept);
        assertEquals(List.of(), database.takeReturns(player.getUniqueId(), first, stack -> { }));
    }

    @Test
    void itemsKeptAfterACoopPayoutStillFollowIt() throws SQLException {
        UUID coop = UUID.randomUUID();
        UUID own = UUID.randomUUID();
        AtomicReference<UUID> active = onProfile(coop);
        when(vault.deposit(eq(player), anyDouble())).thenReturn(false);
        for (ItemStack stack : storage.get()) {
            if (stack != null) when(stack.serializeAsBytes()).thenReturn(new byte[]{7});
            if (stack != null) when(stack.clone()).thenReturn(stack);
        }
        failNextTrade();
        CompletableFuture<TradeResult> sale = service.sell(player, item.id(), Long.MAX_VALUE);
        // kicked: moved to another profile and paid out before the sale is refused
        paidOutTo = own;
        active.set(null);                       // nothing is delivered, so the row can be looked at
        assertFalse(await(sale).ok());
        await(db.submit("wait for the keep", () -> null));
        assertFalse(database.takeReturns(player.getUniqueId(), own, stack -> { }).isEmpty());
        assertTrue(database.takeReturns(player.getUniqueId(), coop, stack -> { }).isEmpty());
    }

    // the price moves on another server between the quote and the trade
    private void failNextTrade() throws SQLException {
        database.setMid(item.curve().stateId(), 500);
    }

    private double keptCoins(UUID profile) throws SQLException {
        return database.takeReturns(player.getUniqueId(), profile, stack -> { }).stream()
                .mapToDouble(BazaarDatabase.PendingReturn::coins).sum();
    }

    @Test
    void aSaleIsPaidToTheProfileItBeganOnAndNoOther() throws SQLException {
        UUID first = UUID.randomUUID();
        AtomicReference<UUID> active = onProfile(first);
        when(vault.deposit(any(), anyDouble())).thenReturn(true);
        List<UUID> heard = new ArrayList<>();
        service.onTrade((who, profile, side, id, amount, total) -> heard.add(profile));
        CompletableFuture<TradeResult> sale = service.sell(player, item.id(), 5);
        active.set(UUID.randomUUID());
        TradeResult result = await(sale);
        assertTrue(result.ok());
        assertEquals(List.of(first), heard);
        await(db.submit("wait for the keep", () -> null));
        service.deliverReturns(player);
        await(db.submit("wait for the other profile", () -> null));
        verify(vault, never()).deposit(any(), anyDouble());

        active.set(first);
        service.deliverReturns(player);
        await(db.submit("wait for the delivery", () -> null));
        main.drain();
        verify(vault).deposit(player, result.total());
        assertEquals(0, keptCoins(first), "paid once");
    }

    @Test
    void aSaleFromSacksIsPaidToTheProfileItBeganOnAndNoOther() throws SQLException {
        UUID first = UUID.randomUUID();
        AtomicReference<UUID> active = onProfile(first);
        when(vault.deposit(any(), anyDouble())).thenReturn(true);
        CompletableFuture<Boolean> taken = new CompletableFuture<>();
        AtomicInteger back = new AtomicInteger();
        CompletableFuture<TradeResult> sale = service.sellFrom(player, item.id(), 20, n -> taken, n -> back.addAndGet((int) n));
        active.set(UUID.randomUUID());
        taken.complete(true);
        TradeResult result = await(sale);
        assertTrue(result.ok());
        await(db.submit("wait for the keep", () -> null));
        verify(vault, never()).deposit(any(), anyDouble());
        assertEquals(0, back.get());
        assertEquals(result.total(), keptCoins(first), 1e-9);
    }

    @Test
    void aRunFromStorageStopsWhenThePlayerIsMovedToAnotherProfile() {
        AtomicReference<UUID> active = onProfile(UUID.randomUUID());
        when(vault.deposit(any(), anyDouble())).thenReturn(true);
        List<String> asked = new ArrayList<>();
        java.util.LinkedHashMap<String, Long> amounts = new java.util.LinkedHashMap<>();
        amounts.put(item.id(), 5L);
        amounts.put("minecraft:other", 5L);
        MarketItem other = new MarketItem("minecraft:other", "test", null, "Other", 100, 0.05, 1000, 0.01, 1, 1000, TradeMode.BOTH);
        when(market.get("minecraft:other")).thenReturn(other);
        CompletableFuture<BazaarService.SellAllResult> run = service.sellAllFrom(player, amounts, (id, n) -> {
            asked.add(id);
            active.set(UUID.randomUUID());
            return CompletableFuture.completedFuture(true);
        }, (id, n) -> { });
        assertEquals(1, await(run).distinctItems());
        assertEquals(List.of(item.id()), asked);
    }

    @Test
    void aRefusedOrInterruptedPurchaseIsRefundedToTheProfileThatPaid() throws SQLException {
        UUID first = UUID.randomUUID();
        AtomicReference<UUID> active = onProfile(first);
        readyToBuy(TradeMode.BOTH);
        double price = service.buyQuote(item.id(), 3);
        CompletableFuture<TradeResult> gone = service.buy(player, item.id(), 3);
        active.set(UUID.randomUUID());
        assertFalse(await(gone).ok(), "the profile that paid can't be given the items any more");
        await(db.submit("wait for the keep", () -> null));
        verify(inventory, never()).addItem(any(ItemStack[].class));
        verify(vault, never()).deposit(any(), anyDouble());
        assertEquals(price, keptCoins(first), 1e-6);

        active.set(first);
        failNextTrade();
        CompletableFuture<TradeResult> refused = service.buy(player, item.id(), 3);
        active.set(null);
        assertFalse(await(refused).ok());
        await(db.submit("wait for the keep", () -> null));
        verify(vault, never()).deposit(any(), anyDouble());
        assertTrue(keptCoins(first) > 0);
    }

    @Test
    void nothingStartsWhileTheProfileIsNotKnown() {
        AtomicReference<UUID> active = onProfile(null);
        TradeResult waits = await(service.sell(player, item.id(), 5));
        assertFalse(waits.ok());
        assertEquals("Your profile is still loading. Try again in a moment.", waits.message());
        closedForStaff = true;
        assertEquals("The bazaar is closed right now. Please tell the server staff.",
                await(service.buy(player, item.id(), 5)).message());
        assertEquals(waits.status(), await(service.sellAll(player, List.of(item))).refusal().status());
        assertFalse(await(service.sellFrom(player, item.id(), 5, n -> fail("taken"), n -> { })).ok());
        assertFalse(service.trading(player.getUniqueId()));
        assertEquals(14, heldCustom());
        assertNull(await(service.ownHistory(player, 5)));
        active.set(UUID.randomUUID());
        assertTrue(await(service.ownHistory(player, 5)).isEmpty());
    }

    @Test
    void sellAllStopsWhenThePlayerIsMovedToAnotherProfile() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        AtomicReference<UUID> active = onProfile(UUID.randomUUID());
        AtomicInteger sacks = inSacks(100);
        CompletableFuture<BazaarService.SellAllResult> run = service.sellAll(player, List.of(item), SellSource.BOTH);
        active.set(UUID.randomUUID());
        assertEquals(14, await(run).units(), "only the sale already started");
        assertEquals(100, sacks.get());
    }

    @Test
    void returnsAreKeptWhenTheProfileChangesBeforeTheyArrive() throws SQLException {
        UUID first = UUID.randomUUID();
        AtomicReference<UUID> active = onProfile(first);
        database.addReturns(player.getUniqueId(), List.of(new BazaarDatabase.PendingReturn(item.id(), new byte[]{1}, first)));
        ItemStack kept = stack(3, customMetadata);
        try (var stacks = mockStatic(ItemStack.class)) {
            stacks.when(() -> ItemStack.deserializeBytes(any())).thenReturn(kept);
            service.deliverReturns(player);
            active.set(UUID.randomUUID());
            await(db.submit("wait for the returns", () -> null));
            await(db.submit("wait for the keep", () -> null));
        }
        verify(inventory, never()).addItem(any(ItemStack[].class));
        assertEquals(1, database.takeReturns(player.getUniqueId(), first, stack -> { }).size());
    }

    @Test
    void secondTradeWhileTheFirstIsInFlightIsRefused() {
        readyToBuy(TradeMode.BOTH);
        CompletableFuture<TradeResult> first = service.buy(player, item.id(), 10);
        TradeResult second = await(service.buy(player, item.id(), 10));
        assertEquals(TradeResult.Status.BUSY, second.status());
        assertTrue(await(first).ok());
        storage.set(new ItemStack[4]);              // room again after the delivery
        assertTrue(await(service.buy(player, item.id(), 10)).ok(), "the slot frees once the first finishes");
    }

    @Test
    void closedServiceRefusesNewTrades() {
        readyToBuy(TradeMode.BOTH);
        service.close();
        assertEquals(TradeResult.Status.ERROR, await(service.buy(player, item.id(), 1)).status());
        assertNotNull(await(service.sellAll(player, List.of(item))).refusal());
        verifyNoInteractions(vault);
    }

    @Test
    void adminFreezeAndPriceReachTheCache() throws SQLException {
        StateRow frozen = await(service.setFrozen(item.id(), true));
        assertTrue(frozen.frozen());
        assertTrue(item.frozen());
        await(service.setMid(item.id(), 250));
        assertEquals(250, item.mid(), 1e-9);
        assertEquals(250, storedMid(item.id()), 1e-9);
    }

    @Test
    void menuPlaceholdersShowTheModeAndHideTheTurnedOffPrices() {
        when(vault.formatTotal(anyDouble())).thenAnswer(i -> Double.toString(i.getArgument(0)));
        when(vault.formatPrice(anyDouble())).thenAnswer(i -> Double.toString(i.getArgument(0)));
        var both = service.placeholders(item, player);
        assertEquals("&aBuy and sell", both.get("rbazaar_trade_mode"));
        assertNotEquals("-", both.get("rbazaar_buy_price"));
        assertNotEquals("-", both.get("rbazaar_sell_price"));

        var buyOnly = service.placeholders(withMode(TradeMode.BUY_ONLY), player);
        assertEquals("&eBuy only", buyOnly.get("rbazaar_trade_mode"));
        for (String key : List.of("sell_price", "sell_value_1", "sell_value_64", "sell_value_all")) {
            assertEquals("-", buyOnly.get("rbazaar_" + key), key);
        }
        assertNotEquals("-", buyOnly.get("rbazaar_buy_price"));

        var sellOnly = service.placeholders(withMode(TradeMode.SELL_ONLY), player);
        assertEquals("&eSell only", sellOnly.get("rbazaar_trade_mode"));
        for (String key : List.of("buy_price", "buy_cost_1", "buy_cost_64")) {
            assertEquals("-", sellOnly.get("rbazaar_" + key), key);
        }
        assertNotEquals("-", sellOnly.get("rbazaar_sell_price"));
    }

    @Test
    void groupBuyRangeLeavesOutSellOnlyItems() {
        when(vault.formatTotal(anyDouble())).thenAnswer(i -> Double.toString(i.getArgument(0)));
        when(vault.formatPrice(anyDouble())).thenAnswer(i -> Double.toString(i.getArgument(0)));
        MarketItem sellOnly = new MarketItem("minecraft:rotten_flesh", "test", null, "",
                1, 0.05, 1000, 0.01, 0.1, 10, TradeMode.SELL_ONLY);
        MarketItem buyOnly = new MarketItem("minecraft:stone_bricks", "test", null, "",
                50, 0.05, 1000, 0.01, 1, 500, TradeMode.BUY_ONLY);
        var cat = mock(com.mystipixel.royalbazaar.config.CategoryConfig.class);
        var group = new com.mystipixel.royalbazaar.config.CategoryConfig.Group("g", "G", "stone", 0, -1);
        var onlySell = service.groupPlaceholders(cat, group, List.of(sellOnly));
        assertEquals("-", onlySell.get("rbazaar_group_min_buy"));
        assertEquals("-", onlySell.get("rbazaar_group_max_buy"));
        var mixed = service.groupPlaceholders(cat, group, List.of(sellOnly, buyOnly));
        assertEquals(Double.toString(PricingEngine.buyPrice(buyOnly)), mixed.get("rbazaar_group_min_buy"));
    }

    // a listing accepts plain and RoyalItems-dressed stacks alike, but delivered items merge with one kind only
    @Test
    void onlyStacksTheDeliveryMergesWithCountAsSpace() {
        readyToBuy(TradeMode.BOTH);
        ItemStack delivered = eco.create(item.id(), 1);
        ItemStack mergeable = stack(10, customMetadata);
        ItemStack accepted = stack(10, customMetadata);
        when(delivered.isSimilar(mergeable)).thenReturn(true);
        org.bukkit.Material type = mock(org.bukkit.Material.class);
        when(accepted.getType()).thenReturn(type);
        when(mergeable.getType()).thenReturn(type);
        storage.set(new ItemStack[] { accepted, mergeable });
        assertTrue(eco.matches(item.id(), accepted));
        assertEquals(54, service.room(player, item.id()));
        when(config.inventoryFullPolicy()).thenReturn("refund");
        assertEquals(TradeResult.Status.INVENTORY_FULL, await(service.buy(player, item.id(), 55)).status());
        verify(vault, never()).withdraw(any(), anyDouble());
    }

    @Test
    void chargesAndPaymentsAreRoundedBeforeAnythingMoves() {
        readyToBuy(TradeMode.BOTH);
        when(vault.charge(anyDouble())).thenAnswer(i -> Math.ceil(i.getArgument(0)));
        when(vault.payout(anyDouble())).thenAnswer(i -> Math.floor(i.getArgument(0)));
        assertEquals(103, await(service.buy(player, item.id(), 1)).total());
        verify(vault).withdraw(player, 103);
        storage.set(new ItemStack[] { stack(5, customMetadata) });
        assertEquals(97, await(service.sell(player, item.id(), 1)).total());
        verify(vault).deposit(player, 97);
    }

    @Test
    void aSaleTheEconomyCannotPayForKeepsTheItems() throws SQLException {
        when(vault.payout(anyDouble())).thenReturn(0.0);
        assertEquals(TradeResult.Status.INSUFFICIENT_ITEMS, await(service.sell(player, item.id(), 1)).status());
        assertEquals(14, heldCustom());
        verify(vault, never()).deposit(any(), anyDouble());
        assertNoSaleRecorded();
    }

    // the confirm screen: items picked up while it is open were never agreed to
    @Test
    void sellAllWithAmountsSellsNoMoreThanThose() {
        when(vault.deposit(eq(player), anyDouble())).thenReturn(true);
        assertEquals(10, await(service.sellAll(player, java.util.Map.of(item.id(), 10L))).units());
        assertEquals(4, heldCustom());
        assertEquals(4, await(service.sellAll(player, java.util.Map.of(item.id(), 10L))).units(), "fewer held than listed");
    }

    @Test
    void keptCoinsTheEconomyRefusesStayKept() throws SQLException {
        UUID first = UUID.randomUUID();
        onProfile(first);
        when(vault.deposit(any(), anyDouble())).thenReturn(false);
        database.addReturns(player.getUniqueId(), List.of(BazaarDatabase.PendingReturn.ofCoins(item.id(), 25, first)));
        service.deliverReturns(player);
        for (int i = 0; i < 4; i++) {
            await(db.submit("wait", () -> null));
        }
        verify(vault).deposit(player, 25);      // asked once, not over and over
        assertEquals(25, keptCoins(first), 1e-9);
    }

    @Test
    void coinsTheDatabaseCouldNotKeepAreStoredLater() throws Exception {
        UUID first = UUID.randomUUID();
        AtomicReference<UUID> active = onProfile(first);
        when(vault.deposit(any(), anyDouble())).thenReturn(true);
        service.keepRetryMillis(0);
        CompletableFuture<TradeResult> sale = service.sell(player, item.id(), 5);
        active.set(UUID.randomUUID());
        sql("ALTER TABLE rb_returns RENAME TO gone");
        TradeResult result = await(sale);
        assertTrue(result.ok());
        await(db.submit("wait for the keep", () -> null));
        service.tick();
        await(db.submit("wait for the second attempt", () -> null));
        sql("ALTER TABLE gone RENAME TO rb_returns");
        service.close();                        // the last chance
        await(db.submit("wait for the third attempt", () -> null));
        assertEquals(result.total(), keptCoins(first), 1e-9);
        service.tick();
        await(db.submit("wait for nothing", () -> null));
        assertEquals(0, keptCoins(first), "stored once");
    }

    private void sql(String statement) throws Exception {
        db.submit("test", () -> {
            try (var c = database.dataSource().getConnection(); var st = c.createStatement()) {
                return st.executeUpdate(statement);
            }
        }).get();
    }

    @Test
    void aBuyOfAPlayerWhoDiedMeanwhileIsUndone() {
        readyToBuy(TradeMode.BOTH);
        when(vault.deposit(any(), anyDouble())).thenReturn(true);
        CompletableFuture<TradeResult> trade = service.buy(player, item.id(), 10);
        when(player.isDead()).thenReturn(true);
        assertFalse(await(trade).ok());
        verify(inventory, never()).addItem(any(ItemStack[].class));
        verify(vault).deposit(eq(player), anyDouble());
    }

    @Test
    void returnsWaitUntilADeadPlayerIsBack() throws SQLException {
        database.addReturns(player.getUniqueId(), List.of(new BazaarDatabase.PendingReturn(item.id(), new byte[]{1}, null)));
        when(player.isDead()).thenReturn(true);
        service.deliverReturns(player);
        await(db.submit("wait", () -> null));
        when(player.isDead()).thenReturn(false);
        ItemStack kept = stack(3, customMetadata);
        try (var stacks = mockStatic(ItemStack.class)) {
            stacks.when(() -> ItemStack.deserializeBytes(any())).thenReturn(kept);
            service.deliverReturns(player);
            await(db.submit("wait for the returns", () -> null));
        }
        verify(inventory).addItem(kept);
    }
}
