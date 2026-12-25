package com.mystipixel.royalbazaar.data;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;

import static org.junit.jupiter.api.Assertions.*;

class MySql8LoginTest {

    @Test
    void theShippedConfigCanLogInToMySql8() {
        YamlConfiguration shipped = YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
        assertEquals(BazaarDatabase.DEFAULT_PROPERTIES, shipped.getString("storage.mysql.properties"));
    }

    @Test
    void aConfigWithTheOldDefaultGetsTheNewOne() {
        assertEquals(BazaarDatabase.DEFAULT_PROPERTIES, after("useSSL=false"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "useSSL=true", "useSSL=false&serverTimezone=UTC"})
    void otherPropertiesStayAsWritten(String own) {
        assertEquals(own, after(own));
    }

    private static String after(String properties) {
        YamlConfiguration storage = new YamlConfiguration();
        storage.set("mysql.properties", properties);
        BazaarDatabase.allowMysql8Login(storage);
        return storage.getString("mysql.properties");
    }
}
