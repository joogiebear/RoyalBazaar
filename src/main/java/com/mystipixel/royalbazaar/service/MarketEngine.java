package com.mystipixel.royalbazaar.service;

import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.market.Curve;
import com.mystipixel.royalbazaar.market.StateRow;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.DuplicateServerCheck;
import com.mystipixel.royalcommon.storage.Lease;
import org.bukkit.plugin.Plugin;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Price reversion, history snapshots and the 7-day and 24-hour figures drawn from them. With several servers
 * on one database only the server holding the {@code engine} lease runs them, so a price is never reverted
 * twice in one step and the history is read by one server only.
 *
 * <p>Runs on a database thread of its own: reading a week of history takes long enough that trades would
 * otherwise wait for it with the player's items or money already taken.
 */
public final class MarketEngine {

    private static final long HOUR_MS = 60L * 60L * 1000L;
    private static final long DAY_MS = 24L * HOUR_MS;
    // the 7-day low and high are read from the history, so they stay in it until it is safely past that
    private static final int EXTREMES_DAYS = 8;

    /**
     * What the engine needs from the plugin each step; read on the main thread, used on the engine's thread.
     * After {@code fullHistoryDays} the history is thinned to one point an hour; 0 or less keeps every snapshot.
     */
    public record Settings(List<Curve> curves, long stepMs, long snapshotIntervalMs, int retentionDays,
                           int fullHistoryDays) {
    }

    private final BazaarDatabase database;
    private final Logger logger;
    private final Consumer<List<StateRow>> onReverted;
    private final Consumer<Map<String, double[]>> onStats;
    private volatile Settings settings;
    private Lease.Keeper keeper;
    private volatile boolean stopped;
    // the engine's own database thread only
    private DuplicateServerCheck duplicates;
    private long lastStep;
    private boolean statsWritten;
    // how far the history is thinned already: to the hour's extremes, and to a single point an hour
    private long thinned;
    private long thinnedToOne;

    /**
     * @param onReverted gets the rows a step wrote, on the engine's thread
     * @param onStats gets the figures a step stored (see {@link BazaarDatabase#stats}), on the engine's thread
     */
    public MarketEngine(BazaarDatabase database, Settings settings, Logger logger,
                        Consumer<List<StateRow>> onReverted, Consumer<Map<String, double[]>> onStats) {
        this.database = database;
        this.settings = settings;
        this.logger = logger;
        this.onReverted = onReverted;
        this.onStats = onStats;
    }

    public void update(Settings settings) {
        this.settings = settings;
    }

    /** One step: revert prices, then write a snapshot if one is due. The engine's thread. */
    public void step() {
        Settings now = settings;
        try {
            List<StateRow> written = database.revert(now.curves());
            if (!written.isEmpty() && !stopped) {
                onReverted.accept(written);
            }
        } catch (SQLException e) {
            logger.log(Level.WARNING, "Price reversion failed", e);
        }
        long ts = System.currentTimeMillis();
        long pruneBefore = now.retentionDays() > 0 ? ts - now.retentionDays() * DAY_MS : 0;
        boolean snapshot = false;
        try {
            List<String> ids = now.curves().stream().map(Curve::id).toList();
            // half a step of slack, so a snapshot due a moment after this step isn't put off a whole step
            long due = Math.max(0, now.snapshotIntervalMs() - now.stepMs() / 2);
            snapshot = database.snapshotIfDue(ids, ts, due);
        } catch (SQLException e) {
            logger.log(Level.WARNING, "History snapshot failed", e);
        }
        if (snapshot && pruneBefore > 0) {
            try {
                database.prune(pruneBefore, () -> stopped);
            } catch (SQLException e) {
                logger.log(Level.WARNING, "Deleting old history failed; it is tried again after the next snapshot", e);
            }
        }
        if (snapshot && now.fullHistoryDays() > 0) {
            try {
                thin(ts, now.fullHistoryDays());
            } catch (SQLException e) {
                logger.log(Level.WARNING, "Thinning the price history failed; it is tried again after the next snapshot", e);
            }
        }
        // a week from a whole hour on, since thinning keeps the lowest and highest of whole hours;
        // the figures only move with the history; the first step also writes them, for a fresh lease holder
        if (snapshot || !statsWritten) {
            try {
                Map<String, double[]> stats = database.writeStats(hour(ts - 7L * DAY_MS), ts - DAY_MS);
                statsWritten = true;
                if (!stopped) {
                    onStats.accept(stats);
                }
            } catch (SQLException e) {
                logger.log(Level.WARNING, "History stats failed", e);
            }
        }
    }

    // whole hours only, so an hour is never thinned by halves
    private void thin(long now, int fullDays) throws SQLException {
        long toOne = hour(now - Math.max(fullDays, EXTREMES_DAYS) * DAY_MS);
        thinnedToOne = database.thinHistory(thinnedToOne, toOne, false, () -> stopped);
        if (thinnedToOne >= toOne) {
            long before = hour(now - fullDays * DAY_MS);
            thinned = database.thinHistory(Math.max(thinned, toOne), before, true, () -> stopped);
        }
    }

    private static long hour(long ts) {
        return ts - Math.floorMod(ts, HOUR_MS);
    }

    /**
     * Runs a step every settings step on whichever server holds the lease. The lease outlives three missed
     * steps, so a stopped server's job moves to another within that time.
     */
    public void start(Plugin plugin, DbExecutor db, String serverId) {
        stop();
        stopped = false;
        long stepMs = settings.stepMs();
        keeper = database.lease(serverId).keep("engine", Duration.ofMillis(stepMs * 3), this::stepIfDue, logger);
        keeper.start(plugin, db);
        if (database.isMysql() && duplicates == null) {
            db.submit("look for a second server called " + serverId, () -> {
                duplicates = database.duplicateServerCheck(serverId);
                return duplicates.beat();
            });
        }
    }

    // the keeper renews once per step; this keeps a renewal that came early from adding a step
    private void stepIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastStep < settings.stepMs() * 9 / 10) {
            return;
        }
        lastStep = now;
        if (duplicates != null) {
            try {
                duplicates.beat();
            } catch (SQLException e) {
                logger.log(Level.WARNING, "Could not check for a second server with this server's id", e);
            }
        }
        step();
    }

    /** Starts no more steps, and one still running no longer reports back. */
    public void stop() {
        stopped = true;
        if (keeper != null) {
            keeper.stop();
            keeper = null;
        }
    }
}
