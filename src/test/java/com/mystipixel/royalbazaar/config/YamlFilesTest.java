package com.mystipixel.royalbazaar.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class YamlFilesTest {

    private static final String BROKEN = "title: 'a\n\tb: [";

    @TempDir
    Path folder;
    private YamlFiles files;

    @BeforeEach
    void setup() {
        files = new YamlFiles(folder.toFile(), name -> name.equals("menu.yml")
                ? new ByteArrayInputStream("title: shipped".getBytes(StandardCharsets.UTF_8)) : null,
                Logger.getLogger("YamlFilesTest"));
    }

    @Test
    void aFileBrokenLaterKeepsItsLastGoodCopy() throws Exception {
        Files.writeString(folder.resolve("menu.yml"), "title: mine");
        assertEquals("mine", files.read("menu.yml").getString("title"));
        assertEquals(List.of(), files.takeProblems());
        Files.writeString(folder.resolve("menu.yml"), BROKEN);
        assertEquals("mine", files.read("menu.yml").getString("title"));
        assertEquals(1, files.takeProblems().size());
        assertEquals(List.of(), files.takeProblems(), "reported once per reload");
        assertEquals(BROKEN, Files.readString(folder.resolve("menu.yml")), "never overwritten");
    }

    @Test
    void aFileBrokenFromTheStartUsesTheShippedCopyOrIsLeftOut() throws Exception {
        Files.writeString(folder.resolve("menu.yml"), BROKEN);
        Files.writeString(folder.resolve("custom.yml"), BROKEN);
        assertEquals("shipped", files.read("menu.yml").getString("title"));
        assertNull(files.read("custom.yml"));
        assertEquals(2, files.takeProblems().size());
    }

    @Test
    void aBrokenPriceFileNeverFallsBackToTheShippedPrices() throws Exception {
        Files.writeString(folder.resolve("menu.yml"), BROKEN);
        assertNull(files.readOwn("menu.yml"));
        Files.writeString(folder.resolve("menu.yml"), "title: mine");
        files.readOwn("menu.yml");
        Files.writeString(folder.resolve("menu.yml"), BROKEN);
        assertEquals("mine", files.readOwn("menu.yml").getString("title"), "a reload keeps the last good copy");
    }

    @Test
    void aMissingFileReadsAsEmpty() {
        assertTrue(files.read("menu.yml").getKeys(false).isEmpty());
        assertEquals(List.of(), files.takeProblems());
    }
}
