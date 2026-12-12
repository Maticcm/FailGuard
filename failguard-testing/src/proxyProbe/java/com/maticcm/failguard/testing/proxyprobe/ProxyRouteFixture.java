package com.maticcm.failguard.testing.proxyprobe;

import com.google.inject.Inject;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.velocity.FailGuardVelocity;
import com.maticcm.failguard.velocity.VelocityBootCustody;
import com.maticcm.failguard.velocity.VelocityProtectedAdmission;
import com.maticcm.failguard.velocity.VelocityReleaseService;
import com.maticcm.failguard.velocity.VelocityRouteClosure;
import com.maticcm.failguard.velocity.VelocityStandbyAdmission;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import io.netty.channel.Channel;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import net.kyori.adventure.text.Component;
import org.mariadb.jdbc.MariaDbDataSource;
import org.slf4j.Logger;

/** Loopback-only test harness for one player, one route and a forced reconnect. */
@Plugin(id = "failguard-proxy-probe", name = "FailGuard Proxy Probe", version = "0.1.0-SNAPSHOT",
        dependencies = @Dependency(id = "failguard"))
public final class ProxyRouteFixture {
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path directory = Path.of(System.getProperty("failguard.fixture.directory"));
    private final UUID stream = UUID.fromString(System.getProperty("failguard.fixture.stream"));
    private final UUID proxySession = UUID.fromString(System.getProperty("failguard.fixture.proxySession"));
    private final String boundary = System.getProperty("failguard.fixture.boundary");
    private final boolean watchHealth = "proxy-stall".equals(boundary) || "proxy-process-stall".equals(boundary);
    private final boolean watchLink = "proxy-link-partition".equals(boundary);
    private final boolean watchAuthority = "proxy-database-outage".equals(boundary)
            || "shared-database-outage".equals(boundary) || "proxy-ambiguous-database".equals(boundary)
            || "proxy-rollback-database".equals(boundary);
    private final boolean preownershipRestart = "proxy-preownership-restart".equals(boundary);
    private final boolean preclosureRestart = "proxy-preclosure-restart".equals(boundary);
    private final boolean unreleasedRestart = "proxy-unreleased-restart".equals(boundary);
    private final boolean activeRestart = "proxy-active-restart".equals(boundary)
            || "proxy-prefix-restart".equals(boundary) || preownershipRestart || preclosureRestart || unreleasedRestart;
    private volatile VelocityProtectedAdmission admission;
    private VelocityRouteClosure closure;
    private VelocityStandbyAdmission standby;
    private VelocityReleaseService release;
    private volatile VelocityBootCustody custody;
    private boolean pollPaused;
    private final AtomicBoolean polling = new AtomicBoolean();
    private volatile boolean failed;

    @Inject
    public ProxyRouteFixture(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
    }

