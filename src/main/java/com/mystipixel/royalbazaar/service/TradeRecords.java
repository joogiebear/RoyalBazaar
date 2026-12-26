package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.TradeStore;
import com.mystipixel.royalbazaar.data.TradeStore.Items;
import com.mystipixel.royalbazaar.hooks.VaultHook;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.MarketItem;
import com.mystipixel.royalbazaar.market.MarketManager;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps a trade on record until its items and coins are saved, the way {@link OrderService} does for orders. The
 * record is written with the trade, before anything moves; items and coins then move in one tick, together with the
 * trade's number in the {@link SavedNotes note} that is saved with the inventory. A trade the server did not finish is
 * settled when the player's inventory is loaded again:
 *
 * <ul>
 *   <li>The inventory has every trade up to the number in its note, and none after it.</li>
 *   <li>The purse should then be what it was before the first of them, plus what those trades add. What is missing is
 *       kept for the player, what is too much is taken. That only works if the purse is one the trades themselves
 *       lead through; otherwise something else changed it, and staff are asked.</li>
 *   <li>A trade that reached neither is taken back out of the market.</li>
 * </ul>
 *
 * Main thread, apart from the database work.
 */
final class TradeRecords {

    // as for orders: until then an economy may not have written a change
    private static final long COINS_SAVED_MS = 3_000;
    private static final long RETRY_MS = 5_000;
    // a trade of another server that is still open after this will not be finished there
    private static final long GIVEN_UP_MS = 10 * 60_000;

    /** A trade of this start of the server. */
    static final class Open {
        final long id;
        final Player handle;
        final UUID player;
        final UUID profile;
        final TradeSide side;
        final String itemId;
        final long qty;
        final double coins;
        final boolean storage;
        double purse;
        long movedAt;
        boolean saved;
        boolean saving;
        long nextSave;
        boolean closing;
        boolean unsure;
        boolean paid;
        // the player is back, but the record has to tell whether another server found it in their inventory
        boolean looking;
        // the economy failed, so staff have to be asked about the coins
        boolean unclear;
        // the note as it was before this trade, once its number is in there
        String noteBefore;

        private Open(long id, Player handle, UUID profile, TradeSide side, String itemId, long qty, double coins,
                     double purse, boolean storage) {
            this.id = id;
            this.handle = handle;
            this.player = handle.getUniqueId();
            this.profile = profile;
            this.side = side;
            this.itemId = itemId;
            this.qty = qty;
            this.coins = coins;
            this.purse = purse;
            this.storage = storage;
        }
    }

    // an inventory a player was given; last is the newest trade it has, null when it doesn't tell
    private record Loaded(Player handle, Profiles.Owner owner, Long last, double purse, boolean first) {
    }

    private record Retry(long at, Runnable work) {
    }

    private final BazaarDatabase database;
    private final DbExecutor db;
    private final MarketManager market;
    private final VaultHook vault;
    private final SkyblockSave saver;
    private final Logger logger;
    private final Consumer<StateRow> prices;
    private final Consumer<Player> deliver;
    private final LongSupplier clock;
    private final String run = UUID.randomUUID().toString().replace("-", "").substring(20);

    private Profiles profiles = Profiles.NONE;
    private SavedNotes notes = SavedNotes.NONE;
    private String serverId = "";

    private final Map<Long, Open> open = new LinkedHashMap<>();
    // what a player with open trades should have, as long as nothing else changes it
    private final Map<UUID, Double> expected = new HashMap<>();
    // profiles whose earlier trades are being settled; nothing is traded on them meanwhile
    private final Set<Profiles.Owner> settling = new HashSet<>();
    // those of them who were given their inventory once more before that was done
    private final Map<Profiles.Owner, Player> again = new HashMap<>();
    // those of them whose inventory is not saved yet since the plugin was reloaded
    private final Map<Profiles.Owner, Loaded> unsaved = new HashMap<>();
    private final Set<UUID> seen = new HashSet<>();
    // players who have had the same inventory here since they began their trade
    private final Set<UUID> stayed = new HashSet<>();
    private final List<Retry> retries = new ArrayList<>();
    // what has to be stored before the player trades on, so that the next trade's number in the note tells the truth
    private final Map<Object, Profiles.Owner> pending = new HashMap<>();
    private boolean closed;
    private boolean stopped;

