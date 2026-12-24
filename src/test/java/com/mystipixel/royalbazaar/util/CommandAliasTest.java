package com.mystipixel.royalbazaar.util;

import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CommandAliasTest {

    private final CommandMap map = mock(CommandMap.class);
    private final org.bukkit.scheduler.BukkitScheduler scheduler = mock(org.bukkit.scheduler.BukkitScheduler.class);
    private final Logger logger = mock(Logger.class);
    private final Plugin plugin = mock(Plugin.class);
    private final PluginCommand target = mock(PluginCommand.class);

    CommandAliasTest() {
        Server server = mock(Server.class);
        when(server.getCommandMap()).thenReturn(map);
        when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getName()).thenReturn("Plugin");
        when(plugin.getLogger()).thenReturn(logger);
        when(target.getDescription()).thenReturn("");
    }

    @Test void anAliasRunsAndCompletesLikeItsCommand() {
        when(map.register(anyString(), anyString(), any())).thenReturn(true);
        CommandAlias.registerAll(plugin, target, List.of(" Shop "));
        ArgumentCaptor<Command> registered = ArgumentCaptor.forClass(Command.class);
        verify(map).register(eq("shop"), eq("plugin"), registered.capture());

        CommandSender sender = mock(CommandSender.class);
        String[] args = {"sell"};
        when(target.tabComplete(sender, "shop", args)).thenReturn(List.of("sellall"));
        assertEquals(List.of("sellall"), registered.getValue().tabComplete(sender, "shop", args));
        registered.getValue().execute(sender, "shop", args);
        verify(target).execute(sender, "shop", args);
    }

    @Test void aRegisteredAliasNamesItsTargetSoNameBasedGatesSeeIt() {
        when(target.getName()).thenReturn("bazaar");
        ArgumentCaptor<Command> registered = ArgumentCaptor.forClass(Command.class);
        // while the map registers it, the alias must not claim the target's name as a label of its own
        when(map.register(anyString(), anyString(), registered.capture())).thenAnswer(i -> {
            assertTrue(((Command) i.getArgument(2)).getAliases().isEmpty());
            return true;
        });
        CommandAlias.registerAll(plugin, target, List.of("shop"));
        assertEquals("shop", registered.getValue().getName());
        assertEquals(List.of("bazaar"), registered.getValue().getAliases());
    }

    @Test void aTakenOrInvalidLabelIsReported() {
        when(map.register(anyString(), anyString(), any())).thenReturn(false);
        CommandAlias.registerAll(plugin, target, List.of("taken", "two words"));
        verify(map, times(1)).register(anyString(), anyString(), any());
        ArgumentCaptor<String> warnings = ArgumentCaptor.forClass(String.class);
        verify(logger, times(2)).warning(warnings.capture());
        assertTrue(warnings.getAllValues().get(0).contains("/taken"));
    }

    @Test void replacingAnotherCommandsAliasIsReported() {
        Command other = mock(Command.class);
        when(other.getName()).thenReturn("other");
        when(map.getCommand("shop")).thenReturn(other);
        when(map.register(anyString(), anyString(), any())).thenReturn(true);
        CommandAlias.registerAll(plugin, target, List.of("shop"));
        ArgumentCaptor<String> warning = ArgumentCaptor.forClass(String.class);
        verify(logger).warning(warning.capture());
        assertTrue(warning.getValue().contains("/other"));
    }

    @Test void aLabelTakenByALaterPluginIsReportedOnceTheServerHasLoaded() {
        when(map.register(anyString(), anyString(), any())).thenReturn(true);
        CommandAlias.registerAll(plugin, target, List.of("shop", "store"));
        ArgumentCaptor<Command> registered = ArgumentCaptor.forClass(Command.class);
        verify(map).register(eq("store"), eq("plugin"), registered.capture());
        ArgumentCaptor<Runnable> afterLoad = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTask(eq(plugin), afterLoad.capture());
        verify(logger, never()).warning(anyString());

        Command other = mock(Command.class);
        when(other.getName()).thenReturn("other");
        when(map.getCommand("shop")).thenReturn(other);
        when(map.getCommand("store")).thenReturn(registered.getValue());
        afterLoad.getValue().run();

        ArgumentCaptor<String> warning = ArgumentCaptor.forClass(String.class);
        verify(logger).warning(warning.capture());
        assertTrue(warning.getValue().contains("/shop") && warning.getValue().contains("/other"));

        // the later check sees the same state and says nothing more; a label taken since then is reported
        ArgumentCaptor<Runnable> later = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTaskLater(eq(plugin), later.capture(), anyLong());
        later.getValue().run();
        verify(logger, times(1)).warning(anyString());
        when(map.getCommand("store")).thenReturn(other);
        later.getValue().run();
        verify(logger, times(2)).warning(anyString());
    }
}
