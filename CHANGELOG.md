## 2026.52.3 - 2026-12-25

### Before you update
- **Back up first.** Copy `plugins/RoyalBazaar/` and your database. The database is upgraded at the first start, and older versions refuse to open it afterwards.
- Servers that share one MySQL database have to be stopped and updated together.
- **Price history older than 2 days is now thinned, for good.** It keeps one point per hour, and for about a week also the lowest and highest price of each hour. This starts within minutes of the first start. To keep every point, add `history-full-days: 0` under `engine:` in `config.yml` **before** you start the new version.
- New settings are added to your `config.yml` with their comments, after a backup. Your own values stay as they are.
- Category files are not changed. In the new default files, storage blocks and nuggets share one price with their material. We recommend this for existing servers too. To get it, add the `linked_to` and `ratio` lines from the README to your files in `categories/` by hand, in place of `base_price`, then run `/bz reload`.
- Menu files you already have are not changed. If you turn on orders, add the order buttons to `gui/bazaar_product.yml` and `gui/bazaar_category.yml` by hand. The README has them under "Buy and sell orders".
- If you use orders, restart the server to update or change plugins. Do not reload plugins while the server runs.

### Features
- **Buy and sell orders.** Players set their own price for one item and pay up front with coins or items. The order fills when the bazaar's price reaches it, also while they are offline, and they collect the result later. Off by default (`orders.enabled`).
- Orders are used with `/bz orders` and `/bz order <buy|sell> <item> <amount> <price>`. Limits are `orders.max-open` (7), `orders.max-amount` (71680) and `orders.expire-days` (7, `0` means never).
- With RoyalSkyblock, orders belong to the profile that made them and need RoyalSkyblock 2026.52.2. With an older version, orders stay off and the console says so.
- Staff can look at orders with `/bz admin orders <player>`. If the server stopped in the middle of an order and the plugin cannot tell how it ended, the order waits for staff and the console names it. Staff finish it with `/bz admin order-settle <hand-over> <done|undo>`.
- Sell All can also sell from sacks (`trading.sell-all.include-sacks`). Off by default, and it needs RoyalSacks 2026.52.1. A single menu button can choose with `sacks: only`, `true` or `false`.
- A minimum level for trading, using RoyalLevels (`trading.min-level`). The default `0` means off.
- `currency` sets how prices are written, for example `"%amount% coins"`. The default looks the same as before.
- New placeholders for price charts: `%rbazaar_sparkline_7d%` and `%rbazaar_sparkline_30d%`. The second one needs `history-retention-days` of 30 or more.
- The database gets much smaller with the thinned history. A SQLite file shrinks after a restart.

### Fixes
- The plugin works on servers without libreforge again, with no red error at startup.
- Login to MySQL 8 works with the default settings.
- Items and coins stay correct after a crash.
- A profile switch waits until a running trade is finished.
- Normal items that got their RoyalItems look under older RoyalItems settings can be sold.
- `/bz reload` now checks `config.yml` for mistakes too, not only the start.

### Not tested
- MariaDB.

## 2026.52.2 - 2026-12-24

### Before you update
- **Update these together:** RoyalBazaar 2026.52.2, RoyalSkyblock 2026.52.1 and royalskyblock-extensions 2026.52.0, if you run RoyalSkyblock.
- Prices in open product and buy menus now update every 2 seconds. Set `gui.refresh-seconds: 0` to turn that off.
- **If `storage.type` says MARIADB, read this.** The previous version treated that as SQLite. This version really connects to your MariaDB server. Set it to SQLITE to keep your current prices and trade history. Any other unknown type stops the plugin.
- A `config.yml` with a YAML error now stops the plugin at startup. The console names the line.
- Listings for plain items accept only plain items. A stack with extra data, such as a bucket with a caught fish or axolotl in it, can't be sold.
- Existing menu files are not changed. For the price graph, add a lore line with `%rbazaar_sparkline_24h%` to `gui/bazaar_product.yml`. For the Your Trades button, copy the slot with `rbazaar_open_history` from the new `gui/bazaar_category.yml`.
- All other new options are off until you turn them on. New settings are not written into an existing `config.yml`. Copy the ones you want from the default file in the jar.

### Features
- Sell straight out of RoyalSacks (RoyalSacks 2026.52.0).
- `/bz history` shows your own trades, `/bz admin history` anyone's, and the product page has a 24-hour price graph.
- `linked_to` gives items that craft into each other one shared price.
- Optional sell tax (`trading.sell-tax-percent`), which RoyalMayors perks can lower.
- `/bz admin flow` shows how many coins the Bazaar created and removed.
- Hold Sell All back: a confirm screen, skipping the hotbar, or leaving single items out.
- libreforge triggers `bazaar_buy` and `bazaar_sell`, plus events for other plugins.
- RoyalSkyblock can keep gamemodes such as Ironman out of every trade, not only out of the command.