    TradeRecords(BazaarDatabase database, DbExecutor db, MarketManager market, VaultHook vault, SkyblockSave saver,
                 Logger logger, Consumer<StateRow> prices, Consumer<Player> deliver, LongSupplier clock) {
        this.database = database;
        this.db = db;
        this.market = market;
        this.vault = vault;
        this.saver = saver;
        this.logger = logger;
        this.prices = prices;
        this.deliver = deliver;
        this.clock = clock;
    }

    void profiles(Profiles source) {
        this.profiles = source;
    }

    void notes(SavedNotes source, String server) {
        this.notes = source;
        this.serverId = server;
    }

    /** This start of the server, as its records name it. */
    String run() {
        return run;
    }

    // ---- one trade

    /** What to write down with a trade that is about to be made. */
    TradeStore.Begin begin(Player player, boolean fromStorage) {
        stayed.add(player.getUniqueId());
        return new TradeStore.Begin(serverId, run, vault.balance(player), fromStorage ? Items.STORAGE_ASKED : Items.INVENTORY);
    }

    /** What to write down with coins that are kept for a player and about to be paid. */
    TradeStore.Begin beginKept(Player player) {
        return new TradeStore.Begin(serverId, run, vault.balance(player), Items.STORAGE_TOOK);
    }

    /** The trade is in the database with its record; nothing has moved yet. */
    Open opened(long id, Player player, UUID profile, TradeSide side, String itemId, long qty, double coins,
                TradeStore.Begin begin) {
        Open trade = new Open(id, player, profile, side, itemId, qty, coins, begin.purse(), begin.items() != Items.INVENTORY);
        open.put(id, trade);
        return trade;
    }

    /**
     * The storage has removed the items; the trade is made with this, unless the price is another now. Completes on the
     * main thread, with null when that could not be stored: then nothing may be paid.
     */
    CompletableFuture<BazaarDatabase.TradeOutcome> took(Open trade, Curve curve, double quoted) {
        double purse;
        try {
            purse = vault.balance(trade.handle);
        } catch (RuntimeException | LinkageError economy) {
            logger.log(Level.WARNING, "The economy doesn't answer; not " + name(trade) + ".", economy);
            return CompletableFuture.completedFuture(null);
        }
        trade.purse = purse;
        return db.submit("storage gave for trade " + trade.id,
                        () -> database.took(curve, trade.side, trade.qty, quoted, trade.id, purse))
                .handleAsync((outcome, failure) -> outcome, db.mainThread());
    }

    /** Whether nothing has been moved for a trade that is still open. */
    boolean untouched(Open trade) {
        return open.get(trade.id) == trade && trade.movedAt == 0 && !trade.unclear;
    }

    /**
     * Right before items and coins move, in the same tick. False when nothing may move: the inventory can't be marked,
     * or was loaded anew since, and another server may have looked into it for this trade meanwhile.
     */
    boolean moving(Open trade, Player now) {
        if (!trade.storage && !stayed.contains(trade.player)) {
            return false;
        }
        watch(trade.player, now);
        double purse = vault.balance(now);
        if (!same(purse, trade.purse)) {
            trade.purse = purse;
            write("note the purse before trade " + trade.id, () -> {
                database.trades().purse(trade.id, purse);
                return null;
            }, done -> { });
        }
        if (trade.storage || !notes.supported()) {
            return true;
        }
        String before = notes.read(trade.player);
        Long last = last(before);
        if (last != null && last >= trade.id) {
            renumber(trade);
            return false;
        }
        if (!notes.write(trade.player, String.valueOf(trade.id))) {
            return false;
        }
        trade.noteBefore = before == null ? "" : before;
        return true;
    }

