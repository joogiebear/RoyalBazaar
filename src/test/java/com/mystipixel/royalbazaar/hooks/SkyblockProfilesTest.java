package com.mystipixel.royalbazaar.hooks;

import com.mystipixel.royalbazaar.data.BazaarDatabase;
import com.mystipixel.royalbazaar.data.OrderStore;
import com.mystipixel.royalbazaar.market.TradeSide;
import com.mystipixel.royalbazaar.message.MessageManager;
import com.mystipixel.royalbazaar.service.BazaarService;
import com.mystipixel.royalbazaar.service.OrderService;
import com.mystipixel.royalcommon.storage.MainQueue;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock.State;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

// the real helper and a real database under a pretended RoyalSkyblock; the test thread is the main thread
class SkyblockProfilesTest {

    private static final Logger LOG = Logger.getLogger("SkyblockProfilesTest");
    private static final String BUSY = "Your last trade is still going through.";

    @TempDir
    Path dir;
    private final BazaarService service = mock(BazaarService.class);
    private final OrderService orders = mock(OrderService.class);
    private final MessageManager messages = mock(MessageManager.class);
    private final Player player = mock(Player.class);
    private final UUID id = UUID.randomUUID();
    private final Server server = mock(Server.class);
    private final Plugin plugin = mock(Plugin.class);
    private BazaarDatabase database;
    private MainQueue main;
    private DbExecutor db;
    private SkyblockProfiles profiles;
    private int made;

    @BeforeEach
    void setup() throws Exception {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(LOG);
        when(server.getPlayer(id)).thenReturn(player);
        when(player.getUniqueId()).thenReturn(id);
        when(orders.run()).thenReturn("thisrun");
        when(messages.get(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        YamlConfiguration storage = new YamlConfiguration();
        storage.set("type", "SQLITE");
        database = new BazaarDatabase(dir.toFile(), storage, LOG);
        database.init();
        main = new MainQueue(task -> { }, LOG);
        db = new DbExecutor("SkyblockProfilesTest", main, LOG);
    }

    @AfterEach
    void close() {
        main.finish(db, Duration.ofSeconds(5));
        database.close();
    }

    // one start of the server
    private PretendSkyblock boot(PretendSkyblock skyblock) throws Exception {
        if (profiles != null) {
            profiles.stop();
        }
        profiles = new SkyblockProfiles(plugin, service, messages);
        profiles.start(orders, database, db, "one", ProfileScope.builder(dir.toFile(), LOG), skyblock);
        settle(skyblock);
        return skyblock;
    }

    private void settle(PretendSkyblock skyblock) {
        for (int i = 0; i < 10; i++) {
            CompletableFuture<?> done = db.submit("wait", () -> null);
            await(done::isDone);
            skyblock.settle();
            main.drain();
        }
    }

    private void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            main.drain();
            assertTrue(System.nanoTime() < deadline, "nothing came");
            Thread.onSpinWait();
        }
    }

    private long order(UUID owner, UUID profile) throws Exception {
        return order(owner, profile, true);
    }

    private long order(UUID owner, UUID profile, boolean settled) throws Exception {
        String move = "move" + made++;
        long order = database.orders().place(new OrderStore.NewOrder(owner, profile, "minecraft:wheat", TradeSide.BUY, 5, 4, 20, 0),
                List.of(), new OrderStore.NewMove(move, "one", "earlier", 0, 20, 100), 50);
        if (settled) {
            database.orders().settle(move, null, true, 0.01);
        }
        database.addReturns(owner, List.of(new BazaarDatabase.PendingReturn("minecraft:wheat", new byte[]{1}, profile)));
        return order;
    }

    private int kept(UUID owner, UUID profile) throws Exception {
        return database.takeReturns(owner, profile, stack -> { }).size();
    }

    @Test
    void withoutRoyalSkyblockEveryPlayerTradesForThemselves() throws Exception {
        long order = order(id, null);
        PretendSkyblock none = boot(new PretendSkyblock(State.ABSENT));
        none.joinWithoutProfile(id);
        assertFalse(profiles.used());
        assertNull(profiles.active(id));
        assertFalse(profiles.notReady(id));
        assertFalse(profiles.closed(id));
        assertTrue(profiles.isOn(id, null));
        assertTrue(profiles.supported());
        assertFalse(profiles.ironman(id));
        settle(none);
        assertNull(database.orders().order(order).profile());
        assertEquals(1, kept(id, null));
        assertEquals(new com.mystipixel.royalbazaar.service.Profiles.Owner(id, null), profiles.whereNow(id, null));
    }