    @Subscribe
    public void initialize(ProxyInitializeEvent event) {
        try {
            var database = new MariaDbDataSource(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_URL")));
            database.setUser(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_USER")));
            database.setPassword(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_PASSWORD")));
            var credentials = KeyStore.getInstance("PKCS12");
            char[] password = "fixture-only".toCharArray();
            try (var input = Files.newInputStream(directory.resolve("proxy.p12"))) {
                credentials.load(input, password);
            }
            var closureKey = (PrivateKey) credentials.getKey("local", password);
            var proxyKey = credentials.getCertificate("local").getPublicKey();
            var installed = (FailGuardVelocity) proxy.getPluginManager().getPlugin("failguard").orElseThrow()
                    .getInstance().orElseThrow();
            custody = installed.claimProtectedBoot(database, directory, stream, proxySession, proxyKey, closureKey)
                    .orElse(null);
            if (custody == null) {
                logger.info("M6_PROXY_CUSTODY_BUSY");
                return;
            }
            if (custody.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                throw new IllegalStateException("Boot custody was not loaded from the Velocity plugin");
            }
            var boot = custody.proof();
            logger.info("M6_PROXY_BOOT_CLAIMED generation={}", boot.generation());
            var closureDatabase = activeRestart && boot.generation() > 1
                    ? interruptWrite(database, "failguard_proxy_successor_closure_v1",
                            directory.resolve("restore-successor-write"), "M6_FIXTURE_SUCCESSOR_WRITE_INTERRUPTED")
                    : database;
            closure = installed.protectedRouteClosure(closureDatabase, custody, proxyKey, closureKey);
            var releaseDatabase = unreleasedRestart && boot.generation() == 1
                    ? interruptWrite(database, "failguard_release_permit_v1", null, "M6_FIXTURE_RELEASE_WRITE_INTERRUPTED")
                    : database;
            release = installed.protectedReleaseService(releaseDatabase, closure, proxyKey, closureKey);
            if (closure.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                throw new IllegalStateException("Route closure was not loaded from the Velocity plugin");
            }
            if (release.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                throw new IllegalStateException("Release authority was not loaded from the Velocity plugin");
            }
            var standbyTrust = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(directory.resolve("standby-cert.p12"))) {
                standbyTrust.load(input, password);
            }
            standby = installed.protectedStandbyAdmission(database, custody, closure, proxy.getServer("standby").orElseThrow(),
                    standbyTrust.getCertificate("peer").getPublicKey(), proxyKey);
            if (standby.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                throw new IllegalStateException("Standby admission was not loaded from the Velocity plugin");
            }
            var recordedOwner = new OwnershipStore(database).recordedOwner(stream);
            admission = installed.installProtectedAdmission(database, custody, closure, standby,
                    proxy.getServer("primary").orElseThrow(), UUID.fromString("c71e422e-8688-3b05-a59b-6ca59170a5e9"),
                    watchLink, watchHealth, watchAuthority);
            if (activeRestart && boot.generation() == 2 && recordedOwner.filter(owner -> owner.epoch() == 1).isPresent()) {
                logger.info("M6_PROXY_BOOT_SUCCESSOR");
            } else if (preclosureRestart && boot.generation() == 3) {
                logger.info("M6_PROXY_BOOT_AWAITS_ORIGINAL_CLOSURE");
            } else if (preownershipRestart && boot.generation() == 3) {
                logger.info("M6_PROXY_BOOT_AWAITS_INHERITED_CLOSURE");
            } else if (boot.generation() > 1 && recordedOwner.filter(owner -> owner.epoch() == 2).isPresent()) {
                logger.info("M6_PROXY_BOOT_SUCCESSOR generation={}", boot.generation());
            } else if (boot.generation() > 1) {
                logger.info("M6_PROXY_RESTART_FENCED");
            }
            proxy.getScheduler().buildTask(this, this::poll).repeat(Duration.ofMillis(200)).schedule();
        } catch (VelocityBootCustody.ReusedSession rejected) {
            logger.info("M6_PROXY_BOOT_REUSED");
        } catch (FailGuardVelocity.UnsupportedRuntime rejected) {
            logger.warn("M6_PROXY_RUNTIME_REJECTED {}", rejected.getMessage());
        } catch (Exception failure) {
            logger.error("M6_FIXTURE_FAILED could not initialize proxy closure identity", failure);
        }
    }

    @Subscribe
    public void shutdown(ProxyShutdownEvent event) {
        if (custody == null) {
            return;
        }
        failed = true;
        Channel frontend = admission == null ? null : admission.stopAdmission();
        try {
            if (release != null) {
                release.close();
            }
            if (standby != null) {
                standby.close();
            }
            if (closure != null) {
                closure.close();
            }
            custody.closeAfterFrontend(frontend);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            logger.warn("Could not close the proxy custody channel", failure);
        }
    }

    @Subscribe
    public void denyUnconfiguredRoute(ServerPreConnectEvent event) {
        if (admission == null) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            logger.info("M6_PROXY_READINESS_DENIED");
            event.getPlayer().disconnect(Component.text("Recovered checkpoint is not ready"));
        }
    }

    private void poll() {
        if (!polling.compareAndSet(false, true)) {
            return;
        }
        try {
            if (failed) {
                return;
            }
            if (Files.exists(directory.resolve("pause-proxy-poll"))) {
                if (!pollPaused) {
                    pollPaused = true;
                    logger.info("M6_FIXTURE_PROXY_POLL_PAUSED");
                }
                return;
            }
            if (!custody.isValid()) {
                failClosed(new SQLException("Protected proxy lost local boot custody"));
                return;
            }
            if (closure.publication() == VelocityRouteClosure.Publication.FAILED) {
                throw new SQLException("Protected route closure failed");
            }
            if (Files.exists(directory.resolve("revoke-proxy-route"))) {
                admission.withdrawPrimary();
            }
        } catch (SQLException failure) {
            failClosed(failure);
        } finally {
            polling.set(false);
        }
    }

    private DataSource interruptWrite(DataSource delegate, String table, Path restored, String marker) {
        var reported = new AtomicBoolean();
        String insert = "INSERT INTO " + table;
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> {
                    var result = invoke(delegate, method, args);
                    if (!(result instanceof Connection connection)) {
                        return result;
                    }
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class },
                            (wrapper, call, parameters) -> {
                                if ("prepareStatement".equals(call.getName()) && parameters[0] instanceof String sql
                                        && sql.stripLeading().startsWith(insert)
                                        && (restored == null || !Files.exists(restored))) {
                                    if (reported.compareAndSet(false, true)) {
                                        logger.info(marker);
                                    }
                                    throw new SQLTransientConnectionException("Interrupted fixture authority write", "08006");
                                }
                                return invoke(connection, call, parameters);
                            });
                });
    }

    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private void failClosed(SQLException failure) {
        failed = true;
        Channel frontend = admission.stopAdmission();
        if (frontend != null) {
            frontend.close();
        }
        logger.error("M6_FIXTURE_FAILED coordinating the signed route", failure);
    }
}