### Fixes
- Trades are saved with the RoyalSkyblock profile right away, so items and coins agree after a crash.
- A category file with an error is left out instead of trading at default prices.
- Menus show exact totals, and Sell All sells only what its screen listed.
- A trade that finishes late no longer closes another window the player opened.
- Shutdown waits for trades that are still being stored.

## 2026.52.1 - 2026-12-23

### Fixes
- keep each returned stack's item id and log what was kept (#64) (`067ba6e`)
- keep returned items from being lost when they are handed back (#63) (`aab3bef`)

## 2026.52.0 - 2026-12-22

### Fixes
- keep starting when the SQLite compaction fails, and truncate the WAL after it (`58b906f`)
- compact the SQLite database once pruned history leaves it mostly empty (`b6fcbd6`)

### Other
- Footer cleanup also drops a leftover separator line (#60) (`61898a9`)
- Strip tool attribution footers from PRs and comments (#59) (`69b019c`)

## 2026.50.4 - 2026-12-11

### Features
- let RoyalMayors perks lower a player's spread (`429a4de`)

## 2026.50.3 - 2026-12-10

### Features
- let annotation-only item data through on plain sales (`593e168`)
- match native item components in Bazaar listings (`567aae2`)

### Fixes
- follow Vault's current economy provider (`3881e53`)
- log which Vault economy is in use (`7c51133`)
- warn when a listing's item components cannot be read (`940bf41`)
- show the category name in the product menu title (#52) (`e29f17e`)
- give back items from a refused sale after the seller logs out (#51) (`9f9a037`)
- load after EcoBits and RoyalEconomy (#50) (`68bc945`)
- use a message key of its own for an unknown /bazaar category (`5330f05`)
- say when /bazaar <name> matches no category, and name the plugin that took an alias (`e97c6aa`)

## 2026.50.2 - 2026-12-09

### Fixes
- check command aliases again after late command registration (`5d0adb8`)
- warn when a later plugin takes a command alias (`0d1aaf0`)
- sell vanilla items that RoyalItems has dressed (`a404812`)

## 2026.50.1 - 2026-12-09

### Features
- register extra command labels from command-aliases (`2f5fff7`)
- let other plugins read the market, trade for players and draw /bazaar (`773bcb6`)

### Fixes
- report a command alias that replaces another plugin's alias (`1eb3e9b`)
- refuse a buy whose agreed cost is not a number (`1325dd6`)
- trade for a player only with royalbazaar.use (`0d716f7`)

### Documentation
- document command-aliases (`77e2e54`)
- Paper decides whether an existing mapping is replaced (`8f45293`)
- say a command alias replaces an existing mapping (`d8a67ad`)

## 2026.50.0 - 2026-12-09

### Features
- open a category with /bazaar <category> (`97ccf61`)
- public API for other plugins to quote and buy from the Bazaar (`7b3fc94`)

### Fixes
- stop a sell-all once the player leaves (`107ff0e`)
- reuse parsed category rail icons and normalised item names across menu renders (`244ceb3`)
- prune the trade log with the price history (`48b897e`)
- remember vanilla materials by id and look up custom items once per count (`635b9c4`)
- look for existing indexes only in the bazaar's own database (`34a5d5b`)
- index price history by time and work out its stats on one server (`0f5babc`)
- refuse non-positive API buy terms and expose the buyer's balance (`f36e247`)

### Documentation
- say each server needs its own database for now (`0e920c7`)

### Other
- Address review: log failed trades, survive the disable race, unbatch the reversion CAS (`ce6ddeb`)
- Tell the player when sell-all hands items back after a price move (`9b5aeb2`)
- Land reverting prices on base instead of rewriting them forever (`35d570a`)
- Document sharing one Bazaar database across servers (`6ac3b1c`)
- Test two servers sharing one Bazaar database (`4cb1464`)
- Update tests for asynchronous trades and database-held prices (`ab21c64`)
- Share Bazaar prices across servers through the database (work in progress) (`99309cf`)

## 2026.41.3 - 2026-10-11

### Fixes
- cancel a queued dialog answer when the prompt is dismissed (`3e79338`)

## 2026.41.2 - 2026-10-11

### Fixes
- price smelted items at or below their inputs plus fuel (`b57faac`)

## 2026.41.1 - 2026-10-11

### Fixes
- price crafted items at or below their inputs (`4d65791`)

## 2026.41.0 - 2026-10-10

### Features
- support per-item buy-only and sell-only trading (`c4b2d09`)
- match translated item names, ignoring case and accents (`8a109fa`)

### Fixes
- move the remaining player-facing text into messages.yml (`b12779b`)
- name EcoShop conflicts and allow unlisting items the guard can't protect (`2469692`)

### Refactors
- align the text dialog with the shared TextInput (`1fde60f`)
- replace the sign input with a native text dialog (`6ab0385`)

### Documentation
- add AGENTS.md with the suite's development standards (`faa5a2b`)

## 2026.40.0 — 2026-10-03

### 🐛 Fixes
- match sqlite-jdbc to the version plugin.yml ships (`bee6463`)
- apply foreign_keys as well as journal_mode (`c8839dd`)
- use the ISO week-year for release versions (`eafc24b`)

## 2026.39.1 — 2026-09-24

### 🐛 Fixes
- enforce royalbazaar.use and accept bare item ids (`0529074`)
- keep the live market across reload and derive 24h change from history (`1561c66`)
- validate item tuning, bracket EcoShop prices and cap order size (`30de0c4`)
- vanilla listings only take plain items (`f9ec225`)
- lock menus by inventory holder and keep the sign prompt off real blocks (`0f34287`)
- end prompts whose answer can never arrive (`e1b4359`)
- keep the sign prompt off block entities and blocks already in use (`5d80de2`)

### 📝 Documentation
- add MIT license (`f30a718`)

## 2026.39.0 — 2026-09-23

### 🔧 Other
- paper-api 26.2.build.121-stable -> 26.2.build.123-stable (`a442e70`)

## 2026.37.0 — 2026-09-13

### 🐛 Fixes
- restore sale items when Vault rejects payment (`7a4cfb2`)
- release at 10:00 Central or later, not exactly 10:00 (`00d137d`)

## 2026.36.0 — 2026-09-06

### ✨ Features
- wire the dormant EconGuard veto (`7397dee`)
- /bazaar sellall [category] command (`6fa198e`)
- admin price tooling - set, freeze, unfreeze, reset (`0bd2f20`)
- market trends menu - top risers, fallers and most-traded (`10a780b`)
- surface the price history the bazaar was already recording (`547ed3f`)

### 🐛 Fixes
- clamp buy orders to int range before pricing (`55827d8`)

### ♻️ Refactors
- move the custom-amount prompt from chat onto a sign (`2d90773`)

### 📝 Documentation
- state the Paper 26.2-or-newer requirement (`c9cd2e7`)

## 2026.34.0 — 2026-08-21

### ✨ Features
- deploy combat/woods/oddities + Hypixel regroup mining/farming (`a810bdc`)

### 🐛 Fixes
- create indexes without IF NOT EXISTS on MySQL (`dd571c1`)

## 2026.32.0 — 2026-08-07

### ✨ Features
- menu-level open sounds (`fec7fa4`)
- report anonymous usage stats via bStats (`0e840dc`)
- ship vanilla-only default categories (`5081316`)
- category rail, instant buy/sell and sign search (`5506b68`)
- bound price history with a retention window (`65fd677`)

### 🐛 Fixes
- scope Sell All by depth and stop doubled menu click sounds (`81e7825`)
- stop reading and clearing live market state off-thread (`feef091`)

### 📝 Documentation
- correct stale references and remove private context (`900df45`)

## 2026.29.2 — 2026-07-17

_Maintenance release._

## 2026.29.1 — 2026-07-17

### 🐛 Fixes
- pass the Modrinth payload as a file, not inline (`a380ef0`)

## 2026.29.0 — 2026-07-17

### ✨ Features
- trade raw vanilla materials alongside compressed ones (`a8dfd79`)
- Hypixel bazaar layout - 5 categories, 63 item families (`4ee0814`)
- item-family groups inside categories (`d8fedd0`)
- player-head icons + eco-style direct row/column (`683ffc6`)
- externalize user-facing strings via MessageManager + messages.yml (`2f15334`)
- add ConfigValidator for load-time sanity checks (`1623736`)
- report bazaar trades to EconGuard; move menus resources to gui/ (`592e01a`)

### 🐛 Fixes
- don't round bazaar prices to whole coins (`421cdbe`)
- stop baking bazaar prices into item lore (`fcb1612`)
- find category files in subfolders (`b642345`)

### 📝 Documentation
- add full admin and developer README (`b42c77a`)

