package com.maticcm.failguard.paper;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.sync.ReplicaReadiness.Attempt;
import com.maticcm.failguard.storage.sync.ReplicaReadiness.Instance;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PaperReplicaLineageTransferTest {
    private static final UUID STREAM = new UUID(2, 1);
    private static final Fence FENCE = new Fence(STREAM, new UUID(2, 2), 3);
    private static final Instance REPLICA = new Instance(new UUID(2, 3), new UUID(2, 4));
    private static final TickMutation FIRST = new TickMutation(STREAM, new UUID(3, 1), 1, 3, 0, new byte[]{1, 4});
    private static final TickMutation LAST = new TickMutation(STREAM, new UUID(3, 2), 2, 8, 3, new byte[]{2, 6});
    private static final CommittedHead HEAD = new CommittedHead(STREAM, LAST.operation(), LAST.epoch(), LAST.tick(),
            DurabilityReceipt.digestOf(LAST));
    private static final PaperReplicaLineageTransfer.Target TARGET = new PaperReplicaLineageTransfer.Target(
            FENCE, HEAD, "ab".repeat(32), new UUID(4, 1), "minecraft:overworld", "paper-26.3-273", REPLICA);
    private static final UUID ATTEMPT = new UUID(4, 2);
    private static final String PASSWORD = "fixture-only";

    @TempDir Path temp;

    @Test
    void configuredMutualTlsTransfersTheExactLineageAndRefusesAnAttemptThatBecomesStale() throws Exception {
        var activeKeys = identity("active");
        var replicaKeys = identity("replica");
        var activeTls = context(activeKeys, replicaKeys, "replica");
        var replicaTls = context(replicaKeys, activeKeys, "active");
        var activeCertificate = activeKeys.getCertificate("active");
        var replicaCertificate = replicaKeys.getCertificate("replica");
        var export = PaperReplicaLineageTransfer.exactExport(TARGET, ATTEMPT, List.of(FIRST, LAST));
        int port = Integer.parseInt(System.getenv().getOrDefault("FAILGUARD_TEST_REPLICA_TLS_PORT", "0"));
        try (var listener = (SSLServerSocket) activeTls.getServerSocketFactory()
                .createServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
             var worker = Executors.newSingleThreadExecutor()) {
            listener.setNeedClientAuth(true);
            listener.setSoTimeout(5000);
            var verified = new AtomicInteger();
            var valid = worker.submit(() -> {
                serve(listener, authority(export, replicaCertificate, verified, Integer.MAX_VALUE));
                return null;
            });
            try (var socket = client(replicaTls, listener.getLocalPort())) {
                var download = PaperReplicaLineageTransfer.fetch(socket, activeCertificate, TARGET);
                assertEquals(export.attempt(), download.attempt());
                for (int i = 0; i < 2; i++) {
                    try (var member = download.open(download.attempt().selection().expected().get(i))) {
                        assertArrayEquals(MutationCodec.encode(i == 0 ? FIRST : LAST), member.readAllBytes());
                    }
                }
            }
            valid.get(10, TimeUnit.SECONDS);
            assertEquals(4, verified.get());

            var stale = worker.submit(() -> {
                serve(listener, authority(export, replicaCertificate, new AtomicInteger(), 4));
                return null;
            });
            try (var socket = client(replicaTls, listener.getLocalPort())) {
                // Both members arrive, but no complete input escapes without the final current-attempt check.
                assertThrows(IOException.class, () -> PaperReplicaLineageTransfer.fetch(socket, activeCertificate, TARGET));
            }
            var failed = assertThrows(ExecutionException.class, () -> stale.get(10, TimeUnit.SECONDS));
            assertEquals("Stale selected attempt", failed.getCause().getMessage());

            var wrongKey = worker.submit(() -> {
                serve(listener, authority(export, replicaCertificate, new AtomicInteger(), Integer.MAX_VALUE));
                return null;
            });
            try (var socket = client(replicaTls, listener.getLocalPort())) {
                assertThrows(GeneralSecurityException.class,
                        () -> PaperReplicaLineageTransfer.fetch(socket, replicaCertificate, TARGET));
            }
            assertInstanceOf(IOException.class,
                    assertThrows(ExecutionException.class, () -> wrongKey.get(10, TimeUnit.SECONDS)).getCause());

            var wrongDeployment = new PaperReplicaLineageTransfer.Target(FENCE, HEAD, "ac".repeat(32), TARGET.world(),
                    TARGET.dimension(), TARGET.adapter(), REPLICA);
            var differentScope = worker.submit(() -> {
                serve(listener, authority(export, replicaCertificate, new AtomicInteger(), Integer.MAX_VALUE));
                return null;
            });
            try (var socket = client(replicaTls, listener.getLocalPort())) {
                var invalid = assertThrows(IOException.class, () ->
                        PaperReplicaLineageTransfer.fetch(socket, activeCertificate, wrongDeployment));
                assertTrue(invalid.getMessage().contains("authority and deployment"));
            }
            assertInstanceOf(IOException.class,
                    assertThrows(ExecutionException.class, () -> differentScope.get(10, TimeUnit.SECONDS)).getCause());
        }
    }

    @Test
    void exportRejectsIncompleteHistoryEvenWhenTheLastDigestIsExact() {
        assertThrows(IOException.class, () -> PaperReplicaLineageTransfer.exactExport(TARGET, ATTEMPT, List.of(LAST)));
        assertThrows(IOException.class,
                () -> PaperReplicaLineageTransfer.exactExport(TARGET, ATTEMPT, List.of(FIRST, FIRST, LAST)));
    }

    private static PaperReplicaLineageTransfer.Authority authority(PaperReplicaLineageTransfer.Export export,
            Certificate replicaCertificate, AtomicInteger checks, int staleAt) {
        return new PaperReplicaLineageTransfer.Authority() {
            @Override
            public PaperReplicaLineageTransfer.Export select(SSLSession peer, Instance instance)
                    throws GeneralSecurityException, IOException {
                if (!replicaCertificate.equals(peer.getPeerCertificates()[0]) || !REPLICA.equals(instance)) {
                    throw new GeneralSecurityException("Unexpected replica identity");
                }
                return export;
            }

            @Override
            public void verifyCurrent(SSLSession peer, Attempt attempt) throws IOException {
                assertEquals(export.attempt(), attempt);
                if (checks.incrementAndGet() == staleAt) {
                    throw new IOException("Stale selected attempt");
                }
            }
        };
    }

    private static void serve(SSLServerSocket listener, PaperReplicaLineageTransfer.Authority authority) throws Exception {
        try (var socket = (SSLSocket) listener.accept()) {
            PaperReplicaLineageTransfer.serve(socket, authority);
        }
    }

    private static SSLSocket client(SSLContext tls, int port) throws IOException {
        var socket = (SSLSocket) tls.getSocketFactory().createSocket("127.0.0.1", port);
        var parameters = socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(parameters);
        return socket;
    }

    private KeyStore identity(String name) throws Exception {
        Path store = temp.resolve(name + ".p12");
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-noprompt", "-alias", name,
                "-keyalg", "EC", "-dname", "CN=" + name, "-ext", "SAN=ip:127.0.0.1", "-validity", "1",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", PASSWORD)
                .redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
        }
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, PASSWORD.toCharArray());
            return keys;
        }
    }

    private static SSLContext context(KeyStore identity, KeyStore peer, String peerName) throws Exception {
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(identity, PASSWORD.toCharArray());
        var anchors = KeyStore.getInstance("PKCS12");
        anchors.load(null, null);
        anchors.setCertificateEntry(peerName, peer.getCertificate(peerName));
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(anchors);
        var tls = SSLContext.getInstance("TLSv1.3");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return tls;
    }
}
