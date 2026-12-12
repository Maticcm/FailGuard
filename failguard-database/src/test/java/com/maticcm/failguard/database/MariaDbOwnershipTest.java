package com.maticcm.failguard.database;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.StandbyPrepare;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.mariadb.jdbc.MariaDbDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("mariadb")
class MariaDbOwnershipTest {
    private static final Duration TTL = Duration.ofSeconds(30);
    private final UUID stream = UUID.randomUUID();
    private DataSource source;
    private OwnershipStore store;

    @BeforeEach
    void provision() throws Exception {
        String url = Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_URL"),
                "Provide an isolated MariaDB fixture URL");
        var dataSource = new MariaDbDataSource(url);
        dataSource.setUser(requiredFixtureEnv("FAILGUARD_TEST_MARIADB_USER"));
        dataSource.setPassword(requiredFixtureEnv("FAILGUARD_TEST_MARIADB_PASSWORD"));
        source = dataSource;
        store = new OwnershipStore(source);
        try (var conn = source.getConnection(); var migration = getClass().getResourceAsStream("/db/V001__ownership.sql");
                var sql = conn.createStatement()) {
            sql.execute(new String(Objects.requireNonNull(migration).readAllBytes(), StandardCharsets.UTF_8));
            try (var commits = getClass().getResourceAsStream("/db/V002__committed_ticks.sql")) {
                sql.execute(new String(Objects.requireNonNull(commits).readAllBytes(), StandardCharsets.UTF_8));
            }
            try (var closures = getClass().getResourceAsStream("/db/V003__route_closures.sql")) {
                sql.execute(new String(Objects.requireNonNull(closures).readAllBytes(), StandardCharsets.UTF_8));
            }
            try (var readiness = getClass().getResourceAsStream("/db/V004__route_readiness.sql")) {
                sql.execute(new String(Objects.requireNonNull(readiness).readAllBytes(), StandardCharsets.UTF_8));
            }
            try (var permits = getClass().getResourceAsStream("/db/V005__release_permits.sql")) {
                sql.execute(new String(Objects.requireNonNull(permits).readAllBytes(), StandardCharsets.UTF_8));
            }
            try (var health = getClass().getResourceAsStream("/db/V006__simulation_health.sql")) {
                sql.execute(new String(Objects.requireNonNull(health).readAllBytes(), StandardCharsets.UTF_8));
            }
            try (var proxyBoot = getClass().getResourceAsStream("/db/V007__proxy_boot.sql")) {
                sql.execute(new String(Objects.requireNonNull(proxyBoot).readAllBytes(), StandardCharsets.UTF_8));
            }
            try (var successorClosures = getClass().getResourceAsStream("/db/V008__proxy_successor_closures.sql")) {
                sql.execute(new String(Objects.requireNonNull(successorClosures).readAllBytes(), StandardCharsets.UTF_8));
            }
            try (var provision = conn.prepareStatement("INSERT INTO failguard_ownership_v1 (stream_id) VALUES (?)")) {
                provision.setBytes(1, streamBytes());
                assertEquals(1, provision.executeUpdate());
            }
        }
    }

    @Test
    void proxyBootSuccessionRejectsAnOldPredecessorAndAnUntrustedSigner() throws Exception {
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxy = keys.generateKeyPair();
        var boots = new ProxyBootStore(source, proxy.getPublic());
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        assertTrue(boots.current(stream).isEmpty());
        assertEquals(1, boots.claim(stream, first, Optional.empty(), proxy.getPrivate()).generation());
        assertThrows(IllegalStateException.class,
                () -> boots.claim(stream, first, Optional.of(first), proxy.getPrivate()));
        assertThrows(IllegalStateException.class,
                () -> boots.claim(stream, second, Optional.empty(), proxy.getPrivate()));
        var next = boots.claim(stream, second, Optional.of(first), proxy.getPrivate());
        assertEquals(2, next.generation());
        assertEquals(first, next.predecessor());
        assertArrayEquals(next.signature(), boots.claim(stream, second, Optional.of(first), proxy.getPrivate()).signature());
        assertThrows(IllegalStateException.class,
                () -> boots.claim(stream, UUID.randomUUID(), Optional.of(first), proxy.getPrivate()));
        assertThrows(SQLException.class,
                () -> boots.claim(stream, first, Optional.of(second), proxy.getPrivate()));
        assertThrows(IllegalArgumentException.class,
                () -> boots.claim(stream, UUID.randomUUID(), Optional.of(second), keys.generateKeyPair().getPrivate()));
        assertEquals(second, boots.current(stream).orElseThrow().session());
        assertTrue(store.recordedOwner(stream).isEmpty());
    }

    @Test
    void processHeartbeatDoesNotConcealAStalledSimulationOrAFormerOwner() throws Exception {
        var health = new SimulationHealthStore(source);
        var primary = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        assertTrue(health.observe(primary).isEmpty());
        assertTrue(health.publish(primary, 1, 25));
        try (var connection = source.getConnection(); var statement = connection.prepareStatement("""
                UPDATE failguard_simulation_health_v1
                SET process_seen_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 30 SECOND),
                    simulation_seen_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 30 SECOND)
                WHERE stream_id = ?
                """)) {
            statement.setBytes(1, streamBytes());
            assertEquals(1, statement.executeUpdate());
        }
        assertTrue(health.publish(primary, 1, 26));
        var duplicate = health.observe(primary).orElseThrow();
        assertEquals(25, duplicate.completedTick());
        assertTrue(duplicate.processAge().compareTo(Duration.ofSeconds(29)) >= 0);
        assertTrue(duplicate.simulationAge().compareTo(Duration.ofSeconds(29)) >= 0);

        assertTrue(health.publish(primary, 2, 25));
        var stalled = health.observe(primary).orElseThrow();
        assertEquals(2, stalled.sequence());
        assertTrue(stalled.processAge().compareTo(Duration.ofSeconds(10)) < 0);
        assertTrue(stalled.simulationAge().compareTo(Duration.ofSeconds(29)) >= 0);

        assertTrue(health.publish(primary, 3, 26));
        var progressing = health.observe(primary).orElseThrow();
        assertEquals(26, progressing.completedTick());
        assertTrue(progressing.simulationAge().compareTo(Duration.ofSeconds(10)) < 0);

        expire();
        assertFalse(health.publish(primary, 4, 27));
        assertTrue(health.observe(primary).isPresent());
        var successor = store.tryAcquire(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
        assertFalse(health.publish(primary, 4, 27));
        assertTrue(health.observe(primary).isEmpty());
        assertTrue(health.observe(successor).isEmpty());
        assertTrue(health.publish(successor, 1, 10));
        assertEquals(10, health.observe(successor).orElseThrow().completedTick());
    }

    @Test
    void healthCanBeObservedWhileAnIdleTransactionLocksOwnership() throws Exception {
        var health = new SimulationHealthStore(source);
        var primary = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        assertTrue(health.publish(primary, 1, 25));
        try (var stalled = source.getConnection(); var options = stalled.createStatement();
             var readers = Executors.newSingleThreadExecutor()) {
            options.execute("SET SESSION idle_transaction_timeout=3");
            stalled.setAutoCommit(false);
            assertEquals(1, OwnershipStore.lockEpoch(stalled, streamBytes()));
            var sample = readers.submit(() -> health.observe(primary).orElseThrow());
            assertEquals(25, sample.get(2, TimeUnit.SECONDS).completedTick());

            var reconciled = readers.submit(() -> store.current(stream).orElseThrow());
            assertEquals(primary, reconciled.get(6, TimeUnit.SECONDS));
            assertFalse(stalled.isValid(1));
        }
    }

    @Test
    void protectedAcquisitionRequiresTheExactProxyClosureEvenAfterLeaseExpiry() throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var trusted = generator.generateKeyPair();
        var other = generator.generateKeyPair();
        var proxy = UUID.randomUUID();
        var replacement = UUID.randomUUID();
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var routes = new RouteClosureStore(source, proxy, trusted.getPublic());
        var proof = RouteClosureStore.sign(owner, proxy, trusted.getPrivate());
        var unknownOwner = new OwnershipStore.Fence(stream, UUID.randomUUID(), owner.epoch());
        assertThrows(IllegalStateException.class,
                () -> routes.publish(RouteClosureStore.sign(unknownOwner, proxy, trusted.getPrivate())));
        assertThrows(IllegalArgumentException.class,
                () -> routes.publish(RouteClosureStore.sign(owner, proxy, other.getPrivate())));
        assertThrows(IllegalArgumentException.class,
                () -> routes.publish(RouteClosureStore.sign(owner, UUID.randomUUID(), trusted.getPrivate())));
        assertFalse(routes.isClosed(stream, 1));
        assertFalse(routes.hasPublished(proof));
        expire();
        assertTrue(store.current(stream).isEmpty());
        assertEquals(owner, store.recordedOwner(stream).orElseThrow());
        assertTrue(routes.tryAcquireAfterClose(stream, replacement, 1, TTL).isEmpty());

        var faulty = new RouteClosureStore(withLostCommitResponse(source), proxy, trusted.getPublic());
        assertThrows(SQLException.class, () -> faulty.publish(proof));
        assertTrue(routes.isClosed(stream, 1));
        assertTrue(routes.hasPublished(proof));
        routes.publish(proof);
        var wrongKey = new RouteClosureStore(source, proxy, other.getPublic());
        var wrongSession = new RouteClosureStore(source, UUID.randomUUID(), trusted.getPublic());
        assertTrue(wrongKey.tryAcquireAfterClose(stream, replacement, 1, TTL).isEmpty());
        assertTrue(wrongSession.tryAcquireAfterClose(stream, replacement, 1, TTL).isEmpty());
        assertEquals(new OwnershipStore.Fence(stream, replacement, 2),
                routes.tryAcquireAfterClose(stream, replacement, 1, TTL).orElseThrow());
        assertFalse(routes.isClosed(stream, 1));
        assertTrue(routes.hasPublished(proof));
        assertThrows(IllegalStateException.class, () -> routes.publish(proof));
    }

    @Test
    void closureDoesNotBypassTheOldLease() throws Exception {
        var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var proxy = UUID.randomUUID();
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var routes = new RouteClosureStore(source, proxy, key.getPublic());
        routes.publish(RouteClosureStore.sign(owner, proxy, key.getPrivate()));
        assertTrue(routes.isClosed(stream, 1));
        assertTrue(routes.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        assertEquals(owner, store.current(stream).orElseThrow());
    }

    @Test
    void successorClosureFencesTheExactOldOwnerAndCommit(@TempDir java.nio.file.Path directory) throws Exception {
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxyKey = keys.generateKeyPair();
        var standbyKey = keys.generateKeyPair();
        var predecessor = UUID.randomUUID();
        var successor = UUID.randomUUID();
        var primary = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var boots = new ProxyBootStore(source, proxyKey.getPublic());
        var commits = new CommitStore(source, standbyKey.getPublic());
        var closes = new RouteSuccessorStore(source, predecessor, successor, proxyKey.getPublic());
        var oldRelease = new RouteReleaseStore(source, predecessor, proxyKey.getPublic());
        var successorRelease = new RouteReleaseStore(source, successor, proxyKey.getPublic());
        var head = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        var later = new TickMutation(stream, UUID.randomUUID(), 1, 2, 1, new byte[] {2});
        boots.claim(stream, predecessor, Optional.empty(), proxyKey.getPrivate());

        try (var journal = TickJournal.open(directory.resolve("succession.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            var prepares = new StandbyPrepare(journal, standbyKey.getPrivate());
            commits.commit(primary, head, prepares.prepare(head));
            journal.recordDecision(1, head.operation(), TickJournal.State.COMMITTED);
            var laterReceipt = prepares.prepare(later);
            assertTrue(oldRelease.grantCurrentHead(primary, proxyKey.getPrivate()));
            assertTrue(oldRelease.allows(primary, head));
            assertThrows(IllegalStateException.class, () -> closes.publish(primary, proxyKey.getPrivate()));
            assertEquals(RouteSuccessorStore.Recovery.PENDING,
                    RouteSuccessorStore.recover(source, primary, successor, proxyKey.getPublic(), proxyKey.getPrivate()));

            boots.claim(stream, successor, Optional.of(predecessor), proxyKey.getPrivate());
            assertFalse(oldRelease.allows(primary, head));
            assertFalse(successorRelease.grantCurrentHead(primary, proxyKey.getPrivate()));
            assertFalse(closes.isClosed(stream, 1));
            var unreleased = RouteSuccessorStore.afterUnreleasedCommit(source, predecessor, successor, proxyKey.getPublic());
            assertThrows(IllegalStateException.class, () -> unreleased.publish(primary, proxyKey.getPrivate()));
            assertThrows(IllegalArgumentException.class, () -> closes.publish(primary, standbyKey.getPrivate()));
            var wrongOwner = new OwnershipStore.Fence(stream, UUID.randomUUID(), 1);
            assertThrows(IllegalStateException.class, () -> closes.publish(wrongOwner, proxyKey.getPrivate()));
            assertEquals(RouteSuccessorStore.Recovery.PENDING,
                    RouteSuccessorStore.recover(source, wrongOwner, successor, proxyKey.getPublic(), proxyKey.getPrivate()));
            try (var connection = source.getConnection();
                    var select = connection.prepareStatement("""
                            SELECT signature FROM failguard_release_permit_v1 WHERE stream_id = ? AND operation_id = ?
                            """);
                    var update = connection.prepareStatement("""
                            UPDATE failguard_release_permit_v1 SET signature = ?
                            WHERE stream_id = ? AND operation_id = ?
                            """)) {
                select.setBytes(1, OwnershipStore.id(stream));
                select.setBytes(2, OwnershipStore.id(head.operation()));
                byte[] signature;
                try (var rows = select.executeQuery()) {
                    assertTrue(rows.next());
                    signature = rows.getBytes(1);
                }
                update.setBytes(2, OwnershipStore.id(stream));
                update.setBytes(3, OwnershipStore.id(head.operation()));
                update.setBytes(1, new byte[signature.length]);
                assertEquals(1, update.executeUpdate());
                assertEquals(RouteSuccessorStore.Recovery.PENDING,
                        RouteSuccessorStore.recover(source, primary, successor, proxyKey.getPublic(), proxyKey.getPrivate()));
                assertFalse(closes.hasPublished(primary));
                update.setBytes(1, signature);
                assertEquals(1, update.executeUpdate());
            }

            var uncertain = withLostCommitResponse(source);
            assertThrows(SQLException.class, () ->
                    RouteSuccessorStore.recover(uncertain, primary, successor, proxyKey.getPublic(), proxyKey.getPrivate()));
            assertTrue(closes.hasPublished(primary));
            assertEquals(RouteSuccessorStore.Recovery.ALREADY_CLOSED,
                    RouteSuccessorStore.recover(source, primary, successor, proxyKey.getPublic(), proxyKey.getPrivate()));
            closes.publish(primary, proxyKey.getPrivate());
            assertTrue(closes.isClosed(stream, 1));
            assertTrue(closes.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
            assertThrows(IllegalStateException.class, () -> commits.commit(primary, later, laterReceipt));
            assertEquals(CommitStore.Outcome.COMMITTED, commits.decide(head));
            assertEquals(CommitStore.Outcome.ABSENT, commits.decide(later));

            expire();
            var anotherBoot = new RouteSuccessorStore(source, predecessor, UUID.randomUUID(), proxyKey.getPublic());
            assertTrue(anotherBoot.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
            var replacement = closes.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
            assertEquals(2, replacement.epoch());
            assertEquals(java.util.List.of(head), commits.recover(replacement, journal));
            assertEquals(java.util.List.of(head), commits.recover(replacement, journal));
            assertEquals(TickJournal.State.ABORTED, journal.state(later.operation()));
        }
    }

    @Test
    void successorClosureRequiresPredecessorPermitForTheCurrentHead(@TempDir java.nio.file.Path directory)
            throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxyKey = generator.generateKeyPair();
        var standbyKey = generator.generateKeyPair();
        var predecessor = UUID.randomUUID();
        var successor = UUID.randomUUID();
        var primary = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var boots = new ProxyBootStore(source, proxyKey.getPublic());
        var commits = new CommitStore(source, standbyKey.getPublic());
        boots.claim(stream, predecessor, Optional.empty(), proxyKey.getPrivate());
        var head = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        var later = new TickMutation(stream, UUID.randomUUID(), 1, 2, 1, new byte[] {2});

        try (var journal = TickJournal.open(directory.resolve("no-permit.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            var prepares = new StandbyPrepare(journal, standbyKey.getPrivate());
            commits.commit(primary, head, prepares.prepare(head));
            journal.recordDecision(1, head.operation(), TickJournal.State.COMMITTED);
            assertTrue(new RouteReleaseStore(source, predecessor, proxyKey.getPublic())
                    .grantCurrentHead(primary, proxyKey.getPrivate()));
            commits.commit(primary, later, prepares.prepare(later));
        }
        boots.claim(stream, successor, Optional.of(predecessor), proxyKey.getPrivate());
        var close = new RouteSuccessorStore(source, predecessor, successor, proxyKey.getPublic());
        assertThrows(IllegalStateException.class, () -> close.publish(primary, proxyKey.getPrivate()));
        var unreleased = RouteSuccessorStore.afterUnreleasedCommit(source, predecessor, successor, proxyKey.getPublic());
        assertFalse(unreleased.isClosed(stream, 1));
        assertEquals(RouteSuccessorStore.Recovery.PUBLISHED,
                RouteSuccessorStore.recover(source, primary, successor, proxyKey.getPublic(), proxyKey.getPrivate()));
        assertTrue(unreleased.hasPublished(primary));
        assertFalse(close.hasPublished(primary));
        assertTrue(unreleased.isClosed(stream, 1));
        assertTrue(unreleased.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        expire();
        assertTrue(close.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        assertEquals(2, unreleased.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).orElseThrow().epoch());
        assertEquals(later.operation(), commits.committedHead(stream).orElseThrow().operation());
    }

    @Test
    void aFollowingProxyBootRequiresTheExactHistoricalClosureAndCurrentSuccession(@TempDir java.nio.file.Path directory) throws Exception {
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxy = keys.generateKeyPair();
        var standby = keys.generateKeyPair();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var third = UUID.randomUUID();
        var boots = new ProxyBootStore(source, proxy.getPublic());
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var head = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        var servingBoot = boots.claim(stream, first, Optional.empty(), proxy.getPrivate());
        try (var journal = TickJournal.open(directory.resolve("stale-boot.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            new CommitStore(source, standby.getPublic()).commit(owner, head,
                    new StandbyPrepare(journal, standby.getPrivate()).prepare(head));
        }
        assertTrue(new RouteReleaseStore(source, first, proxy.getPublic()).grantCurrentHead(owner, proxy.getPrivate()));
        var intermediateBoot = boots.claim(stream, second, Optional.of(first), proxy.getPrivate());
        var closes = new RouteSuccessorStore(source, first, second, proxy.getPublic());
        assertFalse(closes.isClosedOnFollowingBoot(stream, 1, third));
        closes.publish(owner, proxy.getPrivate());
        assertTrue(closes.isClosed(stream, 1));
        assertFalse(closes.isClosedOnFollowingBoot(stream, 1, third));

        boots.claim(stream, third, Optional.of(second), proxy.getPrivate());
        var interrupted = RouteSuccessorStore.afterInterruptedSuccession(source, first, third, proxy.getPublic());
        assertThrows(IllegalStateException.class, () -> interrupted.publish(owner, proxy.getPrivate()));
        try (var connection = source.getConnection(); var tamper = connection.prepareStatement("""
                UPDATE failguard_proxy_boot_v1 SET signature = ? WHERE stream_id = ? AND boot_generation = 2
                """)) {
            tamper.setBytes(1, servingBoot.signature());
            tamper.setBytes(2, OwnershipStore.id(stream));
            assertEquals(1, tamper.executeUpdate());
            assertThrows(IllegalStateException.class, () -> closes.isClosedOnFollowingBoot(stream, 1, third));
            tamper.setBytes(1, intermediateBoot.signature());
            assertEquals(1, tamper.executeUpdate());
        }
        assertTrue(closes.isClosedOnFollowingBoot(stream, 1, third));
        assertEquals(RouteSuccessorStore.Recovery.ALREADY_CLOSED,
                RouteSuccessorStore.recover(source, owner, third, proxy.getPublic(), proxy.getPrivate()));
        assertTrue(closes.tryAcquireOnFollowingBoot(stream, UUID.randomUUID(), 1, TTL, third).isEmpty());
        expire();
        assertTrue(closes.hasPublished(owner));
        assertFalse(closes.isClosed(stream, 1));
        assertTrue(closes.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        var current = new RouteSuccessorStore(source, second, third, proxy.getPublic());
        assertThrows(IllegalStateException.class, () -> current.publish(owner, proxy.getPrivate()));
        assertTrue(current.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        assertTrue(closes.tryAcquireOnFollowingBoot(stream, UUID.randomUUID(), 1, TTL, second).isEmpty());
        assertTrue(current.tryAcquireOnFollowingBoot(stream, UUID.randomUUID(), 1, TTL, third).isEmpty());
        assertFalse(new RouteReleaseStore(source, third, proxy.getPublic())
                .grantCurrentHead(owner, proxy.getPrivate()));
        var replacement = closes.tryAcquireOnFollowingBoot(stream, UUID.randomUUID(), 1, TTL, third).orElseThrow();
        assertEquals(2, replacement.epoch());
        assertEquals(head.operation(), new CommitStore(source, standby.getPublic()).committedHead(stream)
                .orElseThrow().operation());
    }

    @Test
    void thirdBootCanCloseTheOriginalRouteWhenTheSecondBootDiedBeforePublishing(@TempDir java.nio.file.Path directory)
            throws Exception {
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxy = keys.generateKeyPair();
        var standby = keys.generateKeyPair();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var third = UUID.randomUUID();
        var boots = new ProxyBootStore(source, proxy.getPublic());
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var checkpoint = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        var commits = new CommitStore(source, standby.getPublic());
        boots.claim(stream, first, Optional.empty(), proxy.getPrivate());
        try (var journal = TickJournal.open(directory.resolve("interrupted-boot.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            commits.commit(owner, checkpoint, new StandbyPrepare(journal, standby.getPrivate()).prepare(checkpoint));
        }
        assertTrue(new RouteReleaseStore(source, first, proxy.getPublic()).grantCurrentHead(owner, proxy.getPrivate()));
        var skipped = RouteSuccessorStore.afterInterruptedSuccession(source, first, third, proxy.getPublic());
        boots.claim(stream, second, Optional.of(first), proxy.getPrivate());
        assertThrows(IllegalStateException.class, () -> skipped.publish(owner, proxy.getPrivate()));
        boots.claim(stream, third, Optional.of(second), proxy.getPrivate());
        var unrelated = RouteSuccessorStore.afterInterruptedSuccession(source, second, third, proxy.getPublic());
        assertThrows(IllegalStateException.class, () -> unrelated.publish(owner, proxy.getPrivate()));
        var direct = new RouteSuccessorStore(source, first, third, proxy.getPublic());
        assertThrows(IllegalStateException.class, () -> direct.publish(owner, proxy.getPrivate()));
        assertFalse(skipped.isClosed(stream, 1));
        var uncertain = withLostCommitResponse(source);
        assertThrows(SQLException.class, () ->
                RouteSuccessorStore.recover(uncertain, owner, third, proxy.getPublic(), proxy.getPrivate()));
        assertTrue(skipped.hasPublished(owner));
        assertEquals(RouteSuccessorStore.Recovery.ALREADY_CLOSED,
                RouteSuccessorStore.recover(source, owner, third, proxy.getPublic(), proxy.getPrivate()));
        skipped.publish(owner, proxy.getPrivate());
        assertTrue(skipped.isClosed(stream, 1));
        assertFalse(direct.hasPublished(owner));
        assertFalse(direct.isClosed(stream, 1));
        assertTrue(skipped.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        expire();
        assertTrue(direct.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        assertEquals(2, skipped.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).orElseThrow().epoch());
        assertEquals(checkpoint.operation(), commits.committedHead(stream).orElseThrow().operation());
    }

    @Test
    void readinessRequiresTheExactCommittedHeadAndLiveOwner(@TempDir java.nio.file.Path directory) throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var backendKey = generator.generateKeyPair();
        var proxyKey = generator.generateKeyPair();
        var proxy = UUID.randomUUID();
        var readiness = new RouteReadinessStore(source, proxy, backendKey.getPublic(), proxyKey.getPublic());
        var closures = new RouteClosureStore(source, proxy, proxyKey.getPublic());
        var commits = new CommitStore(source, backendKey.getPublic());
        var primary = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var checkpoint = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});

        try (var journal = TickJournal.open(directory.resolve("readiness.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            var prepares = new StandbyPrepare(journal, backendKey.getPrivate());
            commits.commit(primary, checkpoint, prepares.prepare(checkpoint));
            expire();
            closures.publish(RouteClosureStore.sign(primary, proxy, proxyKey.getPrivate()));
            var owner = closures.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
            assertEquals(java.util.List.of(checkpoint), commits.recover(owner, journal));
            var selected = commits.committedHead(stream).orElseThrow();
            assertTrue(commits.isCurrentHead(owner, selected));
            assertEquals(selected, commits.verifyRecoveryLineage(owner, java.util.List.of(checkpoint)));
            assertFalse(commits.isCurrentHead(primary, selected));
            assertFalse(commits.isCurrentHead(owner, new CommittedHead(stream, selected.operation(), selected.epoch(),
                    selected.tick(), new byte[32])));

            var proof = RouteReadinessStore.sign(owner, proxy, checkpoint, backendKey.getPrivate());
            assertThrows(IllegalStateException.class, () -> readiness.publish(proof));
            assertTrue(readiness.current(stream).isEmpty());
            new ProxyBootStore(source, proxyKey.getPublic()).claim(stream, proxy, Optional.empty(), proxyKey.getPrivate());
            var altered = new TickMutation(stream, checkpoint.operation(), 1, 1, 0, new byte[] {2});
            assertThrows(IllegalStateException.class,
                    () -> commits.verifyRecoveryLineage(owner, java.util.List.of(altered)));
            assertThrows(IllegalStateException.class,
                    () -> readiness.publish(RouteReadinessStore.sign(owner, proxy, altered, backendKey.getPrivate())));
            assertThrows(IllegalArgumentException.class,
                    () -> readiness.publish(RouteReadinessStore.sign(owner, proxy, checkpoint, proxyKey.getPrivate())));
            assertThrows(IllegalArgumentException.class, () -> readiness.publish(
                    RouteReadinessStore.sign(owner, UUID.randomUUID(), checkpoint, backendKey.getPrivate())));
            assertTrue(readiness.current(stream).isEmpty());

            var faulty = new RouteReadinessStore(withLostCommitResponse(source), proxy,
                    backendKey.getPublic(), proxyKey.getPublic());
            assertThrows(SQLException.class, () -> faulty.publish(proof));
            assertTrue(readiness.isCurrent(proof));
            readiness.publish(proof);
            assertTrue(new RouteReadinessStore(source, UUID.randomUUID(), backendKey.getPublic(), proxyKey.getPublic())
                    .current(stream).isEmpty());
            assertTrue(new RouteReadinessStore(source, proxy, proxyKey.getPublic(), proxyKey.getPublic())
                    .current(stream).isEmpty());

            var forged = new OwnershipStore.Fence(stream, UUID.randomUUID(), owner.epoch());
            assertFalse(commits.isCurrentHead(forged, selected));
            assertThrows(IllegalStateException.class,
                    () -> readiness.publish(RouteReadinessStore.sign(forged, proxy, checkpoint, backendKey.getPrivate())));
            journal.adoptEpoch(2);
            var newer = new TickMutation(stream, UUID.randomUUID(), 2, 2, 1, new byte[] {3});
            commits.commit(owner, newer, prepares.prepare(newer));
            assertFalse(commits.isCurrentHead(owner, selected));
            assertTrue(readiness.current(stream).isEmpty());
            assertFalse(readiness.isCurrent(proof));
            assertThrows(IllegalStateException.class, () -> readiness.publish(proof));
            expire();
            closures.publish(RouteClosureStore.sign(owner, proxy, proxyKey.getPrivate()));
            var successor = closures.tryAcquireAfterClose(stream, UUID.randomUUID(), 2, TTL).orElseThrow();
            assertEquals(commits.committedHead(stream).orElseThrow(),
                    commits.verifyRecoveryLineage(successor, java.util.List.of(checkpoint, newer)));
            assertThrows(IllegalStateException.class,
                    () -> commits.verifyRecoveryLineage(successor, java.util.List.of(newer)));
        }
    }

    @Test
    void expiryInvalidatesPublishedReadiness(@TempDir java.nio.file.Path directory) throws Exception {
        var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var proxy = UUID.randomUUID();
        var readiness = new RouteReadinessStore(source, proxy, key.getPublic(), key.getPublic());
        var primary = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var checkpoint = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        try (var journal = TickJournal.open(directory.resolve("expiry.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            new CommitStore(source, key.getPublic()).commit(primary, checkpoint,
                    new StandbyPrepare(journal, key.getPrivate()).prepare(checkpoint));
        }
        expire();
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
        var proof = RouteReadinessStore.sign(owner, proxy, checkpoint, key.getPrivate());
        new ProxyBootStore(source, key.getPublic()).claim(stream, proxy, Optional.empty(), key.getPrivate());
        readiness.publish(proof);
        assertTrue(readiness.isCurrent(proof));
        expire();
        assertTrue(readiness.current(stream).isEmpty());
        assertThrows(IllegalStateException.class, () -> readiness.publish(proof));
    }

    @Test
    void successorBootRequiresFreshReadinessForTheSameRecoveredHead(@TempDir java.nio.file.Path directory)
            throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxyKey = generator.generateKeyPair();
        var backendKey = generator.generateKeyPair();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var third = UUID.randomUUID();
        var boots = new ProxyBootStore(source, proxyKey.getPublic());
        var closes = new RouteClosureStore(source, first, proxyKey.getPublic());
        var commits = new CommitStore(source, backendKey.getPublic());
        var primary = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var checkpoint = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        boots.claim(stream, first, Optional.empty(), proxyKey.getPrivate());

        try (var journal = TickJournal.open(directory.resolve("fresh-readiness.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            commits.commit(primary, checkpoint, new StandbyPrepare(journal, backendKey.getPrivate()).prepare(checkpoint));
            closes.publish(RouteClosureStore.sign(primary, first, proxyKey.getPrivate()));
            expire();
            var owner = closes.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
            assertEquals(java.util.List.of(checkpoint), commits.recover(owner, journal));

            var original = new RouteReadinessStore(source, first, backendKey.getPublic(), proxyKey.getPublic());
            var originalProof = RouteReadinessStore.sign(owner, first, checkpoint, backendKey.getPrivate());
            original.publish(originalProof);
            assertTrue(original.isCurrent(originalProof));

            boots.claim(stream, second, Optional.of(first), proxyKey.getPrivate());
            assertFalse(original.isCurrent(originalProof));
            assertThrows(IllegalStateException.class, () -> original.publish(originalProof));
            var replacement = new RouteReadinessStore(source, second, backendKey.getPublic(), proxyKey.getPublic());
            var replacementProof = RouteReadinessStore.sign(owner, second, checkpoint, backendKey.getPrivate());
            assertTrue(replacement.current(stream).isEmpty());
            replacement.publish(replacementProof);
            assertTrue(replacement.isCurrent(replacementProof));

            boots.claim(stream, third, Optional.of(second), proxyKey.getPrivate());
            assertFalse(replacement.isCurrent(replacementProof));
            assertThrows(IllegalStateException.class, () -> replacement.publish(replacementProof));
            var newest = new RouteReadinessStore(source, third, backendKey.getPublic(), proxyKey.getPublic());
            assertTrue(newest.current(stream).isEmpty());
            var newestProof = RouteReadinessStore.sign(owner, third, checkpoint, backendKey.getPrivate());
            newest.publish(newestProof);
            assertTrue(newest.isCurrent(newestProof));
        }
    }

    @Test
    void releaseRequiresAnExactCommitAndOpenProxyRoute(@TempDir java.nio.file.Path directory) throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxyKey = generator.generateKeyPair();
        var standbyKey = generator.generateKeyPair();
        var proxy = UUID.randomUUID();
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var mutation = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        var permits = new RouteReleaseStore(source, proxy, proxyKey.getPublic());

        try (var journal = TickJournal.open(directory.resolve("release.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            var receipt = new StandbyPrepare(journal, standbyKey.getPrivate()).prepare(mutation);
            assertFalse(permits.grantCurrentHead(owner, proxyKey.getPrivate()));
            assertFalse(permits.allows(owner, mutation));
            new CommitStore(source, standbyKey.getPublic()).commit(owner, mutation, receipt);
        }
        assertFalse(permits.allows(owner, mutation));
        assertFalse(permits.grantCurrentHead(owner, proxyKey.getPrivate()));
        new ProxyBootStore(source, proxyKey.getPublic()).claim(stream, proxy, Optional.empty(), proxyKey.getPrivate());
        assertThrows(IllegalArgumentException.class, () -> permits.grantCurrentHead(owner, standbyKey.getPrivate()));

        var faulty = new RouteReleaseStore(withLostCommitResponse(source), proxy, proxyKey.getPublic());
        assertThrows(SQLException.class, () -> faulty.grantCurrentHead(owner, proxyKey.getPrivate()));
        assertTrue(permits.allows(owner, mutation));
        assertTrue(permits.grantCurrentHead(owner, proxyKey.getPrivate()));
        var changed = new TickMutation(stream, mutation.operation(), 1, 1, 0, new byte[] {2});
        assertFalse(permits.allows(owner, changed));
        assertFalse(new RouteReleaseStore(source, UUID.randomUUID(), proxyKey.getPublic()).allows(owner, mutation));
        assertThrows(IllegalStateException.class,
                () -> new RouteReleaseStore(source, proxy, standbyKey.getPublic()).allows(owner, mutation));

        var closures = new RouteClosureStore(source, proxy, proxyKey.getPublic());
        closures.publish(RouteClosureStore.sign(owner, proxy, proxyKey.getPrivate()));
        assertEquals(owner, store.current(stream).orElseThrow());
        assertFalse(permits.allows(owner, mutation));
        assertFalse(permits.grantCurrentHead(owner, proxyKey.getPrivate()));
        try (var journal = TickJournal.open(directory.resolve("release.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.recordDecision(1, mutation.operation(), TickJournal.State.COMMITTED);
            var later = new TickMutation(stream, UUID.randomUUID(), 1, 2, 1, new byte[] {3});
            var receipt = new StandbyPrepare(journal, standbyKey.getPrivate()).prepare(later);
            assertThrows(IllegalStateException.class,
                    () -> new CommitStore(source, standbyKey.getPublic()).commit(owner, later, receipt));
        }
        expire();
        var replacement = closures.tryAcquireAfterClose(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
        assertFalse(permits.grantCurrentHead(replacement, proxyKey.getPrivate()));
        assertFalse(permits.allows(replacement, mutation));
    }

    @Test
    void serialReleaseRequiresTheExactPreviousGrantAndReturnsTheNewHead(@TempDir java.nio.file.Path directory)
            throws Exception {
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519");
        var proxyKey = keys.generateKeyPair();
        var standbyKey = keys.generateKeyPair();
        var proxy = UUID.randomUUID();
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var permits = new RouteReleaseStore(source, proxy, proxyKey.getPublic());
        var commits = new CommitStore(source, standbyKey.getPublic());
        var first = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        var second = new TickMutation(stream, UUID.randomUUID(), 1, 2, 1, new byte[] {2});
        new ProxyBootStore(source, proxyKey.getPublic()).claim(stream, proxy, Optional.empty(), proxyKey.getPrivate());
        try (var journal = TickJournal.open(directory.resolve("serial-release.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            var prepares = new StandbyPrepare(journal, standbyKey.getPrivate());
            commits.commit(owner, first, prepares.prepare(first));
            var grant = permits.grantCurrentHead(owner, proxyKey.getPrivate(), Optional.empty()).orElseThrow();
            assertTrue(grant.matches(first));
            assertTrue(permits.grantCurrentHead(owner, proxyKey.getPrivate(), Optional.of(grant)).isEmpty());
            journal.recordDecision(1, first.operation(), TickJournal.State.COMMITTED);
            commits.commit(owner, second, prepares.prepare(second));
            var altered = new CommittedHead(stream, grant.operation(), grant.epoch(), grant.tick(), new byte[32]);
            assertTrue(permits.grantCurrentHead(owner, proxyKey.getPrivate(), Optional.of(altered)).isEmpty());
            assertFalse(permits.allows(owner, second));
            var next = permits.grantCurrentHead(owner, proxyKey.getPrivate(), Optional.of(grant)).orElseThrow();
            assertTrue(next.matches(second));
            assertTrue(permits.allows(owner, second));
            assertFalse(permits.allows(owner, first));
            assertTrue(permits.grantCurrentHead(owner, proxyKey.getPrivate(), Optional.of(next)).isEmpty());
        }
    }

    private static String requiredFixtureEnv(String key) {
        return Objects.requireNonNull(System.getenv(key), key + " must be present");
    }

    @Test
    void concurrentCandidatesProduceOneWriterAndExpiredOwnerIsFenced() throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> contend(ready, start));
            var second = executor.submit(() -> contend(ready, start));
            boolean bothReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(bothReady);
            var firstResult = first.get(10, TimeUnit.SECONDS);
            var secondResult = second.get(10, TimeUnit.SECONDS);
            assertNotEquals(firstResult.isPresent(), secondResult.isPresent());
            var firstOwner = firstResult.orElseGet(secondResult::orElseThrow);
            assertEquals(1L, firstOwner.epoch());
            assertEquals(firstOwner, store.current(stream).orElseThrow());
            assertFalse(store.renew(new OwnershipStore.Fence(stream, UUID.randomUUID(), 1), TTL));
            assertTrue(store.renew(firstOwner, TTL));
            expire();
            assertTrue(store.current(stream).isEmpty());
            assertFalse(store.renew(firstOwner, TTL));
            var nextOwner = store.tryAcquire(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
            assertEquals(2L, nextOwner.epoch());
            assertFalse(store.renew(firstOwner, TTL));
            assertTrue(store.tryAcquire(stream, UUID.randomUUID(), 1, TTL).isEmpty());
        }
    }

    @Test
    void lostCommitResponseIsResolvedBySessionAndEpochReadback() throws Exception {
        var session = UUID.randomUUID();
        var faulty = new OwnershipStore(withLostCommitResponse(source));
        assertThrows(SQLException.class, () -> faulty.tryAcquire(stream, session, 0, TTL));
        assertEquals(new OwnershipStore.Fence(stream, session, 1), store.current(stream).orElseThrow());
        assertTrue(store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).isEmpty());
    }

    @Test
    void preparedReceiptAndAuthoritativeReadbackResolveLostCommit(@TempDir java.nio.file.Path directory)
            throws Exception {
        var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var mutation = new TickMutation(stream, UUID.randomUUID(), 1, 7, 0, new byte[] {7, 3});
        var altered = new TickMutation(stream, mutation.operation(), 1, 7, 0, new byte[] {8, 2});
        var path = directory.resolve("standby.wal");
        var commits = new CommitStore(source, key.getPublic());
        try (var journal = TickJournal.open(path, stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            var receipt = TlsPrepareFixture.send(directory, new StandbyPrepare(journal, key.getPrivate()),
                    mutation, key.getPublic());
            assertEquals(CommitStore.Outcome.ABSENT, commits.decide(mutation));
            assertTrue(commits.committedHead(stream).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> commits.commit(owner, altered, receipt));
            var faulty = new CommitStore(withLostCommitResponse(source), key.getPublic());
            assertThrows(SQLException.class, () -> faulty.commit(owner, mutation, receipt));
        }
        try (var recovered = TickJournal.open(path, stream, TickJournal.DEFAULT_LIMIT)) {
            assertEquals(CommitStore.Outcome.COMMITTED, commits.decide(mutation));
            assertEquals(CommitStore.Outcome.CONFLICT, commits.decide(altered));
            assertEquals(7, commits.head(stream));
            var head = commits.committedHead(stream).orElseThrow();
            assertEquals(stream, head.stream());
            assertEquals(owner.epoch(), head.epoch());
            assertTrue(head.matches(mutation));
            assertFalse(head.matches(altered));
            byte[] copy = head.digest();
            copy[0] ^= 1;
            assertArrayEquals(DurabilityReceipt.digestOf(mutation), head.digest());
            assertEquals(head, commits.committedHead(stream).orElseThrow());
            var proof = new StandbyPrepare(recovered, key.getPrivate()).prepare(mutation);
            commits.commit(owner, mutation, proof);
            assertThrows(IllegalStateException.class, () -> commits.recover(owner, recovered));
            expire();
            var nextOwner = store.tryAcquire(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
            assertEquals(2, nextOwner.epoch());
            assertThrows(IllegalStateException.class, () -> commits.commit(owner, mutation, proof));
            assertEquals(java.util.List.of(mutation), commits.recover(nextOwner, recovered));
            assertEquals(java.util.List.of(mutation), commits.recover(nextOwner, recovered));
            try (var missing = TickJournal.open(directory.resolve("missing.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
                assertThrows(IllegalStateException.class, () -> commits.recover(nextOwner, missing));
            }
            try (var divergent = TickJournal.open(directory.resolve("divergent.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
                divergent.adoptEpoch(1);
                divergent.prepare(altered);
                divergent.recordDecision(1, altered.operation(), TickJournal.State.COMMITTED);
                assertThrows(IllegalStateException.class, () -> commits.recover(nextOwner, divergent));
            }
        }
    }

    @Test
    void replacementFencesAndAbortsAnUncommittedPrepare(@TempDir java.nio.file.Path directory)
            throws Exception {
        var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var owner = store.tryAcquire(stream, UUID.randomUUID(), 0, TTL).orElseThrow();
        var mutation = new TickMutation(stream, UUID.randomUUID(), 1, 7, 0, new byte[] {7, 3});
        var commits = new CommitStore(source, key.getPublic());
        try (var journal = TickJournal.open(directory.resolve("uncommitted.wal"), stream, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            var receipt = new StandbyPrepare(journal, key.getPrivate()).prepare(mutation);
            expire();
            var replacement = store.tryAcquire(stream, UUID.randomUUID(), 1, TTL).orElseThrow();
            assertEquals(java.util.List.of(), commits.recover(replacement, journal));
            assertEquals(TickJournal.State.ABORTED, journal.state(mutation.operation()));
            assertThrows(IllegalStateException.class, () -> commits.commit(owner, mutation, receipt));
        }
    }

    private java.util.Optional<OwnershipStore.Fence> contend(CountDownLatch ready, CountDownLatch start)
            throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Race start timed out");
        }
        return store.tryAcquire(stream, UUID.randomUUID(), 0, TTL);
    }

    private void expire() throws SQLException {
        try (var conn = source.getConnection();
                var update = conn.prepareStatement("""
                        UPDATE failguard_ownership_v1 SET lease_until = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND
                        WHERE stream_id = ?
                        """)) {
            update.setBytes(1, streamBytes());
            assertEquals(1, update.executeUpdate());
        }
    }

    private byte[] streamBytes() {
        return ByteBuffer.allocate(16).putLong(stream.getMostSignificantBits())
                .putLong(stream.getLeastSignificantBits()).array();
    }

    private static DataSource withLostCommitResponse(DataSource real) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> {
                    Object result = invoke(method, real, args);
                    if (result instanceof Connection actual) {
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                                (wrapped, operation, parameters) -> {
                                    Object outcome = invoke(operation, actual, parameters);
                                    if (operation.getName().equals("commit")) {
                                        throw new SQLException("Simulated lost COMMIT response");
                                    }
                                    return outcome;
                                });
                    }
                    return result;
                });
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }
}
