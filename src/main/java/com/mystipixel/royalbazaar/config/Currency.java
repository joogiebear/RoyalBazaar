package com.mystipixel.royalbazaar.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code currency} from config.yml: how amounts of money are written. The menu and message files mark them with a
 * {@code $} right before a placeholder; that dollar sign becomes the configured text. Anything else in those files
 * stays as the owner wrote it.
 */
public final class Currency {

    public static final String DEFAULT = "$%amount%";

    private static final String AMOUNT = "%amount%";
    private static final Pattern MARKED = Pattern.compile("\\$(%rbazaar_\\w+%|\\{\\w+})");

    private Currency() {
    }

    /** {@code text} with every marked amount written as {@code format} says; one without %amount% goes in front. */
    public static String apply(String format, String text) {
        if (text == null || format.equals(DEFAULT) || text.indexOf('$') < 0) {
            return text;
        }
        String around = format.contains(AMOUNT) ? format : format + AMOUNT;
        return MARKED.matcher(text).replaceAll(m -> Matcher.quoteReplacement(around.replace(AMOUNT, m.group(1))));
    }

    /** A copy of a menu file with {@link #apply} done on every text in it. */
    public static YamlConfiguration apply(String format, YamlConfiguration menu) {
        YamlConfiguration out = new YamlConfiguration();
        copy(format, menu, out);
        return out;
    }

    private static void copy(String format, ConfigurationSection from, ConfigurationSection to) {
        for (String key : from.getKeys(false)) {
            if (from.get(key) instanceof ConfigurationSection section) {
                copy(format, section, to.createSection(key));
            } else {
                to.set(key, value(format, from.get(key)));
            }
        }
    }

    private static Object value(String format, Object value) {
        if (value instanceof String text) {
            return apply(format, text);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(entry -> value(format, entry)).toList();
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            map.forEach((key, entry) -> out.put(key, value(format, entry)));
            return out;
        }
        return value;
    }
}
