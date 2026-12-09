package com.maticcm.failguard.database;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.mariadb.jdbc.MariaDbDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
            try (var provision = conn.prepareStatement("INSERT INTO failguard_ownership_v1 (stream_id) VALUES (?)")) {
                provision.setBytes(1, streamBytes());
                assertEquals(1, provision.executeUpdate());
            }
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
