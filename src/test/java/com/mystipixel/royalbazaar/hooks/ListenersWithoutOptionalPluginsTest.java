package com.mystipixel.royalbazaar.hooks;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Bukkit reads every method of a listener when it registers it, which fails if one names a missing plugin's class. */
class ListenersWithoutOptionalPluginsTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "com.mystipixel.royalbazaar.RoyalBazaarPlugin",
            "com.mystipixel.royalbazaar.gui.BazaarGuiListener",
            "com.mystipixel.royalbazaar.gui.TextInput",
            "com.mystipixel.royalbazaar.hooks.LibreforgeTriggers",
            "com.mystipixel.royalbazaar.hooks.SkyblockGate",
            "com.mystipixel.royalbazaar.service.OrderListener",
            "com.mystipixel.royalbazaar.service.ReturnsListener"})
    void listenerCanBeRegistered(String name) throws Exception {
        URL classes = LibreforgeTriggers.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader loader = new WithoutOptionalPlugins(classes, getClass().getClassLoader())) {
            Class<?> listener = loader.loadClass(name);
            assertSame(loader, listener.getClassLoader());
            assertDoesNotThrow(listener::getDeclaredMethods);
            assertDoesNotThrow(listener::getMethods);
        }
    }

    private static final class WithoutOptionalPlugins extends URLClassLoader {

        WithoutOptionalPlugins(URL classes, ClassLoader parent) {
            super(new URL[]{classes}, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("com.willfp.") || name.startsWith("com.mystipixel.royalskyblock.")
                    || name.startsWith("com.mystipixel.royalsacks.")) {
                throw new ClassNotFoundException(name);
            }
            if (name.startsWith("com.mystipixel.royalbazaar.")) {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
            return super.loadClass(name, resolve);
        }
    }
}