    // The note is from before the database was started anew. Left like that, a trade cut off by a crash would seem to be
    // in the inventory, so the next one waits until the number is out of the saved note too.
    private void renumber(Open trade) {
        Profiles.Owner owner = new Profiles.Owner(trade.player, trade.profile);
        notes.write(trade.player, "");
        pending.put(owner, owner);
        saveNumber(trade.handle, owner);
    }

    private void saveNumber(Player handle, Profiles.Owner owner) {
        if (live(handle) == null || !profiles.isHolding(owner.player(), owner.profile())) {
            pending.remove(owner);      // leaving saved it
            return;
        }
        saver.saveNowAsync(owner.player()).whenComplete((saved, failure) -> {
            if (failure == null && Boolean.TRUE.equals(saved)) {
                pending.remove(owner);
            } else {
                retry(() -> saveNumber(handle, owner));
            }
        });
    }

    // the inventory is as it was before the trade after all
    private void unmark(Open trade) {
        if (trade.noteBefore != null) {
            notes.write(trade.player, trade.noteBefore);
            trade.noteBefore = null;
        }
    }

    /** Items and coins have moved. */
    void moved(Open trade) {
        trade.movedAt = clock.getAsLong();
        Player now = live(trade.handle);
        if (now == null) {
            expected.remove(trade.player);
        } else {
            expected.put(trade.player, balanceOf(now));
        }
        // with one purse for all profiles, those of another can't tell theirs from this one's any more
        unsure(moved(trade.player).stream().filter(other -> !Objects.equals(other.profile, trade.profile)).toList());
        finish(trade);
    }

    // not a number when the economy doesn't answer: that matches no purse, so staff are asked after a crash
    private double balanceOf(Player player) {
        try {
            return vault.balance(player);
        } catch (RuntimeException | LinkageError economy) {
            return Double.NaN;
        }
    }

    private void finish(Open trade) {
        if (trade.storage) {
            trade.saved = true;
        } else {
            save(trade);
        }
        if (closed) {
            if (trade.saved) {
                close(List.of(trade));
            } else {
                paid(List.of(trade));
            }
        }
    }

    /** The coins are kept for the player, and the record went with that. */
    void kept(Open trade) {
        open.remove(trade.id);
    }

    /**
     * Takes a trade back out of the market that will not be made. Completes on the main thread with whether the first
     * attempt was stored; one the database refuses is repeated. {@code stored} runs once it is: until then a stopped
     * server finds the trade on record and goes by that.
     */
    CompletableFuture<Boolean> takeBack(Open trade, Curve curve, Runnable stored) {
        open.remove(trade.id);
        unmark(trade);
        pending.put(trade.id, new Profiles.Owner(trade.player, trade.profile));
        return write("undo " + trade.side + " " + curve.id(), () -> database.undo(curve, trade.id), row -> {
                    pending.remove(trade.id);
                    prices.accept(row);
                    stored.run();
                })
                .handle((row, failure) -> failure == null);
    }

    /** The economy failed, so nobody knows whether the coins moved. {@code itemsMoved} is what is known of the items. */
    void unclear(Open trade, boolean itemsMoved) {
        trade.unclear = true;
        if (itemsMoved) {
            // a server that stops before that is saved still finds the trade on record
            expected.remove(trade.player);
            trade.movedAt = clock.getAsLong();
            finish(trade);
        } else {
            unmark(trade);
            ask(trade, false);
        }
    }

