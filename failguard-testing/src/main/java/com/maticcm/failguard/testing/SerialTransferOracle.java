package com.maticcm.failguard.testing;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Durable-state oracle for the two-transfer, single-boot, read-only recovery fixture. */
public final class SerialTransferOracle {
    private static final String EVIDENCE = """
            SELECT c.tick, c.parent_tick, c.ownership_epoch, HEX(c.operation_id), HEX(c.digest),
                   o.ownership_epoch, HEX(o.owner_session), HEX(b.proxy_session), b.boot_generation,
                   HEX(cl.owner_session), HEX(cl.proxy_session),
                   (SELECT COUNT(*) FROM failguard_release_permit_v1 p
                    WHERE p.stream_id = c.stream_id AND p.operation_id = c.operation_id) AS permits,
                   EXISTS (SELECT 1 FROM failguard_release_permit_v1 p
                           WHERE p.stream_id = c.stream_id AND p.operation_id = c.operation_id
                             AND p.proxy_session = b.proxy_session) AS boot_permit,
                   (SELECT COUNT(*) FROM failguard_route_readiness_v1 r
                    WHERE r.stream_id = c.stream_id AND r.operation_id = c.operation_id) AS readiness,
                   EXISTS (SELECT 1 FROM failguard_route_readiness_v1 r
                           WHERE r.stream_id = c.stream_id AND r.operation_id = c.operation_id
                             AND r.ownership_epoch = o.ownership_epoch AND r.owner_session = o.owner_session
                             AND r.proxy_session = b.proxy_session AND r.tick = c.tick
                             AND r.digest = c.digest) AS exact_readiness
            FROM failguard_commit_v1 c
            JOIN failguard_ownership_v1 o ON o.stream_id = c.stream_id
            LEFT JOIN failguard_proxy_boot_v1 b ON b.stream_id = c.stream_id AND b.boot_generation = (
                SELECT MAX(boot_generation) FROM failguard_proxy_boot_v1 WHERE stream_id = c.stream_id
            )
            LEFT JOIN failguard_route_closure_v1 cl ON cl.stream_id = c.stream_id
                AND cl.ownership_epoch = c.ownership_epoch
            WHERE c.stream_id = UNHEX(?) ORDER BY c.tick LIMIT 3
            """;

    private SerialTransferOracle() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 8) {
            throw new IllegalArgumentException("Expected stream, proxy, primary and replacement UUIDs, then two operation/digest pairs");
        }
        UUID stream = UUID.fromString(args[0]);
        var expected = new Expected(UUID.fromString(args[1]), UUID.fromString(args[2]), UUID.fromString(args[3]),
                new Prepared(UUID.fromString(args[4]), args[5]), new Prepared(UUID.fromString(args[6]), args[7]));
        System.out.println("Expected fixture inputs for stream " + stream + ": " + expected);
        List<Decision> decisions = new ArrayList<>();
        try (var connection = DriverManager.getConnection(System.getenv("FAILGUARD_TEST_MARIADB_URL"),
                System.getenv("FAILGUARD_TEST_MARIADB_USER"), System.getenv("FAILGUARD_TEST_MARIADB_PASSWORD"))) {
            connection.setReadOnly(true);
            try (var query = connection.prepareStatement(EVIDENCE)) {
                    query.setString(1, hex(stream));
                query.setQueryTimeout(5);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        decisions.add(new Decision(rows.getLong(1), rows.getLong(2), rows.getLong(3),
                                rows.getString(4), rows.getString(5), rows.getLong(6), rows.getString(7),
                                rows.getString(8), rows.getLong(9), rows.getString(10), rows.getString(11),
                                rows.getInt(12), rows.getBoolean(13), rows.getInt(14), rows.getBoolean(15)));
                    }
                }
            }
        }
        System.out.println("SQL evidence for fixture stream " + stream + ": " + decisions);
        verify(decisions, expected);
    }

    static void verify(List<Decision> decisions, Expected expected) {
        require(decisions.size() == 2, "Expected exactly two committed mutations");
        Decision first = decisions.getFirst();
        Decision second = decisions.getLast();
        require(first.sequence() == 1 && first.parent() == 0
                        && second.sequence() == 2 && second.parent() == 1,
                "Committed mutations do not extend genesis in order");
        verifyPrepared(first, expected.first());
        verifyPrepared(second, expected.second());
        String proxy = hex(expected.proxy());
        String primary = hex(expected.primary());
        String replacement = hex(expected.replacement());
        for (Decision decision : decisions) {
            require(decision.originEpoch() == 1 && decision.currentEpoch() == 2
                            && replacement.equalsIgnoreCase(decision.owner()),
                    "Expected the fixture replacement owner at epoch two");
            require(decision.bootGeneration() == 1 && proxy.equalsIgnoreCase(decision.proxySession())
                            && decision.permits() == 1 && decision.bootPermit(),
                    "Expected exactly one release permit per decision for the original proxy boot");
            require(primary.equalsIgnoreCase(decision.closedOwner()) && proxy.equalsIgnoreCase(decision.closingProxy()),
                    "Expected durable route closure for the fixture primary and proxy");
        }
        require(first.readiness() == 0 && second.readiness() == 1 && second.exactReadiness(),
                "Expected readiness for only the exact recovered SQL head, replacement owner and proxy");
    }

    private static void verifyPrepared(Decision decision, Prepared prepared) {
        require(hex(prepared.operation()).equalsIgnoreCase(decision.operation())
                        && prepared.digest().equalsIgnoreCase(decision.digest()),
                "Committed operation or digest differs from the prepared fixture mutation at sequence " + decision.sequence());
    }

    private static String hex(UUID id) {
        return id.toString().replace("-", "");
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new IllegalStateException(reason);
        }
    }

    record Decision(long sequence, long parent, long originEpoch, String operation, String digest,
                    long currentEpoch, String owner, String proxySession, long bootGeneration, String closedOwner,
                    String closingProxy, int permits, boolean bootPermit, int readiness, boolean exactReadiness) {}

    record Prepared(UUID operation, String digest) {
        Prepared {
            if (!digest.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("Expected a 32-byte prepared mutation digest");
            }
        }
    }

    record Expected(UUID proxy, UUID primary, UUID replacement, Prepared first, Prepared second) {}
}
