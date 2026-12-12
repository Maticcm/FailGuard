import java.sql.DriverManager;
import java.util.UUID;

/** Source-file launcher for independently observing one disposable alpha stream. */
final class AlphaSql {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected the configured disposable stream UUID");
        }
        String stream = UUID.fromString(args[0]).toString().replace("-", "");
        try (var connection = DriverManager.getConnection(required("FAILGUARD_ALPHA_OBSERVER_URL"),
                required("FAILGUARD_ALPHA_OBSERVER_USER"), required("FAILGUARD_ALPHA_OBSERVER_PASSWORD"))) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                read(connection, stream, "owner", """
                        SELECT ownership_epoch, HEX(owner_session)
                        FROM failguard_ownership_v1 WHERE stream_id = UNHEX(?)
                        """);
                read(connection, stream, "decision", """
                        SELECT tick, parent_tick, ownership_epoch, HEX(operation_id), HEX(digest)
                        FROM failguard_commit_v1 WHERE stream_id = UNHEX(?) ORDER BY tick LIMIT 3
                        """);
                read(connection, stream, "boot", """
                        SELECT boot_generation, HEX(proxy_session)
                        FROM failguard_proxy_boot_v1 WHERE stream_id = UNHEX(?) ORDER BY boot_generation LIMIT 2
                        """);
                read(connection, stream, "permit", """
                        SELECT HEX(operation_id), HEX(proxy_session)
                        FROM failguard_release_permit_v1 WHERE stream_id = UNHEX(?) ORDER BY operation_id LIMIT 3
                        """);
                read(connection, stream, "closure", """
                        SELECT ownership_epoch, HEX(owner_session), HEX(proxy_session)
                        FROM failguard_route_closure_v1 WHERE stream_id = UNHEX(?) ORDER BY ownership_epoch LIMIT 3
                        """);
                read(connection, stream, "readiness", """
                        SELECT ownership_epoch, HEX(owner_session), HEX(proxy_session), HEX(operation_id), tick, HEX(digest)
                        FROM failguard_route_readiness_v1 WHERE stream_id = UNHEX(?) ORDER BY ownership_epoch LIMIT 3
                        """);
            } finally {
                connection.rollback();
            }
        }
    }

    private static void read(java.sql.Connection connection, String stream, String kind, String query)
            throws java.sql.SQLException {
        try (var statement = connection.prepareStatement(query)) {
            statement.setString(1, stream);
            statement.setQueryTimeout(5);
            try (var rows = statement.executeQuery()) {
                var columns = rows.getMetaData().getColumnCount();
                while (rows.next()) {
                    var line = new StringBuilder(kind);
                    for (int column = 1; column <= columns; column++) {
                        line.append('\t').append(rows.getString(column));
                    }
                    System.out.println(line);
                }
            }
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing observer setting " + key);
        }
        return value;
    }
}