    private void ask(Open trade, boolean itemsMoved) {
        open.remove(trade.id);
        double change = trade.side == TradeSide.BUY ? -trade.coins : trade.coins;
        Profiles.Owner owner = profiles.whereNow(trade.player, trade.profile);
        TradeStore.Check check = check(owner, "The economy failed while paying for " + describe(trade.side, trade.qty, trade.itemId)
                + (itemsMoved ? "" : ", which was not completed"), itemsMoved ? 0 : -change, itemsMoved ? change : 0, null);
        MarketItem item = market.get(trade.itemId);
        List<BazaarDatabase.Undone> undone = itemsMoved ? List.of()
                : List.of(new BazaarDatabase.Undone(item == null ? null : item.curve(), trade.id));
        if (!itemsMoved) {
            pending.put(trade.id, new Profiles.Owner(trade.player, trade.profile));
        }
        write("ask about trade " + trade.id, () -> database.settleTrades(owner.player(), owner.profile(), List.of(trade.id),
                undone, 0, List.of(check)), changed -> {
                    pending.remove(trade.id);
                    if (changed != null) {
                        changed.forEach(prices);
                        ask(trade.handle, check);
                    }
                });
    }

    // ---- until it is saved

    private void save(Open trade) {
        trade.saving = true;
        saver.saveNowAsync(trade.player).whenComplete((saved, failure) -> {
            trade.saving = false;
            trade.nextSave = clock.getAsLong() + RETRY_MS;
            if (failure == null && Boolean.TRUE.equals(saved)) {
                trade.saved = true;
                if (closed && !stopped) {
                    close(List.of(trade));
                }
            }
        });
    }

    private void close(List<Open> all) {
        all.stream().filter(trade -> trade.unclear && !trade.closing).forEach(trade -> ask(trade, true));
        List<Open> trades = all.stream().filter(trade -> !trade.unclear && !trade.closing).toList();
        if (trades.isEmpty()) {
            return;
        }
        List<Long> ids = trades.stream().map(trade -> trade.id).toList();
        trades.forEach(trade -> trade.closing = true);
        db.submit("close " + ids.size() + " trades", () -> {
            database.trades().close(ids);
            return null;
        }).whenCompleteAsync((done, failure) -> {
            if (failure == null) {
                ids.forEach(open::remove);
            } else {
                trades.forEach(trade -> trade.closing = false);
            }
        }, db.mainThread());
    }

    /** Every second. */
    void tick() {
        long now = clock.getAsLong();
        List<Retry> due = retries.stream().filter(retry -> retry.at() <= now).toList();
        retries.removeAll(due);
        due.forEach(retry -> retry.work().run());
        List<Open> done = new ArrayList<>();
        paid(open.values().stream().filter(trade -> trade.movedAt > 0 && now - trade.movedAt >= COINS_SAVED_MS).toList());
        for (Open trade : List.copyOf(open.values())) {
            if (trade.movedAt == 0 || trade.closing || trade.looking) {
                continue;
            }
            if (!trade.saved && !trade.saving && now >= trade.nextSave && live(trade.handle) != null
                    && profiles.isHolding(trade.player, trade.profile)) {
                save(trade);
            }
            if (trade.saved && now - trade.movedAt >= COINS_SAVED_MS) {
                done.add(trade);
            }
        }
        if (!done.isEmpty()) {
            close(done);
        }
    }

    // from now on only the inventory has to tell
    private void paid(List<Open> trades) {
        List<Open> news = trades.stream().filter(trade -> !trade.saved && !trade.paid && !trade.unclear).toList();
        if (news.isEmpty()) {
            return;
        }
        news.forEach(trade -> trade.paid = true);
        List<Long> ids = news.stream().map(trade -> trade.id).toList();
        write("note that " + ids.size() + " trades are paid", () -> {
            database.trades().paid(ids);
            return null;
        }, done -> { });
    }

    /** Every tick: a purse that changes otherwise can't be read as proof any more. */
    void watch() {
        for (UUID player : List.copyOf(expected.keySet())) {
            List<Open> trades = moved(player);
            if (trades.isEmpty()) {
                expected.remove(player);
            } else {
                watch(player, live(trades.getFirst().handle));
            }
        }
    }

