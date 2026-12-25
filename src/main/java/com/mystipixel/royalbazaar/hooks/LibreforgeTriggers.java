package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.market.TradeSide;
import com.willfp.libreforge.DispatcherKt;
import com.willfp.libreforge.triggers.Trigger;
import com.willfp.libreforge.triggers.TriggerData;
import com.willfp.libreforge.triggers.TriggerParameter;
import com.willfp.libreforge.triggers.Triggers;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The libreforge triggers {@code bazaar_buy} and {@code bazaar_sell}, for EcoQuests, EcoSkills, EcoBattlepass and
 * the rest. {@code text} is the listing id, {@code value} the amount traded, {@code alt_value} the coins and
 * {@code item} the item. Does nothing without libreforge, which eco plugins load while the server starts, so it is
 * waited for.
 */
public final class LibreforgeTriggers implements Listener {

    public static final String LIBREFORGE = "libreforge";

    private final Logger logger;
    // null until registered; its class needs libreforge
    private Registered registered;
    private boolean failed;

    public LibreforgeTriggers(Logger logger) {
        this.logger = logger;
    }

    public void registerIfEnabled(Plugin libreforge) {
        if (registered != null || failed || libreforge == null || !libreforge.isEnabled()) {
            return;
        }
        try {
            registered = new Registered();
            logger.info("libreforge detected: triggers bazaar_buy and bazaar_sell enabled.");
        } catch (RuntimeException | LinkageError e) {
            failed = true;
            logger.log(Level.WARNING, "Could not add the bazaar_buy and bazaar_sell triggers to this version of"
                    + " libreforge. Trading is not affected.", e);
        }
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals(LIBREFORGE)) {
            registerIfEnabled(event.getPlugin());
        }
    }

    public void fire(Player player, TradeSide side, String itemId, ItemStack item, long amount, double total) {
        if (registered == null || failed || !player.isOnline()) {
            return;
        }
        try {
            registered.fire(player, side, itemId, item, amount, total);
        } catch (LinkageError e) {
            failed = true;
            logger.log(Level.WARNING, "The bazaar_buy and bazaar_sell triggers don't work with this version of"
                    + " libreforge. Trading is not affected.", e);
        }
    }

    // Bukkit reads the signature of every method of a listener, so libreforge types may only appear in here
    static final class Registered {

        private final TradeTrigger buy = new TradeTrigger("bazaar_buy", "Fires when a player buys from the Bazaar.");
        private final TradeTrigger sell = new TradeTrigger("bazaar_sell", "Fires when a player sells to the Bazaar.");

        Registered() {
            Triggers.INSTANCE.register(buy);
            Triggers.INSTANCE.register(sell);
        }

        void fire(Player player, TradeSide side, String itemId, ItemStack item, long amount, double total) {
            TriggerData data = data(player, itemId, item, amount, total);
            (side == TradeSide.BUY ? buy : sell).dispatch(data.getDispatcher(), data, null, false);
        }

        static TriggerData data(Player player, String itemId, ItemStack item, long amount, double total) {
            return new TriggerData(DispatcherKt.toDispatcher(player), player, null, null, null, player.getLocation(),
                    null, null, item, itemId, amount, total);
        }
    }

    private static final class TradeTrigger extends Trigger {

        private final String description;

        TradeTrigger(String id, String description) {
            super(id);
            this.description = description;
        }

        @Override
        public Set<TriggerParameter> getParameters() {
            return Set.of(TriggerParameter.PLAYER, TriggerParameter.LOCATION, TriggerParameter.ITEM,
                    TriggerParameter.TEXT, TriggerParameter.VALUE, TriggerParameter.ALT_VALUE);
        }

        @Override
        public String getDescription() {
            return description;
        }
    }
}