    @Test
    void withoutRoyalSkyblockTheNoteIsInThePlayersOwnFile() throws Exception {
        PersistentDataContainer file = mock(PersistentDataContainer.class);
        AtomicReference<String> stored = new AtomicReference<>();
        when(player.getPersistentDataContainer()).thenReturn(file);
        when(file.getOrDefault(any(), any(), any())).thenAnswer(i -> stored.get() == null ? i.getArgument(2) : stored.get());
        doAnswer(i -> { stored.set(i.getArgument(2)); return null; }).when(file).set(any(), any(), any());
        doAnswer(i -> { stored.set(null); return null; }).when(file).remove(any());
        boot(new PretendSkyblock(State.ABSENT));
        UUID stranger = UUID.randomUUID();
        assertNull(profiles.read(stranger), "offline");
        assertFalse(profiles.write(stranger, "a"));
        assertEquals("", profiles.read(id));
        assertTrue(profiles.write(id, "a,b"));
        assertEquals("a,b", profiles.read(id));
        assertTrue(profiles.write(id, ""));
        assertNull(stored.get());
    }

    @Test
    void withRoyalSkyblockEverythingBelongsToTheActiveProfile() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID first = skyblock.create(id, "solo");
        UUID second = skyblock.create(id, "ironman");
        assertTrue(profiles.used());
        skyblock.startJoining(id);
        assertTrue(profiles.notReady(id));
        assertFalse(profiles.closed(id), "only loading");
        assertNull(profiles.read(id));
        skyblock.join(id, first);
        settle(skyblock);
        assertEquals(first, profiles.active(id));
        assertTrue(profiles.isOn(id, first));
        assertFalse(profiles.isOn(id, second));
        assertFalse(profiles.isOn(id, null));
        assertTrue(profiles.write(id, "a"));
        assertEquals("a", profiles.read(id));
        verify(service).deliverReturns(player);
        assertTrue(skyblock.switchTo(id, second));
        settle(skyblock);
        assertEquals(second, profiles.active(id));
        assertEquals("", profiles.read(id), "each profile has a note of its own");
        assertTrue(profiles.ironman(id));
        verify(service, times(2)).deliverReturns(player);
    }

    @Test
    void theInventoryIsKnownBeforeOldThingsHaveMoved() throws Exception {
        order(id, null);
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID first = skyblock.create(id, "solo");
        skyblock.join(id, first);
        assertNull(profiles.active(id));
        assertTrue(profiles.isHolding(id, first));
        assertEquals("", profiles.read(id));
        settle(skyblock);
        assertEquals(first, profiles.active(id));
    }

    @Test
    void aNewInventoryIsReadAndOldScreensClose() throws Exception {
        boot(new PretendSkyblock());
        AtomicReference<Player> closed = new AtomicReference<>();
        profiles.closeScreens(closed::set);
        profiles.entered(player);
        verify(orders).loaded(player);
        assertSame(player, closed.get());
    }

    @Test
    void theBazaarIsClosedWhileNobodyKnowsTheProfiles() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID first = skyblock.create(id, "solo");
        skyblock.join(id, first);
        settle(skyblock);
        assertNotNull(profiles.active(id));
        for (State state : List.of(State.OFF, State.TOO_OLD, State.ABSENT)) {
            skyblock.setState(state);
            assertTrue(profiles.used(), state.name());
            assertNull(profiles.active(id), state.name());
            assertNull(profiles.holding(id), state.name());
            assertTrue(profiles.notReady(id), state.name());
            assertTrue(profiles.closed(id), state.name());
            assertNull(profiles.read(id), state.name());
            assertFalse(profiles.write(id, "a"), state.name());
            assertEquals(state != State.TOO_OLD, profiles.supported());
        }
    }

    @Test
    void aSwitchWaitsForATradeUnlessItIsForced() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID first = skyblock.create(id, "solo");
        UUID second = skyblock.create(id, "solo");
        skyblock.join(id, first);
        settle(skyblock);
        when(service.trading(id)).thenReturn(true);
        assertFalse(skyblock.switchTo(id, second));
        assertEquals(BUSY, skyblock.lastDenyMessage());
        when(service.trading(id)).thenReturn(false);
        when(orders.holds(id)).thenReturn(true);
        assertFalse(skyblock.switchTo(id, second), "an unsaved hand-over holds a switch up");
        skyblock.forceSwitch(id, second);
        assertEquals(second, profiles.active(id));
        when(orders.holds(id)).thenReturn(false);
        assertTrue(skyblock.switchTo(id, first));
    }

    @Test
    void whatAFormerMemberHadGoesWhereTheRestOfTheirThingsGo() throws Exception {
        UUID owner = UUID.randomUUID();
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID coop = skyblock.create(owner, "coop");
        UUID own = skyblock.create(id, "solo");
        skyblock.addMember(coop, id);
        skyblock.join(id, coop);
        settle(skyblock);
        long theirs = order(id, coop);
        long owners = order(owner, coop);
        reset(service);
        doAnswer(i -> {
            assertEquals(coop, database.orders().order(theirs).profile(), "told before anything moves");
            return null;
        }).when(orders).changingHands(id, coop);
        skyblock.kick(coop, id, own);
        assertTrue(profiles.notReady(id), "until it has moved");
        assertEquals(new com.mystipixel.royalbazaar.service.Profiles.Owner(id, own), profiles.whereNow(id, coop));
        settle(skyblock);
        verify(orders).changingHands(id, coop);
        assertEquals(own, database.orders().order(theirs).profile());
        assertEquals(coop, database.orders().order(owners).profile());
        verify(service, atLeastOnce()).deliverReturns(player);
        assertEquals(0, kept(id, coop));
        assertEquals(1, kept(id, own));
        assertEquals(1, kept(owner, coop));
    }

    @Test
    void aMemberCanClaimWhatAFormerOneLeft() throws Exception {
        UUID former = UUID.randomUUID();
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID coop = skyblock.create(id, "coop");
        skyblock.addMember(coop, former);
        skyblock.join(id, coop);
        settle(skyblock);
        long left = order(former, coop);
        skyblock.removeMember(coop, former, true);
        skyblock.claim(coop, former, id);
        settle(skyblock);
        verify(orders).changingHands(former, coop);
        assertEquals(id, database.orders().order(left).player());
        assertEquals(1, kept(id, coop));
    }

    @Test
    void whatWasOnAProfileThatIsGoneGoesToo() throws Exception {
        UUID former = UUID.randomUUID();
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID coop = skyblock.create(id, "coop");
        UUID other = skyblock.create(id, "solo");
        skyblock.addMember(coop, former);
        skyblock.join(id, other);
        settle(skyblock);
        long mine = order(id, coop);
        long theirs = order(former, coop);
        skyblock.delete(coop);
        settle(skyblock);
        assertNull(database.orders().order(mine));
        assertEquals(0, kept(id, coop));
        assertNotNull(database.orders().order(theirs), "still owed to them");
        skyblock.expire(coop, former);
        settle(skyblock);
        assertNull(database.orders().order(theirs));
        assertEquals(0, kept(former, coop));
    }

    @Test
    void ordersFromBeforeRoyalSkyblockGoToTheOldestProfileThatMayHaveThem() throws Exception {
        long order = order(id, null);
        long cutOff = order(id, null, false);
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID ironman = skyblock.create(id, "ironman");
        skyblock.join(id, ironman);
        settle(skyblock);
        assertEquals(ironman, profiles.active(id), "the new profile works meanwhile");
        assertNull(database.orders().order(order).profile());
        verify(messages).send(eq(player), eq("profiles.old-data-waits"), anyString());

        UUID solo = skyblock.create(id, "solo");
        UUID later = skyblock.create(id, "solo");
        assertTrue(skyblock.switchTo(id, later));
        settle(skyblock);
        assertEquals(solo, database.orders().order(order).profile());
        assertTrue(database.orders().order(cutOff).checking(), "its note is in the old inventory, so staff decide");
        verify(messages).send(eq(player), eq("profiles.old-data-moved"), anyString());
        assertEquals(2, kept(id, solo));
        assertEquals(0, kept(id, null));
    }

    @Test
    void afterRoyalSkyblockIsRemovedStaffGiveThingsBack() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID first = skyblock.create(id, "solo");
        skyblock.join(id, first);
        settle(skyblock);
        assertNotNull(profiles.active(id));
        long order = order(id, first);
        assertFalse(profiles.scope().confirmRemoval("Staff"), "still there");

        PretendSkyblock gone = boot(new PretendSkyblock(State.ABSENT));
        gone.joinWithoutProfile(id);
        assertTrue(profiles.closed(id));
        assertTrue(profiles.scope().confirmRemoval("Staff"));
        gone = boot(new PretendSkyblock(State.ABSENT));
        gone.joinWithoutProfile(id);
        assertFalse(profiles.used());
        assertEquals(0, kept(id, null), "nothing of a profile by itself");
        assertEquals(List.of(first), database.profilesWithThings(id));

        reset(service);
        CompletableFuture<ProfileScope.Outcome> back = profiles.scope().handBack(id, first);
        assertTrue(profiles.notReady(id));
        assertFalse(profiles.isOn(id, null));
        await(back::isDone);
        assertEquals(ProfileScope.Outcome.MOVED, back.join());
        assertFalse(profiles.notReady(id));
        verify(service).deliverReturns(player);
        assertNull(database.orders().order(order).profile());
        assertEquals(1, kept(id, null));
    }
}