    private List<Open> moved(UUID player) {
        return open.values().stream().filter(trade -> trade.movedAt > 0 && trade.player.equals(player)).toList();
    }

    private void watch(UUID player, Player now) {
        Double should = expected.get(player);
        double purse = should == null || now == null ? Double.NaN : balanceOf(now);
        if (Double.isNaN(purse) || same(purse, should)) {
            return;
        }
        expected.remove(player);
        unsure(moved(player));
    }

    private void unsure(List<Open> all) {
        List<Open> trades = all.stream().filter(trade -> !trade.unsure).toList();
        if (trades.isEmpty()) {
            return;
        }
        trades.forEach(trade -> trade.unsure = true);
        List<Long> ids = trades.stream().map(trade -> trade.id).toList();
        write("note that the purse changed after " + ids.size() + " trades", () -> {
            database.trades().unsure(ids);
            return null;
        }, done -> { });
    }

    /** A former coop member's things are about to go elsewhere, their inventory included. */
    void changingHands(UUID player, UUID profile) {
        for (Open trade : List.copyOf(open.values())) {
            if (trade.movedAt > 0 && trade.player.equals(player) && profile.equals(trade.profile)) {
                if (trade.unclear) {
                    ask(trade, true);
                    continue;
                }
                open.remove(trade.id);
                write("close trade " + trade.id, () -> {
                    database.trades().close(List.of(trade.id));
                    return null;
                }, done -> { });
            }
        }
    }

    /** For onDisable, after the last database work ran. */
    void stopped() {
        stopped = true;
    }

    /** For onDisable, before the last database work runs. The economy saves when the server stops. */
    void close() {
        closed = true;
        List<Retry> left = List.copyOf(retries);
        retries.clear();
        left.forEach(retry -> retry.work().run());
        List<Open> moved = open.values().stream().filter(trade -> trade.movedAt > 0).toList();
        List<Open> done = moved.stream().filter(trade -> trade.saved && !trade.closing).toList();
        if (!done.isEmpty()) {
            close(done);
        }
        paid(moved);
    }

    // ---- an inventory is loaded

    /** Whether earlier trades of the player are still being settled or taken back. */
    boolean busy(UUID player) {
        if (settling.isEmpty() && pending.isEmpty()) {
            return false;
        }
        Profiles.Owner owner = new Profiles.Owner(player, profiles.active(player));
        return settling.contains(owner) || pending.containsValue(owner);
    }

    /**
     * The player has an inventory: they joined, or changed profile. Call before anything else can change their purse.
     *
     * @param saveFirst whether they were online before this plugin started, so their inventory is not saved yet
     */
    void loaded(Player player, boolean saveFirst) {
        UUID id = player.getUniqueId();
        stayed.remove(id);
        UUID profile = profiles.holding(id);
        if (closed || profile == null && profiles.used()) {
            return;
        }
        Profiles.Owner owner = new Profiles.Owner(id, profile);
        Long last = last(notes.supported() ? notes.read(id) : null);
        settleOwn(player, owner, last);
        if (!settling.add(owner)) {
            // what was read the first time tells more, but they may have traded on another server meanwhile
            again.put(owner, player);
            // leaving saved the inventory
            Loaded waiting = unsaved.remove(owner);
            if (waiting != null) {
                read(waiting);
            }
            return;
        }
        boolean first = seen.add(id);
        double purse;
        try {
            purse = vault.balance(player);
        } catch (RuntimeException | LinkageError economy) {
            logger.log(Level.WARNING, "The economy doesn't answer; the bazaar waits with the trades of " + player.getName()
                    + ".", economy);
            retry(() -> {
                settling.remove(owner);
                again.remove(owner);
                Player now = live(player);
                if (now != null && profiles.isHolding(id, profile)) {
                    loaded(now, saveFirst);
                }
            });
            return;
        }
        Loaded loaded = new Loaded(player, owner, last, purse, first);
        if (saveFirst) {
            unsaved.put(owner, loaded);
        }
        read(loaded);
    }

