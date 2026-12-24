package com.mystipixel.royalbazaar.config;

import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.Yaml;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Reads the plugin's YAML files other than {@code config.yml}. A file with a mistake in it never reads as an
 * empty one: the copy from before stays in use. At startup there is none, so a menu or message file falls back
 * to the one in the jar and any other file is left out. Each problem is logged and collected for the reload
 * command. Main thread only.
 */
public final class YamlFiles {

    private final File folder;
    private final Function<String, InputStream> resources;
    private final Logger logger;
    private final Map<String, YamlConfiguration> lastGood = new HashMap<>();
    private final Set<String> problems = new LinkedHashSet<>();

    /** @param resources opens the jar's copy of a file, or returns null when it has none */
    public YamlFiles(File folder, Function<String, InputStream> resources, Logger logger) {
        this.folder = folder;
        this.resources = resources;
        this.logger = logger;
    }

    /**
     * The file as it is now, or the last copy that could be read. A missing file reads as empty. Null when the
     * file can't be read, never could be, and the jar has no copy.
     *
     * @param name path inside the plugin folder, e.g. {@code gui/bazaar_buy.yml}
     */
    public YamlConfiguration read(String name) {
        return read(name, true);
    }

    /**
     * As {@link #read}, but never the jar's copy: null for a file that could not be read yet. For files whose
     * defaults would do harm, such as categories, where they are prices players could trade at.
     */
    public YamlConfiguration readOwn(String name) {
        return read(name, false);
    }

    private YamlConfiguration read(String name, boolean mayUseShipped) {
        File file = new File(folder, name);
        if (!file.exists()) {
            return new YamlConfiguration();
        }
        try {
            YamlConfiguration yaml = Yaml.parse(file, name);
            lastGood.put(name, yaml);
            return yaml;
        } catch (BadYamlException e) {
            YamlConfiguration before = lastGood.get(name);
            YamlConfiguration instead = before != null ? before : mayUseShipped ? shipped(name) : null;
            if (problems.add(e.getMessage())) {
                logger.severe(e.getMessage() + ". " + (before != null ? "The version from before stays in use."
                        : instead != null ? "The default version is used until it is fixed."
                        : "The file is left out until it is fixed."));
            }
            return instead;
        }
    }

    /** The problems found since the last call, one line each. */
    public List<String> takeProblems() {
        List<String> out = new ArrayList<>(problems);
        problems.clear();
        return out;
    }

    private YamlConfiguration shipped(String name) {
        try (InputStream in = resources.apply(name)) {
            return in == null ? null : Yaml.parse(new InputStreamReader(in, StandardCharsets.UTF_8), name);
        } catch (IOException | BadYamlException e) {
            return null;
        }
    }
}
