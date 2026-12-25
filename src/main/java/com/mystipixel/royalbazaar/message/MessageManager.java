package com.mystipixel.royalbazaar.message;

import com.mystipixel.royalbazaar.config.Currency;
import com.mystipixel.royalbazaar.config.YamlFiles;
import com.mystipixel.royalbazaar.util.Text;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Loads {@code messages.yml}. Every key has an inline fallback, so the file is optional. */
public final class MessageManager {

    private static final String FILE = "messages.yml";

    private final JavaPlugin plugin;
    private final YamlFiles files;
    private final Supplier<String> currency;
    private FileConfiguration messages;

    public MessageManager(JavaPlugin plugin, YamlFiles files, Supplier<String> currency) {
        this.plugin = plugin;
        this.files = files;
        this.currency = currency;
        saveDefault();
        reload();
    }

    public void reload() {
        this.messages = files.read(FILE);
    }

    private void saveDefault() {
        if (!new File(plugin.getDataFolder(), FILE).exists()) {
            plugin.saveResource(FILE, false);
        }
    }

    public String prefix() {
        return messages.getString("prefix", "");
    }

    public String get(String key, String fallback) {
        return Currency.apply(currency.get(), messages.getString(key, fallback));
    }

    // a list key; a plain string there counts as a one-line list
    public List<String> lines(String key, List<String> fallback) {
        if (messages.isList(key)) {
            return messages.getStringList(key);
        }
        return messages.isString(key) ? List.of(messages.getString(key)) : fallback;
    }

    public String format(String key, String fallback, Map<String, String> placeholders) {
        String value = get(key, fallback);
        for (Map.Entry<String, String> e : placeholders.entrySet()) {
            value = value.replace("{" + e.getKey() + "}", e.getValue());
        }
        return value;
    }

    public Component component(String key, String fallback) {
        return Text.chat(prefix() + get(key, fallback));
    }

    public Component component(String key, String fallback, Map<String, String> placeholders) {
        return Text.chat(prefix() + format(key, fallback, placeholders));
    }

    public void send(CommandSender sender, String key, String fallback) {
        sender.sendMessage(component(key, fallback));
    }

    public void send(CommandSender sender, String key, String fallback, Map<String, String> placeholders) {
        sender.sendMessage(component(key, fallback, placeholders));
    }
}
