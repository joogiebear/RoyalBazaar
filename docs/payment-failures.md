# Payment failures

A trade is agreed with the database first, which moves the price, logs the trade and keeps it on record. Money and items then change hands on the main thread in one tick, and the record goes once both are saved.

If the economy provider explicitly refuses the payment (`transactionSuccess() == false`), the trade is taken back out of the market: the price moves back and the log entry goes. For a sale, RoyalBazaar returns the original stacks. Original metadata is retained; items are not regenerated from a configured ID. A refused sell-all entry is not counted as sold. A later attempt can proceed normally once the provider accepts payments.

Zero/negative quantities are rejected before payment. If the inventory cannot supply the quoted quantity after the pre-trade check, the sale stops before contacting Vault.

## What can't be known

A provider that throws may have moved the money or not. RoyalBazaar doesn't guess: items that were reserved for a sale are not returned, items of a purchase are not given, the payment is not tried again, and staff get a question in the console and in `/bazaar admin orders <player>`. Their answer, `/bazaar admin order-settle <id> done` or `undo`, pays or takes the difference.

A server that stops in the middle of a trade settles it when the player is back, see "After a crash" in the README.

## Regression coverage

`BazaarServiceTest` drives the real service with a rejecting/accepting economy hook and stateful inventory doubles. `TradeRecordsTest` stops the server at each point of a trade, and `OrderCrashTest` and `OrderTwoServersTest` do so at random while players trade, order, switch profile and change server; run them with `-DargLine="-Droyalbazaar.crashes=200"` after a change here. These are unit-level fault-injection checks, not a live-player test of every Vault provider.
