package com.mystipixel.royalbazaar.util;

import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An extra label for a plugin command, set in config.yml. Unlike a commands.yml alias, it runs the same
 * executor and tab completer, so players get the command's suggestions under the new name.
 */
public final class CommandAlias extends Command {

    private static final long LATE_CHECK_TICKS = 200;

    private final PluginCommand target;

    private CommandAlias(String label, PluginCommand target) {
        super(label, target.getDescription(), "/" + label, List.of());
        setPermission(target.getPermission());
        this.target = target;
    }

    @Override
    public boolean execute(@NotNull CommandSender sender, @NotNull String label, @NotNull String[] args) {
        return target.execute(sender, label, args);
    }

    @Override
    public @NotNull List<String> tabComplete(@NotNull CommandSender sender, @NotNull String alias, @NotNull String[] args) {
        return target.tabComplete(sender, alias, args);
    }

    /**
     * Registers each label for {@code target}. When the label is already mapped, Paper decides whether the
     * existing mapping is kept (the label is skipped) or replaced; both log a warning. A plugin that enables
     * later can still take the label, so the labels are checked again once the server has finished loading and a few seconds later.
     */
    public static void registerAll(Plugin plugin, PluginCommand target, List<String> labels) {
        String prefix = plugin.getName().toLowerCase(Locale.ROOT);
        CommandMap map = plugin.getServer().getCommandMap();
        Map<String, CommandAlias> registered = new LinkedHashMap<>();
        for (String raw : labels) {
            String label = raw.toLowerCase(Locale.ROOT).trim();
            if (label.isEmpty() || label.contains(" ") || label.contains(":")) {
                plugin.getLogger().warning("Ignoring command alias '" + raw + "': use one word without ':'.");
                continue;
            }
            Command previous = map.getCommand(label);
            CommandAlias alias = new CommandAlias(label, target);
            if (!map.register(label, prefix, alias)) {
                plugin.getLogger().warning("Command alias /" + label + " is taken by another command; only /"
                        + prefix + ":" + label + " opens this one.");
            } else if (previous != null) {
                plugin.getLogger().warning("Command alias /" + label + " replaces the mapping of /" + previous.getName() + ".");
                registered.put(label, alias);
            } else {
                registered.put(label, alias);
            }
        }
        if (!registered.isEmpty()) {
            // The first tick runs after every plugin has enabled. Some plugins (eco's) register their commands
            // a moment after that, so look once more a few seconds in; a label is reported once.
            Runnable check = () -> reportLost(plugin, map, prefix, registered);
            plugin.getServer().getScheduler().runTask(plugin, check);
            plugin.getServer().getScheduler().runTaskLater(plugin, check, LATE_CHECK_TICKS);
        }
    }

    // A label another plugin registered after this one no longer reaches the alias.
    private static void reportLost(Plugin plugin, CommandMap map, String prefix, Map<String, CommandAlias> registered) {
        registered.entrySet().removeIf(entry -> {
            String label = entry.getKey();
            Command current = map.getCommand(label);
            boolean lost = current != entry.getValue();
            if (lost) {
                plugin.getLogger().warning("Command alias /" + label + " was taken"
                        + (current == null ? "" : " by " + owner(current)) + " after startup; only /"
                        + prefix + ":" + label + " opens this one.");
            }
            return lost;
        });
    }

    // "EcoShop's /shop" when the command says which plugin it belongs to, else "/shop"
    private static String owner(Command command) {
        if (command instanceof PluginIdentifiableCommand identifiable && identifiable.getPlugin() != null) {
            return identifiable.getPlugin().getName() + "'s /" + command.getName();
        }
        return "/" + command.getName();
    }
}
