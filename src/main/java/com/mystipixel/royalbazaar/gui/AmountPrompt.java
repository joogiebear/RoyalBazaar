package com.mystipixel.royalbazaar.gui;

import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.TradeResult;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.OrderService;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Map;

/**
 * Custom amount flow: read a number from a text dialog (main-thread callback), run the trade, reopen
 * the product page. For an order: read the amount, then the price, then show the order to confirm.
 */
public final class AmountPrompt {

    private final BazaarService service;
    private final OrderService orders;
    private final MarketManager market;
    private final GuiManager gui;
    private final MessageManager messages;
    private final TextInput textInput;

    public AmountPrompt(BazaarService service, OrderService orders, MarketManager market, GuiManager gui,
                        MessageManager messages, TextInput textInput) {
        this.service = service;
        this.orders = orders;
        this.market = market;
        this.gui = gui;
        this.messages = messages;
        this.textInput = textInput;
    }

    public void begin(Player player, String itemId, boolean buy) {
        if (itemId == null) {
            return;
        }
        List<String> title = buy
                ? messages.lines("input.amount-buy", List.of("&fBuy a custom amount", "&7How many do you want to buy?"))
                : messages.lines("input.amount-sell", List.of("&fSell a custom amount", "&7How many do you want to sell?"));
        textInput.request(player, title, typed -> finish(player, itemId, buy, typed));
    }

    // typed is null when no answer is coming
    private void finish(Player player, String itemId, boolean buy, String typed) {
        if (typed == null) {
            if (textInput.mayOpenMenu(player)) gui.openProduct(player, itemId);
            return;
        }
        if (typed.isBlank() || typed.equalsIgnoreCase("cancel")) {
            gui.openProduct(player, itemId);      // cancelled: back where they were
            return;
        }
        long amount;
        try {
            amount = Long.parseLong(typed.replace(",", "").trim());
        } catch (NumberFormatException e) {
            messages.send(player, "not-a-number", "&cNot a number.");
            gui.openProduct(player, itemId);
            return;
        }
        if (amount <= 0) {
            messages.send(player, "amount-positive", "&cAmount must be positive.");
            gui.openProduct(player, itemId);
            return;
        }
        (buy ? service.buy(player, itemId, amount) : service.sell(player, itemId, amount)).thenAccept(r -> {
            if (r.ok()) {
                messages.send(player, "trade.done", "&aDone: &f{amount} &7for &e${total}",
                        Map.of("amount", String.valueOf(r.filled()),
                                "total", String.format("%,.2f", r.total())));
            } else {
                EffectDispatcher.sendFailure(messages, player, r);
            }
            if (textInput.mayOpenMenu(player)) {
                gui.openProduct(player, itemId);
            }
        });
    }

    public void beginOrder(Player player, String itemId, TradeSide side) {
        MarketItem item = itemId == null ? null : market.get(itemId);
        if (item == null) {
            return;
        }
        if (!orders.enabled()) {
            messages.send(player, "trade.failed", "&c{reason}",
                    Map.of("reason", messages.get("orders.turned-off", "Buy and sell orders are turned off.")));
            return;
        }
        List<String> title = side == TradeSide.BUY
                ? messages.lines("input.order-amount-buy", List.of("&fPlace a buy order", "&7How many do you want to buy?"))
                : messages.lines("input.order-amount-sell", List.of("&fPlace a sell order", "&7How many do you want to sell?"));
        textInput.request(player, title, typed -> {
            Double amount = number(player, itemId, typed);
            if (amount == null) {
                return;
            }
            if (amount != Math.rint(amount) || amount > Integer.MAX_VALUE) {
                messages.send(player, "not-a-number", "&cNot a number.");
                gui.openProduct(player, itemId);
                return;
            }
            askPrice(player, item, side, amount.longValue());
        });
    }

    private void askPrice(Player player, MarketItem item, TradeSide side, long amount) {
        String price = orders.currentPrice(item, side);
        List<String> title = (side == TradeSide.BUY
                ? messages.lines("input.order-price-buy", List.of("&fPlace a buy order",
                        "&7The most you want to pay for one.", "&7It costs ${price} right now."))
                : messages.lines("input.order-price-sell", List.of("&fPlace a sell order",
                        "&7The least you want to get for one.", "&7It sells for ${price} right now.")))
                .stream().map(line -> line.replace("{price}", price)).toList();
        textInput.request(player, title, typed -> {
            Double limit = number(player, item.id(), typed);
            if (limit == null) {
                return;
            }
            double rounded = OrderService.roundPrice(limit);
            String problem = orders.problemWith(side, item.id(), amount, rounded);
            if (problem != null) {
                messages.send(player, "trade.failed", "&c{reason}", Map.of("reason", problem));
                gui.openProduct(player, item.id());
                return;
            }
            gui.openOrderConfirm(player, item.id(), new OpenView.OrderDraft(side, amount, rounded));
        });
    }

    // what was typed, or null after going back to the product page
    private Double number(Player player, String itemId, String typed) {
        if (typed == null) {
            if (textInput.mayOpenMenu(player)) {
                gui.openProduct(player, itemId);
            }
            return null;
        }
        if (typed.isBlank() || typed.equalsIgnoreCase("cancel")) {
            gui.openProduct(player, itemId);
            return null;
        }
        double number;
        try {
            number = Double.parseDouble(typed.replace(",", "").trim());
        } catch (NumberFormatException e) {
            number = Double.NaN;
        }
        if (!Double.isFinite(number)) {
            messages.send(player, "not-a-number", "&cNot a number.");
        } else if (number <= 0) {
            messages.send(player, "amount-positive", "&cAmount must be positive.");
        } else {
            return number;
        }
        gui.openProduct(player, itemId);
        return null;
    }
}
