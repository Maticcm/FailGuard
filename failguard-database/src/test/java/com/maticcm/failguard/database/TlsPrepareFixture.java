package com.maticcm.failguard.database;

import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.PrepareProtocol;
import com.maticcm.failguard.storage.StandbyPrepare;
import com.maticcm.failguard.storage.TickMutation;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PublicKey;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Separate, mutually authenticated socket endpoints with fixture-only identities. */
final class TlsPrepareFixture {
    private static final String PASSWORD = "fixture-only";

    private TlsPrepareFixture() {
    }

    static DurabilityReceipt send(Path temp, StandbyPrepare target, TickMutation mutation, PublicKey proofKey)
            throws Exception {
        KeyStore primary = createIdentity(temp, "primary");
        KeyStore standby = createIdentity(temp, "standby");
        SSLContext primaryTls = context(primary, "standby", standby);
        SSLContext standbyTls = context(standby, "primary", primary);
        try (var listener = (SSLServerSocket) standbyTls.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                var executor = Executors.newSingleThreadExecutor()) {
            listener.setNeedClientAuth(true);
            listener.setSoTimeout(5000);
            var service = executor.submit(() -> {
                // A TLS connection that closes before sending a complete header is not a prepare.
                org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () -> {
                    try (var socket = (SSLSocket) listener.accept()) {
                        PrepareProtocol.serve(socket, target);
                    }
                });
                try (var socket = (SSLSocket) listener.accept()) {
                    PrepareProtocol.serve(socket, target);
                }
                return null;
            });
            try (var incomplete = primarySocket(primaryTls, listener.getLocalPort())) {
                incomplete.startHandshake();
                incomplete.getOutputStream().write(0x46);
                incomplete.getOutputStream().flush();
            }
            try (var client = primarySocket(primaryTls, listener.getLocalPort())) {
                var receipt = PrepareProtocol.send(client, mutation, proofKey);
                service.get(10, TimeUnit.SECONDS);
                return receipt;
            }
        }
    }

    private static SSLSocket primarySocket(SSLContext context, int port) throws Exception {
        var client = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port);
        var parameters = client.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        client.setSSLParameters(parameters);
        client.setSoTimeout(5000);
        return client;
    }

    private static KeyStore createIdentity(Path directory, String name) throws Exception {
        Path path = directory.resolve(name + ".p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-noprompt", "-alias", name,
                "-keyalg", "EC", "-dname", "CN=" + name, "-ext", "SAN=ip:127.0.0.1", "-validity", "1",
                "-storetype", "PKCS12", "-keystore", path.toString(), "-storepass", PASSWORD)
                .redirectErrorStream(true).start();
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Fixture keytool timed out");
            }
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        try (var input = Files.newInputStream(path)) {
            var keys = KeyStore.getInstance("PKCS12");
            keys.load(input, PASSWORD.toCharArray());
            return keys;
        }
    }

    private static SSLContext context(KeyStore identity, String peerName, KeyStore peer) throws Exception {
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
