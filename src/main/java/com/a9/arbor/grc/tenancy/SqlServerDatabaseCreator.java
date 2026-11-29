package com.a9.arbor.grc.tenancy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Creates a physical SQL Server / Azure SQL database (idempotently) by connecting to {@code master}.
 *
 * <p>On Azure SQL elastic pools, pass the pool name so {@code CREATE DATABASE} uses
 * {@code SERVICE_OBJECTIVE = ELASTIC_POOL}. Without a pool name, uses a plain
 * {@code CREATE DATABASE} (local SQL Server / standalone Azure SKU).
 *
 * <p>A newly created database always gets {@code READ_COMMITTED_SNAPSHOT ON}. Azure SQL turns it on
 * by default, but SQL Server (VM, container, on-premises) does not, and the application relies on it:
 * with it off, writers block readers and some flows deadlock (e.g. gap assessment create, where a
 * {@code REQUIRES_NEW} transaction reads rows the outer transaction has just inserted).
 */
public final class SqlServerDatabaseCreator {

    private static final Logger log = LoggerFactory.getLogger(SqlServerDatabaseCreator.class);

    /** Database names are restricted to a safe identifier set (defence against injection). */
    private static final Pattern SAFE_DB_NAME = Pattern.compile("[A-Za-z0-9_]{1,120}");

    /** Elastic pool names may include hyphens (Azure naming). */
    private static final Pattern SAFE_POOL_NAME = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private static final Set<String> BACKUP_REDUNDANCY = Set.of("LOCAL", "ZONE", "GEO", "GEOZONE");

    private SqlServerDatabaseCreator() {
    }

    public static void createIfNotExists(String masterUrl, String username, String password, String databaseName) {
        createIfNotExists(masterUrl, username, password, databaseName, null, null);
    }

    public static void createIfNotExists(
            String masterUrl,
            String username,
            String password,
            String databaseName,
            String elasticPoolName) {
        createIfNotExists(masterUrl, username, password, databaseName, elasticPoolName, null);
    }

    /**
     * @param elasticPoolName Azure SQL elastic pool to join, or {@code null}/blank for plain create
     * @param backupStorageRedundancy {@code LOCAL} / {@code ZONE} / {@code GEO} / {@code GEOZONE},
     *     or {@code null}/blank to leave the Azure default
     */
    public static void createIfNotExists(
            String masterUrl,
            String username,
            String password,
            String databaseName,
            String elasticPoolName,
            String backupStorageRedundancy) {
        String sql = createStatement(databaseName, elasticPoolName, backupStorageRedundancy);
        try (Connection connection = DriverManager.getConnection(masterUrl, username, password);
             Statement statement = connection.createStatement()) {
            if (databaseExists(statement, databaseName)) {
                warnIfReadCommittedSnapshotOff(statement, databaseName);
                return;
            }
            statement.execute(sql);
            enableReadCommittedSnapshot(statement, databaseName);
        } catch (SQLException e) {
            if (isAlreadyExists(e)) {
                return;
            }
            throw new IllegalStateException("Failed to create database " + databaseName, e);
        }
    }

    static String enableReadCommittedSnapshotStatement(String databaseName) {
        if (databaseName == null || !SAFE_DB_NAME.matcher(databaseName).matches()) {
            throw new IllegalArgumentException("Unsafe database name: " + databaseName);
        }
        // The database was just created, so nobody else should be connected; ROLLBACK AFTER only
        // guards against a stray session holding the ALTER up indefinitely.
        return "ALTER DATABASE [" + databaseName + "] SET READ_COMMITTED_SNAPSHOT ON WITH ROLLBACK AFTER 10 SECONDS";
    }

    /** Turns RCSI on for a database this class has just created, unless it is already on (Azure SQL). */
    private static void enableReadCommittedSnapshot(Statement statement, String databaseName) throws SQLException {
        if (Boolean.TRUE.equals(readCommittedSnapshotOn(statement, databaseName))) {
            return;
        }
        statement.execute(enableReadCommittedSnapshotStatement(databaseName));
        log.info("Enabled READ_COMMITTED_SNAPSHOT on new database {}", databaseName);
    }

    /**
     * Existing databases are never altered here (that would need exclusive access to a live database);
     * just make the problem visible.
     */
    private static void warnIfReadCommittedSnapshotOff(Statement statement, String databaseName) {
        try {
            if (Boolean.FALSE.equals(readCommittedSnapshotOn(statement, databaseName))) {
                log.warn("Database {} has READ_COMMITTED_SNAPSHOT OFF; some flows can block or deadlock. "
                        + "Fix in a quiet window: ALTER DATABASE [{}] SET READ_COMMITTED_SNAPSHOT ON "
                        + "WITH ROLLBACK AFTER 10 SECONDS", databaseName, databaseName);
            }
        } catch (SQLException e) {
            log.debug("Could not read READ_COMMITTED_SNAPSHOT for {}: {}", databaseName, e.getMessage());
        }
    }

    /** @return the flag, or {@code null} if the database is not visible */
    private static Boolean readCommittedSnapshotOn(Statement statement, String databaseName) throws SQLException {
        String sql = "SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = N'" + databaseName + "'";
        try (ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getBoolean(1) : null;
        }
    }

    static String createStatement(String databaseName, String elasticPoolName, String backupStorageRedundancy) {
        if (databaseName == null || !SAFE_DB_NAME.matcher(databaseName).matches()) {
            throw new IllegalArgumentException("Unsafe database name: " + databaseName);
        }
        String pool = elasticPoolName == null ? "" : elasticPoolName.trim();
        if (!pool.isEmpty() && !SAFE_POOL_NAME.matcher(pool).matches()) {
            throw new IllegalArgumentException("Unsafe elastic pool name: " + elasticPoolName);
        }
        String redundancy = backupStorageRedundancy == null
                ? ""
                : backupStorageRedundancy.trim().toUpperCase(Locale.ROOT);
        if (!redundancy.isEmpty() && !BACKUP_REDUNDANCY.contains(redundancy)) {
            throw new IllegalArgumentException("Unsupported backup storage redundancy: " + backupStorageRedundancy);
        }
        StringBuilder sql = new StringBuilder("CREATE DATABASE [").append(databaseName).append(']');
        if (!pool.isEmpty()) {
            sql.append(" ( SERVICE_OBJECTIVE = ELASTIC_POOL ( name = [").append(pool).append("] ) )");
        }
        if (!redundancy.isEmpty()) {
            sql.append(" WITH BACKUP_STORAGE_REDUNDANCY = '").append(redundancy).append('\'');
        }
        return sql.toString();
    }

    private static boolean databaseExists(Statement statement, String databaseName) throws SQLException {
        // Parameterised check — name already validated against SAFE_DB_NAME.
        String sql = "SELECT 1 FROM sys.databases WHERE name = N'" + databaseName + "'";
        try (ResultSet rs = statement.executeQuery(sql)) {
            return rs.next();
        }
    }

    private static boolean isAlreadyExists(SQLException e) {
        // SQL Server / Azure SQL: 1801 database already exists; also match message for pooled drivers.
        if (e.getErrorCode() == 1801) {
            return true;
        }
        String msg = e.getMessage();
        return msg != null && msg.toLowerCase().contains("already exists");
    }
}
