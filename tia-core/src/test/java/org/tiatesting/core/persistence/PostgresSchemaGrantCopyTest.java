package org.tiatesting.core.persistence;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies a mapping build that creates a new branch schema on Postgres gives it the grants the
 * existing Tia schemas give other roles, so a restricted user reaches a new branch's schema without
 * a DBA. See the "Read-only DB user for local runs" chapter in {@code WIKI.md}.
 *
 * <p>Grants go to {@code PUBLIC} so the test needs no role of its own, and every schema it creates
 * is dropped afterwards. Guarded like {@link PostgresPersistTest}: skipped (not failed) when no
 * Postgres is reachable on {@code localhost:5432}.
 */
class PostgresSchemaGrantCopyTest {

    private static final String POSTGRES_URL = "jdbc:postgresql://localhost:5432/tiaperf";
    private static final String POSTGRES_USER = "tia";
    private static final String POSTGRES_PASSWORD = "tia";

    // Unique per run so a failed teardown never collides with the next run.
    private final String sourceBranch = "grantsource" + System.currentTimeMillis();
    private final String targetBranch = "granttarget" + System.currentTimeMillis();
    private final String sourceSchema = BranchSchema.schemaName(sourceBranch, null);
    private final String targetSchema = BranchSchema.schemaName(targetBranch, null);

    /**
     * Drop every schema the test created, when Postgres is reachable.
     *
     * @throws SQLException if the drop fails while Postgres is reachable
     */
    @AfterEach
    void tearDown() throws SQLException {
        if (pgReachable()) {
            execute("DROP SCHEMA IF EXISTS \"" + sourceSchema + "\" CASCADE");
            execute("DROP SCHEMA IF EXISTS \"" + targetSchema + "\" CASCADE");
        }
    }

    @Test
    void newSchemaGetsTheGrantsTheExistingTiaSchemasGive() throws SQLException {
        // given an existing Tia schema granting PUBLIC read on the mapping and write on the history
        assumeTrue(pgReachable(), "spike Postgres not running");
        createTiaDb(sourceBranch);
        execute("GRANT USAGE ON SCHEMA \"" + sourceSchema + "\" TO PUBLIC");
        execute("GRANT SELECT ON \"" + sourceSchema + "\".tia_core TO PUBLIC");
        execute("GRANT SELECT, INSERT ON \"" + sourceSchema + "\".tia_test_run_history TO PUBLIC");

        // when a mapping build creates a new branch's schema
        createTiaDb(targetBranch);

        // then the new schema carries the same grants, and no write on the mapping
        List<String> schemaGrants = publicGrantsOnSchema(targetSchema);
        assertTrue(schemaGrants.contains("USAGE"), schemaGrants.toString());
        List<String> coreGrants = publicGrantsOnTable(targetSchema, "tia_core");
        assertTrue(coreGrants.contains("SELECT"), coreGrants.toString());
        assertFalse(coreGrants.contains("INSERT"), coreGrants.toString());
        List<String> historyGrants = publicGrantsOnTable(targetSchema, "tia_test_run_history");
        assertTrue(historyGrants.contains("SELECT"), historyGrants.toString());
        assertTrue(historyGrants.contains("INSERT"), historyGrants.toString());
    }

    @Test
    void aSchemaWithoutTiaTablesIsNotCopiedFrom() throws SQLException {
        // given a schema with the Tia prefix but no tia_core table, granting PUBLIC write on a
        // table the new schema will also have
        assumeTrue(pgReachable(), "spike Postgres not running");
        execute("CREATE SCHEMA \"" + sourceSchema + "\"");
        execute("CREATE TABLE \"" + sourceSchema + "\".tia_test_run_history (id VARCHAR(10))");
        execute("GRANT INSERT ON \"" + sourceSchema + "\".tia_test_run_history TO PUBLIC");

        // when a mapping build creates a new branch's schema
        createTiaDb(targetBranch);

        // then the grant isn't copied from the schema Tia didn't create
        List<String> historyGrants = publicGrantsOnTable(targetSchema, "tia_test_run_history");
        assertFalse(historyGrants.contains("INSERT"), historyGrants.toString());
    }

    /**
     * Create a branch's Tia DB as a mapping build does.
     *
     * @param branch the branch whose schema to create
     */
    private static void createTiaDb(final String branch) {
        try (DataStore dataStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER,
                POSTGRES_PASSWORD, null, branch, null, true)) {
            dataStore.getTiaData();
        }
    }

    /**
     * Read the privileges PUBLIC holds on a schema.
     *
     * @param schema the schema name
     * @return the privilege keywords, e.g. USAGE
     * @throws SQLException if the catalog read fails
     */
    private static List<String> publicGrantsOnSchema(final String schema) throws SQLException {
        return query("SELECT a.privilege_type FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a"
                + " WHERE n.nspname = ? AND a.grantee = 0", schema, null);
    }

    /**
     * Read the privileges PUBLIC holds on a table.
     *
     * @param schema the schema name
     * @param table the table name
     * @return the privilege keywords, e.g. SELECT
     * @throws SQLException if the catalog read fails
     */
    private static List<String> publicGrantsOnTable(final String schema, final String table) throws SQLException {
        return query("SELECT a.privilege_type FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " CROSS JOIN LATERAL aclexplode(c.relacl) a"
                + " WHERE n.nspname = ? AND c.relname = ? AND a.grantee = 0", schema, table);
    }

    /**
     * Run a catalog query taking one or two string parameters and collect its first column.
     *
     * @param sql the query
     * @param first the first parameter
     * @param second the second parameter, or null when the query takes one
     * @return the first column of every row
     * @throws SQLException if the query fails
     */
    private static List<String> query(final String sql, final String first, final String second)
            throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, first);
            if (second != null) {
                statement.setString(2, second);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    values.add(rows.getString(1));
                }
            }
        }
        return values;
    }

    /**
     * Run one statement as the test's Postgres user.
     *
     * @param sql the statement
     * @throws SQLException if it fails
     */
    private static void execute(final String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * Report whether the local Postgres instance is reachable, via a quick raw TCP connect.
     *
     * @return true if something is listening on {@code localhost:5432}
     */
    private static boolean pgReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", 5432), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
