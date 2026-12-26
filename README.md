# RoyalBazaar

A Hypixel-style **Bazaar** for Paper: a commodity market with algorithmic dynamic pricing, built for
the eco suite.

Where [RoyalAuctions](https://github.com/RoyalMCPlugins/RoyalAuctions) handles *one-off* items, the
Bazaar handles the things players trade constantly — cobblestone, wheat, mob drops, enchanted
materials. Different problem, different UI.

Part of a suite with [RoyalBank](https://github.com/RoyalMCPlugins/RoyalBank),
[RoyalAuctions](https://github.com/RoyalMCPlugins/RoyalAuctions) and
[EconGuard](https://github.com/RoyalMCPlugins/EconGuard).

---

## Contents

- [Why not an order book](#why-not-an-order-book)
- [The pricing model](#the-pricing-model)
- [Requirements](#requirements)
- [Install](#install)
- [Commands & permissions](#commands--permissions)
- [Items and pricing config](#items-and-pricing-config)
- [Buy and sell orders](#buy-and-sell-orders)
- [EcoShop anchoring](#ecoshop-anchoring)
- [Menus](#menus)
- [Storage](#storage)
- [With RoyalSkyblock](#with-royalskyblock)
- [Integrations](#integrations)
- [Building](#building)
- [Gotchas](#gotchas)

---

## Why not an order book

Real Hypixel's bazaar is an order book — players place buy and sell orders and trade against *each
other*. That needs **liquidity**. Hypixel has tens of thousands of concurrent players; your server
almost certainly doesn't. On a normal server an order book is a ghost town: nobody to trade against,
so nothing fills, and the feature is dead on arrival.

RoyalBazaar instead makes the **server the counterparty**, always, with infinite depth. There is
always a price to buy at and a price to sell at, whether 200 players are online or 2. The prices
still move with supply and demand — that's what the engine below is for.

Players can still name their own price, with [buy and sell orders](#buy-and-sell-orders) (off by default). Those
wait for the bazaar's price and then trade with the server, so they fill with two players online as well.

---

## The pricing model

Each item has a **mid price**. Buying pushes it up, selling pushes it down, along an exponential
curve:

```
mid' = mid × e^(±q / E)
```

The crucial part: **cost and proceeds are the integral along that curve**, not `quantity × price`:

```
buy  cost     = E × mid × (e^( q/E) − 1) × (1 + spread/2)
sell proceeds = E × mid × (1 − e^(−q/E)) × (1 − spread/2)
```

Which gives three properties that matter:

- **Small trades feel normal.** When `q ≪ E`, `e^(q/E) ≈ 1 + q/E`, so cost ≈ `q × price`. Linear,
  unsurprising.
- **Whales price themselves out.** Dumping 100k of an item craters the price *on yourself* — each
  marginal unit sells for less than the last. You cannot drain the market at a flat price.
- **No arbitrage loop exists.** A round trip loses to the spread **and** to your own market impact:
  you buy (pushing the price up against yourself), then sell (pushing it back down). This isn't a
  rule patched on top to stop exploiters — the maths makes it impossible.

**`elasticity` (E)** is the knob that matters most per item: high = stable staple (cobblestone),
low = volatile rare (netherite).

**Mean reversion** pulls each price back toward its `base_price` every tick, in log space, so a panic
sell recovers over time instead of staying crashed:

```
mid = clamp( mid × e^((ln(base) − ln(mid)) × reversion_rate), floor, ceiling )
```

**Floor and ceiling caps** are a hard backstop — clamped after every trade *and* every tick, so no
formula edge case can send a price to 0 or ∞.

### A worked example

`base = 100`, `E = 50,000`, `spread = 5%`:

| Trade | Cost | New mid |
|---|---|---|
| Buy 64 | ~$6,565 | 100.13 — barely moves ✅ normal play |
| Buy 100,000 | ~$32.7M | 739 — the curve punishes the whale ✅ |

---

## Requirements

| | |
|---|---|
| **Server** | Paper 26.2 or newer (Java 25) |
| **Required** | Vault **and an economy provider** (EssentialsX, CMI, an EcoBits currency with `vault: true`, …) |
| **Optional** | eco (for `ecoitems:` items), EcoShop (for price anchoring), EconGuard, PlaceholderAPI, RoyalMayors, RoyalLevels |

Runs without the eco suite — you just lose custom items and EcoShop anchoring.

## Install

1. Drop `RoyalBazaar.jar` into `plugins/`.
2. Start the server. Configs generate on first run.
3. `/bz`.

## Commands & permissions

Base command `/bazaar`, aliases **`/bz`**, `/rbazaar`.
Add more names (`/shop`, for example) with `command-aliases` in `config.yml`; they keep the command's
tab completion and apply on restart.

| Command | |
|---|---|
| `/bz` | Open the bazaar |
| `/bz <category>` | Open a category by its id or one of its `aliases` |
| `/bz price <item>` | Show an item's live buy / sell / mid |
| `/bz reload` | **Admin.** Reload config, categories, menus |
| `/bz admin <set\|reset\|freeze\|unfreeze> <item> [mid]` | **Admin.** Set, reset or freeze an item's price on every server |
| `/bz history` | Your own trades, newest first |
| `/bz orders` | Your buy and sell orders: collect or cancel them |
| `/bz order <buy\|sell> <item> <amount> <price>` | Place an order; the price is for one item |
| `/bz admin history <player> [page]` | **Admin.** A player's trades, also when they are offline |
| `/bz admin flow [item]` | **Admin.** Coins the bazaar paid out and took in over the last 24 hours, in all and for the items that created the most, or for one item |
| `/bz admin orders <player>` | **Admin.** A player's orders, on every profile |
| `/bz admin order-settle <hand-over> <done\|undo>` | **Admin.** Decide a trade or hand-over a crash left unclear (see [After a crash](#after-a-crash)) |
| `/bz admin order-give <order> <player>` | **Admin.** Give an order to the profile a player is on now, unless that is Ironman |
| `/bz admin old-data [player]` | **Admin.** Who still has orders or items from before RoyalSkyblock was added; with a name, move theirs to a profile |
| `/bz admin skyblock-removed [confirm]` | **Admin.** Say that RoyalSkyblock was removed for good (see [With RoyalSkyblock](#with-royalskyblock)) |
| `/bz admin hand-back <player> [profile]` | **Admin.** After that: give a player what they had on a profile; without a profile, list them |
| `/bz admin` | **Admin.** Opens the admin menu another plugin registered (`BazaarMenu`), else shows the usage |

| Node | Default |
|---|---|
| `royalbazaar.use` | `true` |
| `royalbazaar.admin` | `op` |

---

## Items and pricing config

The bundled `categories/` are **vanilla-only** — 338 items across farming, mining, combat, woods &
fishes and oddities — so a fresh install works on any server without EcoItems. `oddities.yml` carries
a commented EcoItems example showing `base_price: auto` and the NPC anchors; uncomment it only if
that plugin is installed.

One file per category in `categories/`. The file name is the category id.

```yaml
# categories/mining.yml
name: "&bMining"
icon: "minecraft:iron_pickaxe"
slot: 13                  # where this category sits in the icon grid

defaults:                 # every item inherits these unless it overrides them
  spread: 0.05            # 5% gap between buy and sell — your margin + inflation sink
  elasticity: 40000       # units to move the price by a factor of e (higher = more stable)
  reversion_rate: 0.02    # fraction pulled back toward base each tick
  floor_pct: 0.4          # price never below 40% of base
  ceiling_pct: 3.0        # price never above 300% of base

items:
  cobblestone:
    item: "minecraft:cobblestone"
    base_price: 2.0
    elasticity: 100000    # staple — very stable

  diamond:
    item: "minecraft:diamond"
    base_price: 100.0
    elasticity: 20000     # rarer — more volatile
    ceiling_pct: 5.0

  enchanted_cobblestone:
    item: "ecoitems:enchanted_cobblestone"     # note: ecoitems: is PLURAL
    base_price: 320.0
```

Adding an item is one block. Removing it is deleting the block. The `defaults:` block is what stops
300 items from repeating the same five tuning lines.

### Native item components

`item:` also accepts Paper's `/give` component syntax, for example
`'minecraft:potion[minecraft:potion_contents={potion:"minecraft:healing"}]'`. Such a listing compares
the complete item (apart from `trading.ignored-data-namespaces`), so other potion effects,
strengths, names or custom data do not match. Plain material ids and eco lookups keep their existing
behavior.

### Linking items that craft into each other

Every item has a price of its own, so an iron block can drift away from nine ingots, and players can then
craft one into the other for a profit. `linked_to` gives them one shared price:

```yaml
  iron_block:
    item: "minecraft:iron_block"
    linked_to: "minecraft:iron_ingot"
    ratio: 9                # one block is always worth nine ingots
```

A linked item needs no `base_price`; its base, limits, elasticity and reversion come from the other item, and
`spread`, `trade_mode`, `group`, `display` and `sell_all` stay its own. Trading either one moves both, and
freezing or setting the price of either one does so for both. With the EcoShop guard on, the shared price stays
inside EcoShop's prices for every item in the family. The other item can be in any category but can't be linked
itself: link the whole family to one item. If you remove a link later, the item goes back to the price and freeze it
had before; `/bz admin reset <item>` starts it at its base price instead.

The shipped categories link every item to its storage block (and nuggets to their ingot). Category files are never
changed on a server that already has them, so add the links there yourself: replace the block's `base_price` with
`linked_to` and `ratio`, then run `/bazaar reload`. These are the shipped ones, in the
same order on both sides:

| linked to | items (ratio) |
|---|---|
| `iron_ingot` | `iron_block` (9), `iron_nugget` (0.111111111111) |
| `gold_ingot` | `gold_block` (9), `gold_nugget` (0.111111111111) |
| `raw_iron`, `copper_ingot`, `coal`, `redstone` | `raw_iron_block`, `copper_block`, `coal_block`, `redstone_block` (9) |
| `lapis_lazuli`, `emerald`, `diamond`, `netherite_ingot` | `lapis_block`, `emerald_block`, `diamond_block`, `netherite_block` (9) |
| `wheat`, `slime_ball`, `dried_kelp`, `bone_meal` | `hay_block`, `slime_block`, `dried_kelp_block`, `bone_block` (9) |
| `melon_slice`, `nether_wart`, `ice` | `melon`, `nether_wart_block`, `packed_ice` (9) |
| `quartz`, `glowstone_dust`, `clay_ball`, `snowball`, `amethyst_shard` | `quartz_block`, `glowstone`, `clay`, `snow_block`, `amethyst_block` (4) |

### Buy-only and sell-only items

`trade_mode` sets which way players can trade an item, from the player's side: `both` (the default),
`buy_only` or `sell_only`. Put it on an item, or in `defaults:` for the whole category:

```yaml
items:
  rotten_flesh:
    item: "minecraft:rotten_flesh"
    base_price: 0.5
    trade_mode: sell_only     # players can sell it here, never buy it
  stone_bricks:
    item: "minecraft:stone_bricks"
    base_price: 2.0
    trade_mode: buy_only      # players can buy it here, never sell it
```

An item without `trade_mode` trades both ways, so existing category files behave as before. An
unrecognised value skips the item with a console warning instead of opening both directions.

The trade service refuses the turned-off direction before any money, items, price or history change,
so every route is covered: the menu buttons, the custom-amount dialogs, fill-inventory, `/bazaar
sellall` and the Sell All button (which skip buy-only items), and clicks on menus or dialogs opened
before a `/bazaar reload` that changed the mode. The player gets `trade.reasons.buy-disabled` or
`trade.reasons.sell-disabled` from `messages.yml`. Prices for the turned-off side show
`price-unavailable` in menus, `/bazaar price` and PlaceholderAPI, and the product page shows the mode
(`%rbazaar_trade_mode%`) and draws the turned-off button with its `disabled-item` / `disabled-lore`.

Buy and sell orders for a direction that is turned off wait until it is allowed again; players can still cancel
them and get everything back. `/bazaar reload` applies a new mode to the next click and keeps the item's
price, volume and freeze.

Selling into a sell-only item still lowers its price and reversion still pulls it back up, so a
sell-only item is a steady money source; a buy-only item is a money sink. With the EcoShop guard on,
only the routes players can actually take are bracketed: a buy-only item keeps the floor that stops
"buy here, sell to EcoShop", a sell-only item keeps the ceiling that stops "buy from EcoShop, sell here".

### Protecting items from Sell All

Sell All and `/bazaar sellall` sell every plain item the player carries that the bazaar buys. Three
settings hold it back; all are off by default:

- `sell_all: false` on an item, or under `defaults:` for a whole category, leaves it out. Players can
  still sell it from its own page.
- `trading.sell-all.skip-hotbar` in `config.yml` never sells what is in the hotbar.
- `trading.sell-all.confirm` first opens a screen (`gui/bazaar_sell_all.yml`) with the items, amounts and
  total, and sells only those after a click.

### Selling sacks

With RoyalSacks (a version after 2026.52.0), `trading.sell-all.include-sacks: true` in `config.yml` makes Sell All and `/bazaar sellall` sell what
is in the player's sacks as well (off by default). `sell_all: false` and the confirm screen count for sacks too. For a
button of its own, add one to `gui/bazaar_category.yml`; `sacks` can be `only`, `true` or `false`, whatever the setting:

```yaml
  - item: bundle name:"&aSell Sacks"
    lore:
      - "&7Sells what is in your sacks."
    row: 6
    column: 7
    left-click:
      - id: rbazaar_sell_all
        args:
          sacks: only
```

Items go straight from the sacks of the profile the player is on. If a sale doesn't go through they are put back there.

### The spread is your inflation sink

Buy price is `mid × (1 + spread/2)`, sell price is `mid × (1 − spread/2)`. Every round trip through
the bazaar destroys a little money. Without a spread the bazaar leaks value and gets arbitraged.

---

The bazaar buys without limit, down to each item's floor, so it can create a lot of money.
`/bz admin flow` shows how much and through which items. `trading.sell-tax-percent` (0 by default) takes
a cut of every sale on top of the spread; the prices in the menus, placeholders and API already have it
taken off. With RoyalMayors, a perk on `bazaar_tax` can lower the tax for a player, down to none.

### A minimum level (RoyalLevels)

With RoyalLevels installed, `trading.min-level` in `config.yml` keeps players below that level out: they can't open
the bazaar or trade in any other way, and are told which level they need. It is 0 (off) by default. Players with
`royalbazaar.admin` are never kept out. `/bazaar price` and items the bazaar owes a player work at any level. Without RoyalLevels the setting is ignored.

### Fixing an item to a slot

Items and groups flow into the grid in config order. Give one a `row`/`column` (both 1-indexed) — or
a raw `slot:` — to pin it in place; everything unpinned fills in around it:

```yaml
wheat:
  item: "minecraft:wheat"
  base_price: 3.0
  row: 2
  column: 3
```

Pinned entries hold their square on the first page. Where the grid sits at all is the mask pattern in
the menu file, so the whole layout is config.

## Buy and sell orders

"Buy 10,000 wheat at 3 or less": a player names an amount and a price for one item, and the order fills by itself
once the bazaar's price gets there, also while they are offline. They collect the items or coins later with
`/bazaar orders`. Turn it on in `config.yml`:

```yaml
orders:
  enabled: true
  max-open: 7          # orders one player can have at a time, finished ones with something to collect included
  max-amount: 71680    # items in one order, at most 1000000
  expire-days: 7       # 0 = never; what is left in an ended order waits to be collected
  check-seconds: 10    # how often prices are compared with the open orders
```

- **Paid up front.** A buy order takes its coins when it is placed, a sell order its items. Cancelling hands back
  what has not traded yet. What an order trades for less than the player's price is theirs too.
- **An order moves the price like any other trade** and never trades past the player's price. It fills a part, waits
  until the price comes back, and goes on. Orders with the better price go first, then the older ones.
- **A price that can't happen is refused:** buying for less than the item's floor or more than its ceiling, selling for
  more than its ceiling.
- After placing or collecting, a player can start the next hand-over a few seconds later, once this one is saved.
- The sell tax and the plain spread count. A mayor's discount doesn't, because the player may be offline.
- Frozen items, items taken out of the bazaar and turned-off directions wait. Orders also wait while
  `orders.enabled` is off, and players can still cancel and collect them.
- `BazaarTradeEvent`, the `bazaar_buy` / `bazaar_sell` triggers and EconGuard hear of an order's trades when the
  player collects.

**With RoyalSkyblock**, orders belong to the profile they were placed on, with their coins and items. When a coop
member leaves, theirs go where the rest of their things go; a deleted profile's orders are deleted with it. See
[With RoyalSkyblock](#with-royalskyblock).

**On a server that already has RoyalBazaar** nothing changes by itself: orders are off until you set
`orders.enabled: true`. To use them, also add the buttons to your menu files. In `gui/bazaar_product.yml`,
under `slots:`:

```yaml
  - item: writable_book name:"&aPlace a Buy Order"
    lore:
      - "&7Name the most you want to pay."
      - "&7The order fills once the price"
      - "&7gets there, also while you are away."
      - ""
      - "&eClick to place an order"
    disabled-item: gray_dye name:"&7Place a Buy Order"
    disabled-lore:
      - "&cThis item can't be bought here."
    row: 3
    column: 3
    left-click:
      - id: rbazaar_order_buy_prompt
        args:
          item: "%rbazaar_item%"

  - item: writable_book name:"&ePlace a Sell Order"
    lore:
      - "&7Name the least you want to get."
      - "&7The order fills once the price"
      - "&7gets there, also while you are away."
      - ""
      - "&eClick to place an order"
    disabled-item: gray_dye name:"&7Place a Sell Order"
    disabled-lore:
      - "&cThis item can't be sold here."
    row: 3
    column: 7
    left-click:
      - id: rbazaar_order_sell_prompt
        args:
          item: "%rbazaar_item%"
```

and in `gui/bazaar_category.yml` (and `gui/bazaar_group.yml` if you like):

```yaml
  - item: writable_book name:"&6Your Orders"
    lore:
      - "&7Your buy and sell orders, and"
      - "&7what is ready to collect."
      - ""
      - "&eClick to view"
    row: 6
    column: 6
    left-click:
      - id: rbazaar_open_orders
```

Then run `/bazaar reload`. Buttons for orders are not drawn while orders are off. New messages work without being in
your `messages.yml`; copy the `orders:` section from the jar to change them.

### After a crash

Every trade, and every hand-over between a player and an order, is written down first, and settled when the player is
back on that server after a crash. The player can't trade until that is done, usually for less than a second.

Items are settled by themselves: a trade counts if the inventory has it, and is taken back out of the market if not. The
one exception is a sale from sacks that stopped while the sacks were taking the items out: staff are asked whether they
did.

Coins are settled by looking at the player's purse. If that doesn't tell for certain, because something else paid or
charged the player just before the crash, it is left to staff, and the console says what was going on and which command
to use. `/bz admin orders <player>` lists what is waiting too, and for a trade what each answer pays or takes. Look
whether the coins moved, then run `/bz admin order-settle <hand-over> done`, or `undo` if they did not. For a hand-over
of another server that is gone for good, add `confirm`.

What is still to be paid or taken arrives when the player is next on that profile. If they no longer have the coins, it
waits until they do.

## EcoShop anchoring

If you run **EcoShop**, you have a problem: two places that price the same item. If both float
independently, players just arbitrage between them — which is strictly worse than having one market.

**The rule: one dynamic market per item.** Keep EcoShop's dynamic pricing **off** so it stays a fixed
NPC bracket, and let the Bazaar be the single floating market. Then anchor to it:

```yaml
  iron_block:
    item: "minecraft:iron_block"
    base_price: auto      # anchor = EcoShop's buy value  (the item's canonical price)
    npc_floor: true       # floor   = EcoShop's sell value (the NPC never undercuts the bazaar)
    npc_ceiling: true     # ceiling = EcoShop's buy value
```

RoyalBazaar reads `plugins/EcoShop/categories/*.yml` directly — read-only, no API coupling. EcoShop
brackets each item with a `buy.value` (what a player pays the NPC — the natural ceiling) and a
`sell.value` (what the NPC pays the player — the natural floor). The bazaar floats **between** them.

Each option falls back to its `*_pct` default if EcoShop is absent or doesn't list the item, so
mixing anchored and explicit items in one category is fine.

With `trading.npc-arbitrage-guard: true` (the default), any item EcoShop also lists is kept inside
EcoShop's bracket even without `npc_floor`/`npc_ceiling`, spread included: the bazaar's buy price
never falls below what the NPC pays, and its sell price never rises above what the NPC charges.
Outside that range a player could buy from one shop and sell to the other at a profit. EcoShop
prices in anything other than coins are ignored.

If EcoShop's prices leave an item no such range inside its floor and ceiling, the console warns with
the item and the conflicting prices. `trading.npc-arbitrage-conflict: keep` (the default) still lists
it with its configured floor and ceiling, unguarded; `skip` leaves it out of the bazaar until fixed.

### Mayor spread discounts (RoyalMayors)

With RoyalMayors installed, a mayor perk can lower a player's spread. `trading.min-spread-multiplier`
(default `0.5`) is how far: a 5% spread can drop to 2.5% at most, never to 0. Values of 0 or less fall
back to 0.5; `1.0` turns the discount off.

The EcoShop guard is worked out for that lowest spread, so it still holds for a player with the full
discount. That narrows the floor and ceiling of guarded items a little compared with no RoyalMayors.
Without RoyalMayors the setting is ignored and prices are exactly as before. Menus and trades use the
player's own spread; the API quotes and `%royalbazaar_buy/sell_*%` placeholders show the plain one.

> **Tuning note:** anchoring `base_price` to EcoShop's *buy* value puts the item at the **top** of its
> range, so the mid can then barely rise. If you want movement both ways, anchor the base nearer
> the midpoint of EcoShop's buy/sell.

---

## Menus

`/bazaar` opens a category directly — there is no separate landing menu. A **category rail** down the
left of the category and group menus moves between categories, drawn from each category's own `icon`
and `name`, so adding a category adds a rail entry with no menu editing:

```yaml
category-rail:
  enabled: true
  column: 1
  rows: [1, 2, 3, 4, 5]
  glint-selected: true
```

Which category `/bazaar` opens is `default-category` in `config.yml`; leave it empty and the first
configured category is used. `/bazaar <category>` opens one by its file name or by a name listed in
its optional `aliases`, ignoring case; a file name wins over another category's alias. Use one-word
names other than `reload`, `price`, `sellall`, `history`, `orders`, `order` and `admin`. Tab completion offers the aliases (the id
when there are none):

```yaml
# categories/mining.yml
aliases: [ores]
```

The menus are:

| File | Purpose |
|---|---|
| `bazaar_category.yml` | A category's grid — group icons, or products for a flat category |
| `bazaar_group.yml` | One group's products |
| `bazaar_product.yml` | A single item: live stats, plus Buy Instantly / Sell Instantly |
| `bazaar_buy.yml` | Quantity picker — 1, a stack, fill inventory, or a custom amount typed in a dialog |
| `bazaar_orders.yml` | The player's buy and sell orders |
| `bazaar_order_confirm.yml` | An order before it is placed |

All in the **EcoMenus dialect** — mask/pattern, `slots:` with `location: {row, column}`,
inline item specs, `left-click:` effect lists, `%percent%` placeholders.

One extension: a **`content:` region**. The `0` slots in the mask are auto-populated with the
category's items and paged, so **adding an item never means touching a menu file**:

```yaml
mask:
  items:
    - black_stained_glass_pane
  pattern:
    - "111111111"
    - "100000001"        # 0 = live product slots, auto-filled and paged
    - "111111111"

content:
  template:
    item: "%rbazaar_item%"
    name: "%rbazaar_item_display%"
    lore:
      - "&7Buy:  &a$%rbazaar_buy_price%"
      - "&7Sell: &e$%rbazaar_sell_price%"
      - "&7Trend: %rbazaar_trend% &7(%rbazaar_change_24h% 24h)"
    left-click:
      - id: rbazaar_open_product
        args:
          item: "%rbazaar_item%"
```

**Effect ids:** `rbazaar_open_product` `rbazaar_open_buy` `rbazaar_buy` `rbazaar_sell`
`rbazaar_sell_all` `rbazaar_sell_all_confirm` `rbazaar_open_history` `rbazaar_search` `rbazaar_buy_prompt` `rbazaar_sell_prompt`
`rbazaar_buy_amount_prompt` `rbazaar_open_orders` `rbazaar_order_buy_prompt` `rbazaar_order_sell_prompt`
`rbazaar_order_confirm` `rbazaar_order_collect` `rbazaar_order_cancel` `rbazaar_back` `rbazaar_next_page` `rbazaar_prev_page` `open_menu`
`close` / `close_inventory` `play_sound` `send_message`

`rbazaar_buy` / `rbazaar_sell` take an `amount:` arg — a number, `all`, or `fill` (buy as many as
fit in the inventory, capped by what the player can afford).

`rbazaar_sell_all` scopes itself to how deep the player has navigated. Anywhere above a group it
sells everything the bazaar trades, because a player standing in the bazaar wants one button that
empties their bags; inside a group it narrows to that group's items. A `scope: all` arg forces the
wide behaviour even inside a group.

`rbazaar_back` works the parent out from the open menu rather than naming a target, so the same
button behaves correctly however the player arrived.

**Placeholders:** `%rbazaar_item%` `%rbazaar_item_display%` `%rbazaar_buy_price%`
`%rbazaar_sell_price%` `%rbazaar_buy_cost_1%` `%rbazaar_buy_cost_64%` `%rbazaar_sell_value_1%`
`%rbazaar_sell_value_64%` `%rbazaar_sell_value_all%` `%rbazaar_held_amount%` `%rbazaar_trend%`
`%rbazaar_change_24h%` `%rbazaar_volume_24h%` `%rbazaar_spread_pct%`
`%rbazaar_category%` `%rbazaar_category_id%` `%rbazaar_group%` `%rbazaar_group_name%`
`%rbazaar_trade_mode%` `%rbazaar_sell_tax_pct%` `%rbazaar_sparkline_24h%` `%rbazaar_sparkline_7d%` `%rbazaar_sparkline_30d%`
(the price over that time as a small graph; the longest needs `history-retention-days` of 30 or more)

A fixed slot can also set `disabled-item:` and `disabled-lore:`. They replace the slot's item and lore
when every buy or sell action on it is turned off by the item's `trade_mode`.

### Currency

Prices show a `$` by default. `currency` in `config.yml` changes that in every menu and message at once:

```yaml
currency: "%amount% coins"      # or "€%amount%", or "" for the bare number
```

It takes the place of a `$` written directly in front of a placeholder (`$%rbazaar_buy_price%` in a menu, `${total}` in
`messages.yml`), so files from before this setting follow it too. A line where you wrote something else keeps your text.

### Searching in other languages

Search matches an item's configured name and id, ignoring case and accents. The server only knows
English item names, so to let players search in their own language, copy Minecraft language files
(e.g. `fr_fr.json`: in a client's `.minecraft/assets/indexes/<version>.json`, look up
`minecraft/lang/fr_fr.json` and copy the file under `assets/objects/` that its hash names) into
`plugins/RoyalBazaar/lang/` and run `/bazaar reload`. Searching `chair` then finds Rotten Flesh.

---

## Updating

New settings are added to `config.yml` at startup after an update, with their comments. Your own lines are not changed,
and the file from before is kept next to it as `config.yml.bak-<date>`.

---

## Storage

```yaml
storage:
  type: SQLITE            # or MYSQL
  sqlite-file: bazaar.db
  refresh-seconds: 5      # MySQL: how often to pick up prices other servers changed
  server-id: ""           # MySQL: a name for this server, made up and saved if left empty
```

Tables: `rb_state` (current prices and freezes), `rb_history` (snapshots for graphs / 24h change),
`rb_stats` (7-day range and 24h baseline worked out from the snapshots), `rb_transactions` (audit log),
`rb_lease` (which server runs the market clock), `rb_orders`, `rb_order_items` and `rb_order_moves` (buy and
sell orders, the items in them, and what is being handed over right now), `rb_trade_moves` (trades that are not saved
yet), `rb_trade_checks` (questions about trades for staff), `rb_returns` (items and coins waiting for a player who left
during a trade), `rb_profile_*` (which data has moved to a profile).

### Several servers, one market

Point every server at the same MySQL/MariaDB database and they share one bazaar: one price per item,
one freeze, one history. A hub and island servers all trade against the same market.

- **The database holds the price.** Every trade locks the item's row, prices the trade from it and
  writes the new price in one transaction, so two servers trading the same item at the same moment
  never overwrite each other.
- **You pay the price you were shown.** If another server moved the price by more than half the
  spread since your menu last updated, the trade is refused and you see the new price. Smaller moves still trade at the quoted price.
- **Other servers' trades show up within `refresh-seconds`.** Each server checks which rows changed
  and reads only those.
- **One server runs the market clock.** Price reversion, history snapshots and the 7-day and 24h
  figures run on whichever server holds the lease; if it stops, another takes over within three ticks.
  The other servers re-read the stored figures every `history-interval-seconds`, so their figures can
  be up to two intervals old.
- **Orders are shared.** Players can place, cancel and collect on any server. One server at a time compares
  prices with the orders; if it stops, another takes over.
- **Freezes are shared.** `/bazaar admin freeze` stops trading of that item on every server.
- **The economy must be shared too.** The bazaar moves Vault money on the server where the trade
  happens. If each server has its own balances, a player can buy cheap here and spend the money
  there; use a network-wide economy such as RoyalBank on the same database server.

A trade takes a round trip to the database before it completes: the database decides first, then
money and items change hands together. If the database refuses or fails, nothing has moved. If the player can't
complete the trade any more, because they left or spent the money meanwhile, it is taken back out of the market. One trade per player runs at a time, so a double click can't spend the same
quote twice.

```yaml
engine:
  tick-interval-seconds: 60      # mean reversion + stat roll
  history-interval-seconds: 300  # price snapshot for graphs
```

---

## With RoyalSkyblock

Without RoyalSkyblock every player has one set of orders, and there is nothing to set up. With it, everything goes by
the profile a player is on. That also needs no setting, only RoyalSkyblock 2026.52.2 or newer.

- Orders, their items and coins, and `/bz history` are those of the active profile. Trades from before the update show on
  every profile until the trade log drops them. `/bz admin history` and `/bz admin orders` show all profiles.
- What a player trades is paid to and taken from the profile they started on. If they have left it by the time the
  trade is done, the items or coins wait and are handed over when they are back on it.
- Changing profile waits a moment while a trade is going through, and closes the bazaar's menus and text prompts.
- A coop member who leaves takes their orders along; what belongs to a deleted profile is deleted with it.
- **While RoyalSkyblock is switched off, missing or too old, the bazaar is closed.** Nobody can tell then which profile a
  player is on. The console says what is wrong.

**Adding RoyalSkyblock to a running server.** Orders and kept items from before go to the oldest profile each player owns
that isn't Ironman, when they next join. A player with nothing but Ironman profiles keeps them waiting until they make
another one. `/bz admin old-data` lists who still has some. A copy of the database (SQLite) or of the changed tables
(MySQL) is made before the first move.

**Removing RoyalSkyblock for good.** The bazaar stays closed until you confirm it with
`/bz admin skyblock-removed confirm` and restart. This counts for all Royal plugins of the server. What players had on
profiles stays stored and hidden; `/bz admin hand-back <player> <profile>` gives it back.

---

## Integrations

- **eco** — items are eco lookup ids (`ecoitems:enchanted_cobblestone`). eco resolves *and matches*
  them, including custom-item NBT, so selling a custom item back works correctly. Vanilla ids use
  Bukkit directly.
- **EcoShop** — price anchoring (see above). Read-only file parse.
- **EconGuard** — every trade is offered to EconGuard before any money or items move, and reported to it
  afterwards. Flagged players are refused when EconGuard's `enforcement.block-flagged-trades` is on.
- **Storage plugins** — `BazaarMarket.sellAllFrom` sells straight out of another plugin's storage; RoyalSacks
  uses it for its "Sell on the Bazaar" button.
- **Other plugins** — `api.BazaarApi` buys for a player; `api.BazaarMarket` reads categories, items and
  prices, runs a player's buys, sells and sell-alls through the menus' own path, and runs the admin
  actions with the command's checks and messages; a registered `api.BazaarMenu` draws `/bazaar` and
  `/bazaar admin` in place of the Bazaar's menus. All through Bukkit's `ServicesManager`.
- **RoyalLevels** — an optional minimum level (see "A minimum level").
- **RoyalMayors** — mayor perks can lower a player's spread (see "Mayor spread discounts").
- **RoyalSkyblock** — every trade fires a cancellable `api.BazaarPreTradeEvent` (feature `bazaar.buy` or
  `bazaar.sell`), whatever started it: the menus, a `command-aliases` label, `BazaarApi` or `BazaarMarket`.
  RoyalSkyblock's gamemode gate cancels it for profiles that block the Bazaar (Ironman), so an alias or
  another plugin's menu can't be used to get round it. Older RoyalSkyblock versions gate by command word;
  `command-aliases` labels now report `bazaar` as an alias, so those see `/shop` as `/bazaar` too.
- **Quests, skills and other plugins** — with libreforge (any Auxilor plugin) there are two triggers,
  `bazaar_buy` and `bazaar_sell`: `text` is the item id, `value` the amount, `alt_value` the coins and
  `item` the item. Other plugins can listen to `BazaarTradeEvent`, or cancel `BazaarPreTradeEvent`. With RoyalSkyblock,
  `BazaarTradeEvent#getProfileId` is the profile the player traded on; the triggers only fire while they are on it.
- **PlaceholderAPI** — `%royalbazaar_buy_<itemId>%`, `%royalbazaar_sell_<itemId>%`,
  `%royalbazaar_mid_<itemId>%` in the economy's own format, and `%royalbazaar_buyprice_<itemId>%`,
  `%royalbazaar_sellprice_<itemId>%`, `%royalbazaar_midprice_<itemId>%` as the plain number the menus show
  (many economies print whole coins, which turns a price of 0.40 into 0). Item ids keep their namespace.

---

## Building

```bash
mvn -DskipTests package     # -> target/RoyalBazaar.jar
```

Java 21, Maven. Versioning is `year.week.revision` (e.g. `2026.28.0`), matching the eco suite.

---

## Gotchas

- **Paper 26.2 requires Java 25** to run (the plugin targets Java 21 bytecode).
- **EcoItems' namespace is `ecoitems:` (plural)**, not `ecoitem:`.
- **Vanilla listings only take plain items.** Selling `minecraft:diamond_sword` takes a plain sword,
  never one that is enchanted, damaged, renamed, trimmed or carries another plugin's data, so
  sell-all can't sell a Sharpness V sword or a Mending book at the plain price.
- **Broken item tuning is refused.** An item with non-positive `elasticity`, a `spread` outside
  [0, 1), a `reversion_rate` outside [0, 1] or a floor at or above its ceiling is skipped with a
  warning, as is a second listing of the same item (`wheat` and `minecraft:wheat` count as one).
- **`/bazaar reload` keeps the live market.** Prices, freezes and 24h volume carry over, and every
  price is read from storage again.
- **`base_price: auto` needs EcoShop.** If EcoShop doesn't list the item, the item is skipped with a
  warning — it does not silently get a made-up price.
- The plugin **waits** for a Vault economy provider instead of disabling when one isn't registered at
  enable time. Vault being a hard dependency says nothing about the *economy plugin*, which can
  register later — disabling would kill the plugin purely because of plugin load order.

### Upgrading

Back up the database first: once this version has opened it, older versions refuse to start on it. Servers that share
one database are all stopped first and then updated together.

The database is upgraded in place on first start: existing prices are kept, and `rb_state` gains
`frozen` and `version` columns. `engine.flush-interval-seconds` is no longer used (a trade is written
when it happens) and can be removed from `config.yml`. Freezes set before this version lived only in
memory, so re-apply any you still want.

`gui/bazaar_main.yml` (the old category hub) has been **removed**. `/bazaar` now opens a category and
the rail navigates between them. If you customised that file it is no longer read and can be deleted;
any button still pointing at `menu: bazaar_main` lands on the default category rather than erroring,
so nothing needs editing first.

Category icons now come from each category's own `slot`, `icon` and `name` rather than being written
into a menu file, so a category added after an upgrade appears on its own.

### Known rough edges

- **"Sell All" has no confirmation by default.** Turn on `trading.sell-all.confirm`.