    // a record may only go once the inventory it was read from is saved
    private void saveFirst(Loaded loaded, Runnable then) {
        Profiles.Owner owner = loaded.owner();
        if (unsaved.get(owner) != loaded) {
            then.run();
            return;
        }
        if (live(loaded.handle()) == null || !profiles.isHolding(owner.player(), owner.profile())) {
            return;     // goes on when they are back on it
        }
        saver.saveNowAsync(owner.player()).whenComplete((saved, failure) -> {
            if (unsaved.get(owner) != loaded) {
                return;
            }
            if (failure == null && Boolean.TRUE.equals(saved)) {
                unsaved.remove(owner);
                then.run();
            } else {
                retry(() -> saveFirst(loaded, then));
            }
        });
    }

    private static Long last(String note) {
        if (note == null) {
            return null;
        }
        try {
            return note.isBlank() ? 0 : Long.parseLong(note.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // trades of this start of the server whose save was not confirmed before the player left: did it have them?
    private void settleOwn(Player player, Profiles.Owner owner, Long last) {
        for (Open trade : List.copyOf(open.values())) {
            if (last == null || trade.movedAt == 0 || trade.saved || trade.storage || !trade.player.equals(owner.player())
                    || !Objects.equals(trade.profile, owner.profile())) {
                continue;
            }
            if (trade.id <= last) {
                // that may also be the number of a later trade on another server, which knows better
                trade.looking = profiles.used();
                trade.saved = !trade.looking;
                continue;
            }
            if (trade.unclear) {
                ask(trade, false);
                continue;
            }
            notInInventory(player, trade);
        }
    }

    // the coins moved for certain, and the items are as they were before it
    private void notInInventory(Player player, Open trade) {
        open.remove(trade.id);
        double back = trade.side == TradeSide.BUY ? trade.coins : -trade.coins;
        MarketItem item = market.get(trade.itemId);
        List<BazaarDatabase.Undone> undone = List.of(new BazaarDatabase.Undone(item == null ? null : item.curve(), trade.id));
        logger.warning("The inventory of " + player.getName() + " (" + trade.player + ") was not saved with "
                + describe(trade.side, trade.qty, trade.itemId) + "; that trade is taken back.");
        pending.put(trade.id, new Profiles.Owner(trade.player, trade.profile));
        settle(player, new Profiles.Owner(trade.player, trade.profile), List.of(trade.id), undone, back, List.of(),
                () -> pending.remove(trade.id));
    }

    // what the records say of those whose number alone doesn't tell
    private void look(Player player, Profiles.Owner owner, List<TradeStore.Row> rows) {
        if (again.containsKey(owner)) {
            return;     // read once more, as they were elsewhere meanwhile
        }
        Set<Long> missing = new HashSet<>();
        rows.stream().filter(row -> Boolean.FALSE.equals(row.inInventory())).forEach(row -> missing.add(row.id()));
        for (Open trade : List.copyOf(open.values())) {
            if (!trade.looking || !trade.player.equals(owner.player()) || !Objects.equals(trade.profile, owner.profile())) {
                continue;
            }
            trade.looking = false;
            if (!missing.contains(trade.id)) {
                trade.saved = true;
            } else if (trade.unclear) {
                ask(trade, false);
            } else {
                notInInventory(player, trade);
            }
        }
    }

    private void read(Loaded loaded) {
        Profiles.Owner owner = loaded.owner();
        db.submit("read open trades of " + owner.player(), () -> database.trades().open(owner.player(), owner.profile()))
                .whenCompleteAsync((found, failure) -> {
                    if (failure != null) {
                        retry(() -> read(loaded));
                        return;
                    }
                    look(loaded.handle(), owner, found);
                    long now = clock.getAsLong();
                    List<TradeStore.Row> rows = new ArrayList<>(found);
                    rows.removeIf(row -> row.run().equals(run));
                    // without profiles every server has inventories of its own, so only that server can tell
                    boolean oneInventory = profiles.used();
                    List<TradeStore.Row> elsewhere = rows.stream().filter(row -> !row.server().equals(serverId)
                            && (!oneInventory || now - row.ts() < GIVEN_UP_MS)).toList();
                    rows.removeAll(elsewhere);
                    Runnable next = () -> {
                        if (rows.isEmpty()) {
                            unsaved.remove(owner);
                            settled(owner);
                        } else {
                            saveFirst(loaded, () -> settle(loaded, rows));
                        }
                    };
                    // once they have left again, that says nothing about a trade they may be making there now
                    if (!elsewhere.isEmpty() && live(loaded.handle()) != null && profiles.isHolding(owner.player(), owner.profile())) {
                        Long last = last(oneInventory && notes.supported() ? notes.read(owner.player()) : null);
                        List<Long> ids = elsewhere.stream().map(TradeStore.Row::id).toList();
                        write("mark trades of another server", () -> {
                            database.trades().seenElsewhere(ids, last);
                            return null;
                        }, done -> next.run());     // before their next trade puts a higher number in the note
                    } else {
                        next.run();
                    }
                }, db.mainThread());
    }

    private void settled(Profiles.Owner owner) {
        settling.remove(owner);
        Player now = again.remove(owner);
        if (now != null && live(now) != null && profiles.isHolding(owner.player(), owner.profile())) {
            loaded(live(now), false);
        }
    }

    private void settle(Loaded loaded, List<TradeStore.Row> rows) {
        // those before that are paid for certain, so they are in every purse there was since
        double before = rows.stream().filter(row -> !row.paid()).findFirst().map(TradeStore.Row::purse).orElse(0.0);
        // what the purse should be by the items they have, and what it would be had every trade gone through
        double should = before;
        double all = before;
        double back = 0;
        boolean proof = loaded.first();
        boolean onTheWay = false;
        boolean known = true;
        List<TradeStore.Row> undone = new ArrayList<>();
        List<TradeStore.Check> checks = new ArrayList<>();
        Profiles.Owner owner = profiles.whereNow(loaded.owner().player(), loaded.owner().profile());
        for (TradeStore.Row row : rows) {
            if (row.items() == Items.STORAGE_ASKED) {
                checks.add(check(owner, "It is not known whether a storage gave the items for "
                        + describe(row.side(), row.qty(), row.itemId()) + ". Say done if it did: the player is then paid",
                        row.coins(), 0, row.id()));
                continue;
            }
            Boolean has = row.items() == Items.STORAGE_TOOK ? Boolean.TRUE : row.inInventory() != null ? row.inInventory()
                    : loaded.last() == null ? null : Boolean.valueOf(row.id() <= loaded.last());
            if (has == null) {
                known = false;
            } else if (!has) {
                undone.add(row);
            }
            if (row.paid()) {
                back -= Boolean.FALSE.equals(has) ? row.change() : 0;
                continue;
            }
            proof &= !row.unsure() && row.server().equals(serverId);
            onTheWay |= same(loaded.purse(), row.purse()) || same(loaded.purse(), row.purse() + row.change());
            all += row.change();
            should += Boolean.TRUE.equals(has) ? row.change() : 0;
        }
        double coins = back;
        String trades = String.join(", ", rows.stream().filter(row -> row.items() != Items.STORAGE_ASKED)
                .map(row -> describe(row.side(), row.qty(), row.itemId())).toList());
        if (!known) {
            coins = 0;
            undone.clear();
            checks.add(check(owner, "Neither items nor coins are known of " + trades + ". Compare by hand; the answer changes"
                    + " nothing", 0, 0, null));
        } else if (proof && onTheWay) {
            coins += should - loaded.purse();
        } else if (round(should - all) != 0 || round(should - before) != 0) {
            checks.add(check(owner, "It is not known whether the coins moved for " + trades + ". The purse was "
                    + vault.formatTotal(before) + " before and " + vault.formatTotal(loaded.purse()) + " afterwards",
                    round(should - all), round(should - before), null));
        }
        coins = round(coins);
        List<BazaarDatabase.Undone> takenBack = undone.stream().map(row -> {
            MarketItem item = market.get(row.itemId());
            return new BazaarDatabase.Undone(item == null ? null : item.curve(), row.id());
        }).toList();
        logger.info("Settling trades of " + loaded.handle().getName() + " (" + owner.player() + ") the server did not finish: "
                + (trades.isEmpty() ? "from storage" : trades) + "; " + undone.size() + " taken back, "
                + (coins == 0 ? "no coins owed" : coins > 0 ? coins + " coins to pay" : -coins + " coins to take") + ".");
        settle(loaded.handle(), loaded.owner(), rows.stream().map(TradeStore.Row::id).toList(), takenBack, coins, checks,
                () -> settled(loaded.owner()));
    }

    private void settle(Player handle, Profiles.Owner key, List<Long> ids, List<BazaarDatabase.Undone> undone, double coins,
                        List<TradeStore.Check> checks, Runnable then) {
        Profiles.Owner owner = profiles.whereNow(key.player(), key.profile());
        write("settle trades of " + key.player(),
                () -> database.settleTrades(owner.player(), owner.profile(), ids, undone, coins, checks), changed -> {
                    then.run();
                    if (changed == null) {
                        return;
                    }
                    changed.forEach(prices);
                    checks.forEach(check -> ask(handle, check));
                    Player now = live(handle);
                    if (coins != 0 && now != null) {
                        deliver.accept(now);
                    }
                });
    }

    private TradeStore.Check check(Profiles.Owner owner, String text, double ifDone, double ifNot, Long trade) {
        return new TradeStore.Check(UUID.randomUUID().toString().replace("-", "").substring(20), owner.player(), owner.profile(),
                serverId, clock.getAsLong(), text, ifDone, ifNot, trade);
    }

    private void ask(Player player, TradeStore.Check check) {
        logger.severe("Bazaar trade of " + player.getName() + " (" + player.getUniqueId() + "): " + check.text()
                + ". Check it, then use /bazaar admin order-settle " + check.id() + " done, or undo if it did not happen.");
    }

    // ---- the rest

    private static Player live(Player handle) {
        return handle.getServer().getPlayer(handle.getUniqueId());
    }

    private boolean same(double a, double b) {
        return Math.abs(a - b) < vault.smallestCoin() / 2;
    }

    private double round(double coins) {
        return same(coins, 0) ? 0 : BazaarDatabase.clean(coins);
    }

    private static String describe(TradeSide side, long qty, String itemId) {
        if (itemId.equals(TradeStore.KEPT)) {
            return (side == TradeSide.BUY ? "taking" : "paying") + " coins of earlier trades";
        }
        return (side == TradeSide.BUY ? "buying " : "selling ") + String.format(Locale.ROOT, "%,d", qty) + " " + itemId;
    }

    private static String name(Open trade) {
        return describe(trade.side, trade.qty, trade.itemId) + " by " + trade.handle.getName() + " (" + trade.player + ")";
    }

    private void retry(Runnable work) {
        retries.add(new Retry(clock.getAsLong() + RETRY_MS, work));
    }

    // tried again until the database takes it; completes with the first attempt
    private <T> CompletableFuture<T> write(String what, Callable<T> work, Consumer<T> done) {
        return db.submit(what, work).whenCompleteAsync((result, failure) -> {
            if (failure == null) {
                done.accept(result);
            } else if (!closed) {
                logger.log(Level.WARNING, "Could not " + what + " yet; trying again.", failure);
                retry(() -> write(what, work, done));
            }
        }, db.mainThread());
    }
}
