package com.maticcm.failguard.database;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.sql.DataSource;
import org.mariadb.jdbc.MariaDbDataSource;

/** Persistent, explicit opt-in settings for the isolated single-chest alpha. */
public final class AlphaSettings {
    public static final String FILE = "alpha.properties";
    private static final String[] SCHEMA = {
        "V001__ownership.sql", "V002__committed_ticks.sql", "V003__route_closures.sql",
        "V004__route_readiness.sql", "V005__release_permits.sql", "V006__simulation_health.sql",
        "V007__proxy_boot.sql", "V008__proxy_successor_closures.sql"
    };

    public record Identity(PrivateKey privateKey, PublicKey publicKey) {}
    public record Peer(SSLContext tls, Certificate expectedCertificate, InetSocketAddress endpoint) {}
    public record Chest(String world, int x, int y, int z) {}

    private final Path directory;
    private final Properties config;
    private final UUID stream;
    private final UUID player;
    private final String role;

    private AlphaSettings(Path directory, Properties config) throws IOException {
        this.directory = directory;
        this.config = config;
        if (!"experimental-single-chest".equals(required("mode"))) {
            throw new IOException("Unknown experimental alpha mode");
        }
        role = required("role");
        if (!role.equals("proxy") && !role.equals("primary") && !role.equals("standby")) {
            throw new IOException("Unknown alpha role");
        }
        try {
            stream = UUID.fromString(required("stream"));
            player = UUID.fromString(required("player"));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid alpha stream or player identifier");
        }
    }

    public static Optional<AlphaSettings> load(Path directory) throws IOException {
        if (Files.notExists(directory.resolve(FILE), LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        var root = directory.toRealPath();
        var properties = new Properties();
        properties.load(new java.io.InputStreamReader(
                new ByteArrayInputStream(read(root.resolve(FILE), 8192)), StandardCharsets.UTF_8));
        return Optional.of(new AlphaSettings(root, properties));
    }

    public UUID stream() { return stream; }
    public UUID player() { return player; }
    public String role() { return role; }
    public Path directory() { return directory; }

    public boolean hasGameplay() {
        return config.containsKey("chest.world") || config.containsKey("chest.x")
                || config.containsKey("chest.y") || config.containsKey("chest.z");
    }

    public Chest chest() throws IOException {
        try {
            return new Chest(required("chest.world"), Integer.parseInt(required("chest.x")),
                    Integer.parseInt(required("chest.y")), Integer.parseInt(required("chest.z")));
        } catch (NumberFormatException malformed) {
            throw new IOException("Invalid alpha chest position", malformed);
        }
    }

    public PublicKey replicaSignatures() throws Exception {
        return certificate("replica-signing.pem").getPublicKey();
    }

    public boolean hasReplicationEndpoint() {
        return config.containsKey("replication.host") || config.containsKey("replication.port");
    }

    public Peer peer() throws Exception {
        String host = required("replication.host");
        String port = required("replication.port");
        if (!host.matches("[A-Za-z0-9][A-Za-z0-9.-]*") || !port.matches("[0-9]{1,5}")
                || Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535) {
            throw new IOException("Invalid alpha prepare endpoint");
        }
        var local = KeyStore.getInstance("PKCS12");
        var trust = KeyStore.getInstance("PKCS12");
        char[] password = secret("peer-tls.password").toCharArray();
        try {
            local.load(new ByteArrayInputStream(read(directory.resolve("peer-tls.p12"), 64 * 1024)), password);
            trust.load(null, null);
            var peer = certificate("peer-tls.pem");
            trust.setCertificateEntry("peer", peer);
            var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(local, password);
            var peers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            peers.init(trust);
            var context = SSLContext.getInstance("TLSv1.3");
            context.init(keys.getKeyManagers(), peers.getTrustManagers(), null);
            return new Peer(context, peer, new InetSocketAddress(host, Integer.parseInt(port)));
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    public PublicKey proxySignatures() throws Exception {
        return certificate("proxy-signing.pem").getPublicKey();
    }

    private Certificate certificate(String filename) throws Exception {
        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(read(directory.resolve(filename), 64 * 1024)));
    }

    public String required(String key) throws IOException {
        String value = config.getProperty(key, "").strip();
        if (value.isEmpty() || value.length() > 255) {
            throw new IOException("Missing or invalid alpha setting " + key);
        }
        return value;
    }

    public DataSource openDatabase() throws IOException, SQLException {
        String host = required("database.host");
        String schema = required("database.schema");
        String port = required("database.port");
        if (!host.matches("[A-Za-z0-9][A-Za-z0-9.-]*") || !schema.matches("[A-Za-z0-9_]{1,64}")
                || !port.matches("[0-9]{1,5}") || Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535) {
            throw new IOException("Invalid alpha database endpoint");
        }
        var certificate = directory.resolve("database.pem");
        read(certificate, 64 * 1024);
        String certificatePath = certificate.toString();
        if (certificatePath.chars().anyMatch(c -> c == '?' || c == '&' || c == '%' || c == '#' || c == '=' || c < 32)) {
            throw new IOException("Unsupported character in alpha database certificate path");
        }
        var database = new MariaDbDataSource("jdbc:mariadb://" + host + ":" + port + "/" + schema
                + "?sslMode=verify-full&fallbackToSystemTrustStore=false&serverSslCert=" + certificatePath
                + "&connectTimeout=3000&socketTimeout=5000");
        database.setUser(required("database.user"));
        database.setPassword(secret("database.password"));
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            for (String migration : SCHEMA) {
                try (var input = AlphaSettings.class.getResourceAsStream("/db/" + migration)) {
                    if (input == null) {
                        throw new IOException("Missing alpha database migration");
                    }
                    statement.execute(new String(input.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO failguard_ownership_v1 (stream_id) VALUES (?)
                    ON DUPLICATE KEY UPDATE stream_id = stream_id
                    """)) {
                insert.setBytes(1, OwnershipStore.id(stream));
                insert.executeUpdate();
            }
        }
        return database;
    }

    public Identity signingIdentity() throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        char[] password = secret("signing.password").toCharArray();
        try {
            store.load(new ByteArrayInputStream(read(directory.resolve("signing.p12"), 64 * 1024)), password);
            if (!(store.getKey("local", password) instanceof PrivateKey key) || store.getCertificate("local") == null) {
                throw new IOException("Missing alpha signing identity");
            }
            return new Identity(key, store.getCertificate("local").getPublicKey());
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private String secret(String filename) throws IOException {
        String value = new String(read(directory.resolve(filename), 4096), StandardCharsets.UTF_8)
                .replaceFirst("\\r?\\n\\z", "");
        if (value.isEmpty() || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new IOException("Missing or invalid alpha credential file");
        }
        return value;
    }

    private static byte[] read(Path file, int maximum) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing alpha input " + file.getFileName());
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(maximum + 1);
            if (data.length > maximum) {
                throw new IOException("Alpha input exceeds its size limit");
            }
            return data;
        }
    }
}
