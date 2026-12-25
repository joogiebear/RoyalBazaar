package com.mystipixel.royalbazaar.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CurrencyTest {

    @Test
    void theDollarSignInFrontOfAPlaceholderBecomesTheConfiguredText() {
        assertEquals("&aBuy &a{buy} coins", Currency.apply("%amount% coins", "&aBuy &a${buy}"));
        assertEquals("&7&e€%rbazaar_low_7d% &7- &a€%rbazaar_high_7d%",
                Currency.apply("€", "&7&e$%rbazaar_low_7d% &7- &a$%rbazaar_high_7d%"), "a bare symbol goes in front");
        assertEquals("{buy}", Currency.apply("", "${buy}"));
        assertEquals("US$ {buy}\\", Currency.apply("US$ %amount%\\", "${buy}"));
        assertEquals("${buy}", Currency.apply(Currency.DEFAULT, "${buy}"));
    }

    @Test
    void anOwnersOwnTextIsLeftAlone() {
        for (String own : List.of("&a{buy} gems", "costs $5", "$ {buy}", "%rbazaar_buy_price%$")) {
            assertEquals(own, Currency.apply("%amount% coins", own));
        }
        assertNull(Currency.apply("€", (String) null));
    }

    private static Map<String, Object> values(YamlConfiguration yaml) {
        Map<String, Object> out = yaml.getValues(true);
        out.values().removeIf(ConfigurationSection.class::isInstance);
        return out;
    }

    @Test
    void everyShippedMenuFollowsTheSettingAndNothingElseChanges() {
        File[] menus = new File("src/main/resources/gui").listFiles((dir, name) -> name.endsWith(".yml"));
        assertEquals(9, menus.length);
        for (File file : menus) {
            YamlConfiguration menu = YamlConfiguration.loadConfiguration(file);
            YamlConfiguration same = Currency.apply(Currency.DEFAULT, menu);
            assertEquals(values(menu), values(same), file.getName());
            String text = Currency.apply("%amount% coins", menu).saveToString();
            assertFalse(text.contains("$"), file.getName());
            assertEquals(menu.getMapList("slots").size(), same.getMapList("slots").size());
        }
        YamlConfiguration product = Currency.apply("%amount% coins",
                YamlConfiguration.loadConfiguration(new File("src/main/resources/gui/bazaar_product.yml")));
        assertTrue(product.getMapList("slots").stream().map(Map::toString)
                .anyMatch(slot -> slot.contains("&a%rbazaar_buy_price% coins")));
    }
}
