package com.maticcm.failguard.database;

import java.sql.SQLException;

/** Classifies SQL connection failures without guessing a transaction's outcome. */
public final class SqlFailures {
    private SqlFailures() {
    }

    public static boolean connectionUnavailable(SQLException failure) {
        return failure.getSQLState() != null && failure.getSQLState().startsWith("08");
    }
}
