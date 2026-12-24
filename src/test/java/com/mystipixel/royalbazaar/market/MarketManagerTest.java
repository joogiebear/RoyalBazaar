package com.mystipixel.royalbazaar.market;

import com.mystipixel.royalbazaar.config.CategoryConfig;
import com.mystipixel.royalbazaar.hooks.EcoShopHook;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class MarketManagerTest {

    private static final Logger LOG = Logger.getLogger("test");

    private static CategoryConfig category(String id, String yaml, boolean guard) throws Exception {
        return category(id, yaml, guard, false);
    }

    private static CategoryConfig category(String id, String yaml, boolean guard, boolean skipConflicts)
            throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.loadFromString(yaml);
        return CategoryConfig.load(id, cfg, LOG, guard, skipConflicts);
    }

    private static EcoShopHook noShop(Path tmp) {
        return new EcoShopHook(tmp.toFile(), LOG);   // no EcoShop/ folder, so empty
    }

    private static final String FARMING = """
            items:
              wheat:
                item: "minecraft:wheat"
                base_price: 10
              carrot:
                item: "minecraft:carrot"
                base_price: 5
            """;

    @Test
    void categoryNamedMatchesIdsBeforeAliasesIgnoringCase(@TempDir Path tmp) throws Exception {
        MarketManager market = new MarketManager(LOG);
        CategoryConfig extras = category("extras", "aliases: [mining, inşaat]", true);
        CategoryConfig mining = category("Mining", "", true);
        market.load(List.of(extras, mining), 0.2, noShop(tmp));

        assertSame(mining, market.categoryNamed("MINING"), "a file id wins over another category's alias");
        assertSame(extras, market.categoryNamed("İNŞAAT"));
        assertNull(market.categoryNamed("unknown"));
    }

    @Test
    void reloadKeepsLiveStateAndOnlyReportsNewItems(@TempDir Path tmp) throws Exception {
        MarketManager market = new MarketManager(LOG);
        Set<String> first = market.load(List.of(category("farming", FARMING, true)), 0.2, noShop(tmp));
        assertEquals(Set.of("minecraft:wheat", "minecraft:carrot"), first);

        MarketItem wheat = market.get("minecraft:wheat");
        Rows.setMid(wheat, 12.5);         // a trade
        Rows.setFrozen(wheat, true);      // an admin freeze
        wheat.volume().recordBuy(40);

        String withPotato = FARMING + """
                  potato:
                    item: "minecraft:potato"
                    base_price: 4
                """;
        Set<String> second = market.load(List.of(category("farming", withPotato, true)), 0.2, noShop(tmp));
        assertEquals(Set.of("minecraft:potato"), second, "only the new item needs seeding from storage");

        MarketItem reloaded = market.get("minecraft:wheat");
        assertNotSame(wheat, reloaded);
        assertEquals(12.5, reloaded.mid());
        assertTrue(reloaded.frozen(), "a reload must not silently lift a freeze");
        assertEquals(40, reloaded.volume().bought24h());
    }

    @Test
    void reloadReclampsACarriedPriceIntoANarrowerRange(@TempDir Path tmp) throws Exception {
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", FARMING, true)), 0.2, noShop(tmp));
        Rows.setMid(market.get("minecraft:wheat"), 25);

        String capped = FARMING.replace("base_price: 10", "base_price: 10\n    ceiling_pct: 2.0");
        market.load(List.of(category("farming", capped, true)), 0.2, noShop(tmp));
        MarketItem wheat = market.get("minecraft:wheat");
        assertEquals(20, wheat.mid(), 1e-9);
    }

    @Test
    void sameItemListedTwiceIsLoadedOnce(@TempDir Path tmp) throws Exception {
        String other = """
                items:
                  bare_wheat:
                    item: "wheat"
                    base_price: 30
                """;
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", FARMING, true), category("other", other, true)), 0.2,
                noShop(tmp));
        assertNotNull(market.get("minecraft:wheat"));
        assertNull(market.get("wheat"), "a second listing would be a second, arbitrageable price");
        assertSame(market.get("minecraft:wheat"), market.lookup("WHEAT"));
    }

    @Test
    void brokenTuningIsSkipped(@TempDir Path tmp) throws Exception {
        String yaml = """
                items:
                  zero_e:
                    item: "minecraft:stone"
                    base_price: 1
                    elasticity: 0
                  negative_e:
                    item: "minecraft:dirt"
                    base_price: 1
                    elasticity: -500
                  negative_spread:
                    item: "minecraft:sand"
                    base_price: 1
                    spread: -0.2
                  wild_reversion:
                    item: "minecraft:gravel"
                    base_price: 1
                    reversion_rate: 1.5
                  fine:
                    item: "minecraft:cobblestone"
                    base_price: 1
                """;
        MarketManager market = new MarketManager(LOG);
        Set<String> loaded = market.load(List.of(category("mining", yaml, true)), 0.2, noShop(tmp));
        assertEquals(Set.of("minecraft:cobblestone"), loaded);
    }

    @Test
    void ecoShopItemsStayInsideTheNpcBracket(@TempDir Path tmp) throws Exception {
        Path shopFile = tmp.resolve("EcoShop/categories/shop.yml");
        Files.createDirectories(shopFile.getParent());
        Files.writeString(shopFile, """
                items:
                - id: iron
                  item: iron_ingot
                  buy:
                    type: coins
                    value: 100
                  sell:
                    type: coins
                    value: 60
                """);
        EcoShopHook shop = new EcoShopHook(tmp.toFile(), LOG);
        String yaml = """
                items:
                  iron:
                    item: "minecraft:iron_ingot"
                    base_price: 80
                    spread: 0.04
                    floor_pct: 0.1
                    ceiling_pct: 10
                """;

        MarketManager guarded = new MarketManager(LOG);
        guarded.load(List.of(category("mining", yaml, true)), 0.2, shop);
        MarketItem iron = guarded.get("minecraft:iron_ingot");
        Rows.setMid(iron, PricingEngine.midAfterSell(iron, 10_000_000));    // dump to the floor
        assertTrue(PricingEngine.buyPrice(iron) >= 60 - 1e-9, "buying here must never beat selling to the NPC");
        Rows.setMid(iron, PricingEngine.midAfterBuy(iron, 10_000_000));     // pump to the ceiling
        assertTrue(PricingEngine.sellPrice(iron) <= 100 + 1e-9, "selling here must never beat buying from the NPC");

        MarketManager open = new MarketManager(LOG);
        open.load(List.of(category("mining", yaml, false)), 0.2, shop);
        assertEquals(8, open.get("minecraft:iron_ingot").floor(), 1e-9, "guard off: config range as written");
    }

    private static final String IRON = """
            items:
              iron:
                item: minecraft:iron_ingot
                base_price: 80
                spread: 0.04
                floor_pct: 0.1
                ceiling_pct: 10
            """;

    private static EcoShopHook shop(String itemId, Double buy, Double sell) {
        EcoShopHook shop = Mockito.mock(EcoShopHook.class);
        Mockito.when(shop.buyValue(itemId)).thenReturn(buy);
        Mockito.when(shop.sellValue(itemId)).thenReturn(sell);
        return shop;
    }

    // which EcoShop sides exist: each one bounds only its own side of the bazaar
    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true"})
    void npcGuardOnlyConstrainsTheSidesEcoShopPrices(boolean hasBuy, boolean hasSell) throws Exception {
        EcoShopHook shop = shop("minecraft:iron_ingot", hasBuy ? 100.0 : null, hasSell ? 60.0 : null);
        MarketItem item = category("mining", IRON, true).buildItems(shop).getFirst();
        assertEquals(hasSell ? 60 / 1.02 : 8, item.floor(), 1e-9);
        assertEquals(hasBuy ? 100 / 0.98 : 800, item.ceiling(), 1e-9);
        // total order prices stay safe even when the integral runs beyond the mid caps
        for (long qty : new long[]{1, 64, 10_000, 1_000_000}) {
            if (hasSell) {
                Rows.setMid(item, item.floor());
                assertTrue(PricingEngine.buyCost(item, qty) >= 60 * qty - 1e-7);
            }
            if (hasBuy) {
                Rows.setMid(item, item.ceiling());
                assertTrue(PricingEngine.sellProceeds(item, qty) <= 100 * qty + 1e-7);
            }
        }
        MarketItem unguarded = category("mining", IRON, false).buildItems(shop).getFirst();
        assertEquals(8, unguarded.floor());
        assertEquals(800, unguarded.ceiling());
    }

    @Test
    void npcGuardHoldsAtTheLowestMayorSpread() throws Exception {
        EcoShopHook shop = shop("minecraft:iron_ingot", 100.0, 60.0);
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.loadFromString(IRON);
        MarketItem item = CategoryConfig.load("mining", cfg, LOG, true, false, 0.5).buildItems(shop).getFirst();
        assertEquals(0.04, item.spread());
        assertEquals(0.02, item.minSpread(), 1e-12);
        assertEquals(60 / 1.01, item.floor(), 1e-9);
        assertEquals(100 / 0.99, item.ceiling(), 1e-9);
        Curve cheapest = item.curveFor(0.05);
        assertEquals(0.02, cheapest.spread(), 1e-12, "clamped to the minimum");
        for (long qty : new long[]{1, 64, 10_000}) {
            assertTrue(PricingEngine.buyCost(cheapest, item.floor(), qty) >= 60 * qty - 1e-7);
            assertTrue(PricingEngine.sellProceeds(cheapest, item.ceiling(), qty) <= 100 * qty + 1e-7);
        }
    }

    @Test
    void minSpreadMultiplierOfOneKeepsTheGuardAsBefore() throws Exception {
        EcoShopHook shop = shop("minecraft:iron_ingot", 100.0, 60.0);
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.loadFromString(IRON);
        MarketItem before = category("mining", IRON, true).buildItems(shop).getFirst();
        MarketItem after = CategoryConfig.load("mining", cfg, LOG, true, false, 1.0).buildItems(shop).getFirst();
        assertEquals(before.floor(), after.floor());
        assertEquals(before.ceiling(), after.ceiling());
        assertEquals(after.spread(), after.minSpread());
        assertSame(after.curve(), after.curveFor(0.5), "no discount when the multiplier is 1");
    }

    @ParameterizedTest
    @ValueSource(doubles = {0, -5})
    void nonPositiveNpcPricesAreIgnored(double price) throws Exception {
        MarketItem item = category("mining", IRON, true)
                .buildItems(shop("minecraft:iron_ingot", price, price)).getFirst();
        assertEquals(8, item.floor());
        assertEquals(800, item.ceiling());
    }

    @Test
    void conflictingNpcPricesKeepTheListingUnguardedByDefault() throws Exception {
        EcoShopHook shop = shop("minecraft:wheat", 0.1, 1000.0);
        List<MarketItem> items = category("farming", FARMING, true).buildItems(shop);
        assertEquals(List.of("minecraft:wheat", "minecraft:carrot"), items.stream().map(MarketItem::id).toList());
        MarketItem wheat = items.getFirst();
        assertEquals(4, wheat.floor());
        assertEquals(30, wheat.ceiling());
    }

    @Test
    void conflictingNpcPricesUnlistTheItemWhenSkipIsChosen() throws Exception {
        EcoShopHook shop = shop("minecraft:wheat", 0.1, 1000.0);
        List<MarketItem> items = category("farming", FARMING, true, true).buildItems(shop);
        assertEquals(List.of("minecraft:carrot"), items.stream().map(MarketItem::id).toList());
    }

    @Test
    void npcSellAboveTheCeilingIsAConflictEvenWhenEcoShopIsConsistent() throws Exception {
        // EcoShop pays 40 and charges 50: sane on its own, but wheat's ceiling is 30
        EcoShopHook shop = shop("minecraft:wheat", 50.0, 40.0);
        assertEquals(2, category("farming", FARMING, true).buildItems(shop).size());
        assertEquals(1, category("farming", FARMING, true, true).buildItems(shop).size());
    }

    @Test
    void skipChangesNothingWhenTheBracketHolds() throws Exception {
        EcoShopHook shop = shop("minecraft:iron_ingot", 100.0, 60.0);
        MarketItem item = category("mining", IRON, true, true).buildItems(shop).getFirst();
        assertEquals(60 / 1.02, item.floor(), 1e-9);
        assertEquals(100 / 0.98, item.ceiling(), 1e-9);
    }

    @Test
    void guardOffIgnoresConflictsEvenWithSkip() throws Exception {
        EcoShopHook shop = shop("minecraft:wheat", 0.1, 1000.0);
        assertEquals(2, category("farming", FARMING, false, true).buildItems(shop).size());
    }

    @Test
    void itemsWithoutTradeModeTradeBothWays(@TempDir Path tmp) throws Exception {
        for (MarketItem item : category("farming", FARMING, true).buildItems(noShop(tmp))) {
            assertEquals(TradeMode.BOTH, item.tradeMode());
        }
    }

    @ParameterizedTest
    @CsvSource({"both,BOTH", "buy_only,BUY_ONLY", "sell_only,SELL_ONLY", "SELL_ONLY,SELL_ONLY",
            "' Buy-Only ',BUY_ONLY"})
    void tradeModeIsReadAndAReloadKeepsTheLiveMarket(String raw, TradeMode expected, @TempDir Path tmp)
            throws Exception {
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", FARMING, true)), 0.2, noShop(tmp));
        MarketItem old = market.get("minecraft:wheat");
        Rows.setMid(old, 12);
        Rows.setFrozen(old, true);
        old.volume().recordSell(8);
        String changed = FARMING.replace("base_price: 10", "base_price: 10\n    trade_mode: \"" + raw + "\"");
        assertTrue(market.load(List.of(category("farming", changed, true)), 0.2, noShop(tmp)).isEmpty());
        MarketItem fresh = market.get("minecraft:wheat");
        assertEquals(expected, fresh.tradeMode());
        assertEquals(TradeMode.BOTH, market.get("minecraft:carrot").tradeMode());
        assertEquals(12, fresh.mid());
        assertEquals(8, fresh.volume().sold24h());
        assertTrue(fresh.frozen());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sell_onyl", "none", "false", "123", "''", "[buy_only]", "{buy: false}"})
    void unrecognisedTradeModeSkipsTheItemInsteadOfOpeningBothWays(String raw, @TempDir Path tmp)
            throws Exception {
        String invalid = FARMING.replace("base_price: 10", "base_price: 10\n    trade_mode: " + raw);
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", invalid, true)), 0.2, noShop(tmp));
        assertNull(market.get("minecraft:wheat"));
        assertNotNull(market.get("minecraft:carrot"));
    }

    @Test
    void sellAllCanBeTurnedOffForACategoryAndBackOnForAnItem(@TempDir Path tmp) throws Exception {
        String yaml = """
                defaults:
                  sell_all: false
                """ + FARMING.replace("base_price: 5", "base_price: 5\n    sell_all: true");
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", yaml, true)), 0.2, noShop(tmp));
        assertFalse(market.get("minecraft:wheat").inSellAll());
        assertTrue(market.get("minecraft:carrot").inSellAll());
    }

    @Test
    void categoryDefaultTradeModeAppliesUnlessTheItemOverridesIt(@TempDir Path tmp) throws Exception {
        String yaml = """
                defaults:
                  trade_mode: sell_only
                """ + FARMING.replace("base_price: 5", "base_price: 5\n    trade_mode: both");
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", yaml, true)), 0.2, noShop(tmp));
        assertEquals(TradeMode.SELL_ONLY, market.get("minecraft:wheat").tradeMode());
        assertEquals(TradeMode.BOTH, market.get("minecraft:carrot").tradeMode());
    }

    @ParameterizedTest
    @EnumSource(TradeMode.class)
    void npcGuardOnlyBracketsDirectionsPlayersCanTrade(TradeMode mode) throws Exception {
        EcoShopHook shop = Mockito.mock(EcoShopHook.class);
        Mockito.when(shop.sellValue("minecraft:iron_ingot")).thenReturn(60.0);
        Mockito.when(shop.buyValue("minecraft:iron_ingot")).thenReturn(100.0);
        String yaml = """
                items:
                  iron:
                    item: minecraft:iron_ingot
                    base_price: 80
                    spread: 0.04
                    floor_pct: 0.1
                    ceiling_pct: 10
                    trade_mode: %s
                """.formatted(mode);
        MarketItem item = category("mining", yaml, true).buildItems(shop).getFirst();
        assertEquals(mode.allows(TradeSide.BUY) ? 60 / 1.02 : 8, item.floor(), 1e-9);
        assertEquals(mode.allows(TradeSide.SELL) ? 100 / 0.98 : 800, item.ceiling(), 1e-9);
    }

    @ParameterizedTest
    @EnumSource(value = TradeMode.class, names = {"BUY_ONLY", "SELL_ONLY"})
    void oneWayItemIsNotUnlistedOverAConflictOnTheSideItCantTrade(TradeMode mode) throws Exception {
        EcoShopHook shop = Mockito.mock(EcoShopHook.class);
        // the side the item can't trade is impossible to bracket; the other side has no EcoShop price
        if (mode == TradeMode.BUY_ONLY) {
            Mockito.when(shop.buyValue("minecraft:wheat")).thenReturn(0.1);
        } else {
            Mockito.when(shop.sellValue("minecraft:wheat")).thenReturn(1000.0);
        }
        String yaml = FARMING.replace("base_price: 10", "base_price: 10\n    trade_mode: " + mode);
        List<MarketItem> items = category("farming", yaml, true, true).buildItems(shop);
        MarketItem wheat = items.stream().filter(i -> i.id().equals("minecraft:wheat")).findFirst().orElseThrow();
        assertEquals(4, wheat.floor(), 1e-9);
        assertEquals(30, wheat.ceiling(), 1e-9);
    }

    private static final String LINKED = """
            items:
              block:
                item: "minecraft:hay_block"
                linked_to: wheat
                ratio: 9
              wheat:
                item: "minecraft:wheat"
                base_price: 10
                elasticity: 900
            """;

    @Test
    void aLinkedItemIsAlwaysWorthItsRatioOfTheOther(@TempDir Path tmp) throws Exception {
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", LINKED, true)), 0.2, noShop(tmp));
        MarketItem wheat = market.get("minecraft:wheat");
        MarketItem block = market.get("minecraft:hay_block");
        assertEquals(90, block.mid(), 1e-9);
        assertEquals(List.of("minecraft:wheat"), market.ids(), "one stored price for both");

        market.apply(new StateRow("minecraft:wheat", 12, 11, true, 5, 0));
        assertEquals(108, block.mid(), 1e-9);
        assertTrue(block.frozen());
        market.apply(new StateRow("minecraft:hay_block", 1, 1, false, 99, 0));
        assertEquals(108, block.mid(), 1e-9, "a row left from before the link is ignored");

        // buying 1 block costs the same as 9 wheat, and moves the shared price as far
        Curve wide = block.curve().withSpread(wheat.spread());
        assertEquals(PricingEngine.buyCost(wheat, 9), PricingEngine.buyCost(wide, block.mid(), 1), 1e-9);
        assertEquals(PricingEngine.midAfterBuy(wheat, 9),
                block.curve().toStored(PricingEngine.midAfterBuy(block, 1)), 1e-9);
    }

    @Test
    void linkingAndUnlinkingOnAReloadNeverKeepsThePriceOfTheOtherRow(@TempDir Path tmp) throws Exception {
        String apart = LINKED.replace("linked_to: wheat\n    ratio: 9", "base_price: 50");
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", apart, true)), 0.2, noShop(tmp));
        market.apply(new StateRow("minecraft:hay_block", 70, 70, false, 400, 0));
        market.apply(new StateRow("minecraft:wheat", 12, 12, false, 3, 0));
        market.get("minecraft:hay_block").volume().recordSell(8);

        market.load(List.of(category("farming", LINKED, true)), 0.2, noShop(tmp));
        assertEquals(108, market.get("minecraft:hay_block").mid(), 1e-9);
        assertEquals(8, market.get("minecraft:hay_block").volume().sold24h());
        market.apply(new StateRow("minecraft:wheat", 13, 12, false, 4, 0));
        assertEquals(117, market.get("minecraft:hay_block").mid(), 1e-9, "its old version number is gone");

        market.load(List.of(category("farming", apart, true)), 0.2, noShop(tmp));
        market.apply(new StateRow("minecraft:hay_block", 70, 70, false, 2, 0));
        assertEquals(70, market.get("minecraft:hay_block").mid(), 1e-9);
    }

    @Test
    void theEcoShopPriceOfALinkedItemLimitsTheWholeFamily(@TempDir Path tmp) throws Exception {
        java.nio.file.Files.createDirectories(tmp.resolve("EcoShop/categories"));
        java.nio.file.Files.writeString(tmp.resolve("EcoShop/categories/a.yml"), """
                items:
                - item: hay_block
                  buy: {type: coins, value: 117}
                """);
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", LINKED, true)), 0.2, new EcoShopHook(tmp.toFile(), LOG));
        MarketItem wheat = market.get("minecraft:wheat");
        MarketItem block = market.get("minecraft:hay_block");
        assertEquals(117, PricingEngine.sellPrice(block.curve(), block.ceiling()), 1e-9);
        assertEquals(block.ceiling(), wheat.ceiling() * 9, 1e-9);
    }

    @ParameterizedTest
    @ValueSource(strings = {"linked_to: nothing", "linked_to: hay_block", "linked_to: wheat\n    ratio: 0",
            "linked_to: ''", "linked_to: wheat\n    spread: 2"})
    void aLinkThatCannotWorkSkipsTheItem(String link, @TempDir Path tmp) throws Exception {
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", LINKED.replace("linked_to: wheat\n    ratio: 9", link), true)), 0.2,
                noShop(tmp));
        assertNull(market.get("minecraft:hay_block"));
        assertEquals(10, market.get("minecraft:wheat").mid());
    }

    // buy one member, craft it into another and sell that to EcoShop, or the other way round
    @ParameterizedTest
    @ValueSource(strings = {"both", "sell_only", "buy_only"})
    void noItemOfAFamilyCanBeCraftedIntoAProfitAtEcoShop(String mode, @TempDir Path tmp) throws Exception {
        java.nio.file.Files.createDirectories(tmp.resolve("EcoShop/categories"));
        java.nio.file.Files.writeString(tmp.resolve("EcoShop/categories/a.yml"), """
                items:
                - item: hay_block
                  buy: {type: coins, value: 120}
                  sell: {type: coins, value: 94}
                """);
        String yaml = LINKED.replace("elasticity: 900", "elasticity: 900\n    spread: 0.02")
                .replace("ratio: 9", "ratio: 9\n    spread: 0.10\n    trade_mode: " + mode);
        MarketManager market = new MarketManager(LOG);
        market.load(List.of(category("farming", yaml, true)), 0.2, new EcoShopHook(tmp.toFile(), LOG));
        Curve wheat = market.get("minecraft:wheat").curve();
        assertTrue(9 * PricingEngine.buyPrice(wheat, wheat.floor()) >= 94 - 1e-9);
        assertTrue(9 * PricingEngine.sellPrice(wheat, wheat.ceiling()) <= 120 + 1e-9);
    }
}
