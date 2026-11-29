package com.a9.arbor.grc.tenancy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs against a real SQL Server (not Azure SQL), where new databases default to
 * READ_COMMITTED_SNAPSHOT OFF. Skipped unless ARBOR_TEST_MSSQL_URL points at a master database, e.g.
 * {@code jdbc:sqlserver://localhost:1433;databaseName=master;encrypt=true;trustServerCertificate=true}
 * with ARBOR_TEST_MSSQL_USER / ARBOR_TEST_MSSQL_PASSWORD.
 */
@EnabledIfEnvironmentVariable(named = "ARBOR_TEST_MSSQL_URL", matches = "jdbc:sqlserver:.+")
class SqlServerDatabaseCreatorSqlServerTest {

    private static final String URL = System.getenv("ARBOR_TEST_MSSQL_URL");
    private static final String USER = System.getenv().getOrDefault("ARBOR_TEST_MSSQL_USER", "sa");
    private static final String PASSWORD = System.getenv("ARBOR_TEST_MSSQL_PASSWORD");

    @Test
    void newDatabaseGetsReadCommittedSnapshotOn() throws Exception {
        String db = "arbor_it_rcsi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            SqlServerDatabaseCreator.createIfNotExists(URL, USER, PASSWORD, db);
            assertTrue(rcsiOn(db), "READ_COMMITTED_SNAPSHOT should be ON for a newly created database");

            // Second call is a no-op on an existing database and must not fail.
            SqlServerDatabaseCreator.createIfNotExists(URL, USER, PASSWORD, db);
            assertTrue(rcsiOn(db));
        } finally {
            try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD); Statement s = c.createStatement()) {
                s.execute("IF DB_ID(N'" + db + "') IS NOT NULL BEGIN "
                        + "ALTER DATABASE [" + db + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; "
                        + "DROP DATABASE [" + db + "]; END");
            }
        }
    }

    private static boolean rcsiOn(String db) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = N'" + db + "'")) {
            return rs.next() && rs.getBoolean(1);
        }
    }
}
