package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.RoyalBazaarPlugin;
import com.mystipixel.royalbazaar.api.BazaarMenu;
import com.mystipixel.royalbazaar.command.BazaarCommand;
import com.mystipixel.royalbazaar.gui.GuiManager;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeMode;
import com.mystipixel.royalbazaar.message.MessageManager;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BazaarMarketServiceTest {

    private final MessageManager messages = mock(MessageManager.class);
    private final MarketManager market = mock(MarketManager.class);
    private final BazaarService service = mock(BazaarService.class);
    private final GuiManager gui = mock(GuiManager.class);
    @SuppressWarnings("unchecked")
    private final Supplier<List<String>> reload = mock(Supplier.class);
    private final BazaarMarketService admin = new BazaarMarketService(messages, market, service, gui, null, reload);

    // floor 5, ceiling 50
    private final MarketItem item = new MarketItem("minecraft:diamond", "mining", null, "",
            10, 0.05, 1000, 0.02, 5, 50, TradeMode.BOTH);

    private CommandSender admin() {
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission(BazaarMarketService.PERMISSION)).thenReturn(true);
        when(market.lookup("minecraft:diamond")).thenReturn(item);
        when(service.setMid(anyString(), anyDouble())).thenAnswer(call -> CompletableFuture.completedFuture(
                new StateRow(call.getArgument(0), call.getArgument(1), 0, false, 1, 0)));
        return sender;
    }

    @Test
    void aPriceAboveTheCeilingIsHeldThereAndSaidSo() {
        CommandSender sender = admin();

        assertTrue(admin.setPrice(sender, "minecraft:diamond", 80).join());

        verify(service).setMid("minecraft:diamond", 50);
        verify(messages).send(eq(sender), eq("admin-set-clamped"), anyString(), anyMap());
    }

    @Test
    void aPriceInsideTheRangeIsSetAsTyped() {
        CommandSender sender = admin();

        assertTrue(admin.setPrice(sender, "minecraft:diamond", 12.5).join());

        verify(service).setMid("minecraft:diamond", 12.5);
        verify(messages).send(eq(sender), eq("admin-set"), anyString(), anyMap());
    }

    @Test
    void aPriceThatIsNotPositiveIsRefused() {
        CommandSender sender = admin();

        assertFalse(admin.setPrice(sender, "minecraft:diamond", 0).join());
        assertFalse(admin.setPrice(sender, "minecraft:diamond", Double.NaN).join());

        verify(service, never()).setMid(anyString(), anyDouble());
        verify(messages, times(2)).send(eq(sender), eq("admin-mid-positive"), anyString());
    }

    @Test
    void resetPutsTheStartingPriceBack() {
        CommandSender sender = admin();

        assertTrue(admin.resetPrice(sender, "minecraft:diamond").join());

        verify(service).setMid("minecraft:diamond", item.curve().startingMid());
    }

    @Test
    void anActionOnAnItemWhosePriceIsNotStoredYetFails() {
        CommandSender sender = admin();
        when(service.setFrozen("minecraft:diamond", true)).thenReturn(CompletableFuture.completedFuture(null));

        assertFalse(admin.setFrozen(sender, "minecraft:diamond", true).join());

        verify(messages).send(eq(sender), eq("admin-missing"), anyString(), anyMap());
    }

    @Test
    void withoutThePermissionNothingChanges() {
        CommandSender sender = mock(CommandSender.class);
        when(market.lookup("minecraft:diamond")).thenReturn(item);

        assertFalse(admin.setPrice(sender, "minecraft:diamond", 12).join());
        assertFalse(admin.setFrozen(sender, "minecraft:diamond", true).join());
        assertFalse(admin.reload(sender));

        verifyNoInteractions(service, reload);
        verify(messages, times(3)).send(sender, "no-permission", "&cNo permission.");
    }

    @Test
    void aPlayerWithoutTheUsePermissionCannotTrade() {
        Player player = mock(Player.class);
        when(messages.get(eq("trade.reasons.no-permission"), anyString())).thenReturn("refused");

        assertEquals("refused", admin.buy(player, "minecraft:diamond", 1, 100).join().message());
        assertFalse(admin.sell(player, "minecraft:diamond", 1).join().ok());
        assertEquals("refused", admin.sellAll(player, java.util.List.of("minecraft:diamond")).join().message());

        verifyNoInteractions(service);
    }

    @Test
    void aBuyIsExactAndHeldToThePriceThePlayerSaw() {
        Player player = mock(Player.class);
        when(player.hasPermission(BazaarMarketService.USE)).thenReturn(true);
        when(service.buy(eq(player), eq("minecraft:diamond"), eq(16L), any())).thenReturn(
                CompletableFuture.completedFuture(com.mystipixel.royalbazaar.market.TradeResult.ok(
                        com.mystipixel.royalbazaar.market.TradeSide.BUY, "minecraft:diamond", 16, 170)));

        var trade = admin.buy(player, "minecraft:diamond", 16, 175).join();

        assertTrue(trade.ok());
        assertEquals(16, trade.amount());
        assertEquals(170, trade.total());
        verify(service).buy(player, "minecraft:diamond", 16, new BazaarService.BuyTerms(1.0, 175, true));
    }

    @Test
    void anUnknownItemIsNamedBack() {
        CommandSender sender = admin();

        assertFalse(admin.resetPrice(sender, "minecraft:dirt").join());

        verify(messages).send(sender, "unknown-item", "&cUnknown item: {item}", Map.of("item", "minecraft:dirt"));
    }

    @Test
    void adminWithoutArgumentsOpensTheRegisteredMenuElseShowsTheUsage() {
        RoyalBazaarPlugin plugin = mock(RoyalBazaarPlugin.class);
        Server server = mock(Server.class);
        ServicesManager services = mock(ServicesManager.class);
        when(plugin.messages()).thenReturn(messages);
        when(plugin.getServer()).thenReturn(server);
        when(server.getServicesManager()).thenReturn(services);
        BazaarCommand command = new BazaarCommand(plugin, gui, market, service, mock(OrderService.class), admin,
                mock(com.mystipixel.royalbazaar.command.ProfileCommands.class));
        Player player = mock(Player.class);
        when(player.hasPermission(BazaarMarketService.PERMISSION)).thenReturn(true);

        command.onCommand(player, null, "bazaar", new String[]{"admin"});
        verify(messages).send(eq(player), eq("admin-usage"), anyString());

        BazaarMenu menu = mock(BazaarMenu.class);
        when(menu.openAdmin(player)).thenReturn(true);
        when(services.load(BazaarMenu.class)).thenReturn(menu);
        command.onCommand(player, null, "bazaar", new String[]{"admin"});
        verify(menu).openAdmin(player);
        verify(messages, times(1)).send(eq(player), eq("admin-usage"), anyString());
    }

    @Test
    void sellingFromStorageNeedsTheUsePermission() {
        Player player = mock(Player.class);
        when(messages.get(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        var one = admin.sellFrom(player, "minecraft:diamond", 5, n -> null, n -> { }).join();
        assertFalse(one.ok());
        assertEquals("You may not trade at the bazaar.", one.message());
        var run = admin.sellAllFrom(player, Map.of("minecraft:diamond", 5L), (id, n) -> null, (id, n) -> { }).join();
        assertEquals("You may not trade at the bazaar.", run.message());
        verifyNoInteractions(service);

        var buy = new com.mystipixel.royalbazaar.api.BazaarApi(service, messages)
                .buy(player, "minecraft:diamond", 5, 100, 1).join();
        assertFalse(buy.ok());
        verifyNoInteractions(service);
    }

    @Test
    void aStorageRunPassesOnTheSkippedIds() {
        Player player = mock(Player.class);
        when(player.hasPermission(BazaarMarketService.USE)).thenReturn(true);
        when(service.sellAllFrom(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(
                new BazaarService.SellAllResult(1, 30, 12.5, 1, 1, null, java.util.List.of("a", "b"))));
        var run = admin.sellAllFrom(player, Map.of("a", 5L), (id, n) -> null, (id, n) -> { }).join();
        assertEquals(1, run.items());
        assertEquals(30, run.amount());
        assertEquals(2, run.skipped());
        assertEquals(java.util.List.of("a", "b"), run.skippedIds());
        assertNull(run.message());
    }

    @Test
    void aReloadThatKeptAnOldFileNeverSaysReloaded() {
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission(BazaarMarketService.PERMISSION)).thenReturn(true);
        when(reload.get()).thenReturn(List.of("config.yml line 3: bad"), List.of());
        assertFalse(admin.reload(sender));
        verify(messages).send(eq(sender), eq("reload-failed"), anyString(), eq(Map.of("problem", "config.yml line 3: bad")));
        verify(messages, never()).send(eq(sender), eq("reloaded"), anyString());
        assertTrue(admin.reload(sender));
        verify(messages).send(eq(sender), eq("reloaded"), anyString());
    }

    @Test
    void theFlowReportNamesTheItemsThatCreatedTheMostFirst() {
        CommandSender sender = admin();
        when(service.flowSince(anyLong())).thenReturn(CompletableFuture.completedFuture(Map.of(
                "small", new com.mystipixel.royalbazaar.data.BazaarDatabase.Flow(0, 0, 1, 10),
                "sink", new com.mystipixel.royalbazaar.data.BazaarDatabase.Flow(1, 500, 0, 0),
                "big", new com.mystipixel.royalbazaar.data.BazaarDatabase.Flow(0, 0, 9, 900))));
        admin.flow(sender, null);
        var order = inOrder(messages);
        order.verify(messages).send(eq(sender), eq("admin-flow-total"), anyString(),
                argThat((Map<String, String> v) -> v.get("net").startsWith("+410")));
        order.verify(messages).send(eq(sender), eq("admin-flow-item"), anyString(),
                argThat((Map<String, String> v) -> v.get("item").equals("big")));
        order.verify(messages).send(eq(sender), eq("admin-flow-item"), anyString(),
                argThat((Map<String, String> v) -> v.get("item").equals("small")));
        order.verifyNoMoreInteractions();
    }

    @Test
    void theFlowReportIsForAdminsOnly() {
        admin.flow(mock(CommandSender.class), null);
        verify(service, never()).flowSince(anyLong());
    }
}
