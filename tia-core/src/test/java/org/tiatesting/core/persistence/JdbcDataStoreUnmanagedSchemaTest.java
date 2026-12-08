package org.tiatesting.core.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies a datastore that doesn't manage its schema - the one a run that doesn't update the
 * mapping opens - never creates or migrates the Tia DB, and says to run a mapping build first
 * instead. See the "Read-only DB user for local runs" chapter in {@code WIKI.md}.
 */
class JdbcDataStoreUnmanagedSchemaTest {

    private static final String BRANCH = "main";
    private static final String SCHEMA = BranchSchema.schemaName(BRANCH, null);

    @Test
    void missingSchemaIsAnActionableErrorAndIsNotCreated(@TempDir Path dir) throws Exception {
        // given an empty database and a datastore that doesn't manage its schema
        DataStore store = DataStoreFactory.fromConfig(dir.toString(), null, "tia", "", null, BRANCH, null, false);

        // when it reads the Tia DB
        TiaPersistenceException thrown;
        try {
            thrown = assertThrows(TiaPersistenceException.class, store::getTiaData);
        } finally {
            store.close();
        }

        // then the error names the schema and the mapping build, and the schema wasn't created
        assertTrue(thrown.getMessage().contains("'" + SCHEMA + "'"));
        assertTrue(thrown.getMessage().contains("tiaUpdateDBMapping=true"));
        assertFalse(schemaExists(dir, SCHEMA));
    }

    @Test
    void schemaWithoutTiaTablesIsAnActionableErrorAndNoTableIsCreated(@TempDir Path dir) throws Exception {
        // given a database holding the branch schema but no Tia tables, and a datastore that
        // doesn't manage its schema
        execute(dir, "CREATE SCHEMA \"" + SCHEMA + "\"");
        DataStore store = DataStoreFactory.fromConfig(dir.toString(), null, "tia", "", null, BRANCH, null, false);

        // when it reads the Tia DB
        TiaPersistenceException thrown;
        try {
            thrown = assertThrows(TiaPersistenceException.class, store::getTiaData);
        } finally {
            store.close();
        }

        // then the error says to run a mapping build first, and no Tia table was created
        assertTrue(thrown.getMessage().contains("tiaUpdateDBMapping=true"));
        assertEquals(0, countTables(dir, SCHEMA));
    }

    @Test
    void pendingMigrationIsAnActionableErrorAndIsNotRun(@TempDir Path dir) throws Exception {
        // given a Tia DB created by a mapping run whose test run table predates the coverage-failure
        // column, and a datastore that doesn't manage its schema
        try (DataStore mappingStore = DataStoreFactory.fromConfig(dir.toString(), null, "tia", "", null,
                BRANCH, null, true)) {
            mappingStore.getTiaData();
        }
        execute(dir, "ALTER TABLE \"" + SCHEMA + "\"." + TiaSchema.TABLE_TIA_TEST_RUN
                + " DROP COLUMN " + TiaSchema.COL_COVERAGE_FAILURE);
        DataStore store = DataStoreFactory.fromConfig(dir.toString(), null, "tia", "", null, BRANCH, null, false);

        // when it reads the Tia DB
        TiaPersistenceException thrown;
        try {
            thrown = assertThrows(TiaPersistenceException.class, store::getTiaData);
        } finally {
            store.close();
        }

        // then the error names the migration and the mapping build, and the column is still missing
        assertTrue(thrown.getMessage().contains("coverage-failure"));
        assertTrue(thrown.getMessage().contains("tiaUpdateDBMapping=true"));
        assertFalse(columnExists(dir, SCHEMA, TiaSchema.TABLE_TIA_TEST_RUN, TiaSchema.COL_COVERAGE_FAILURE));
    }

    @Test
    void upToDateDbIsReadWithoutCreatingOrMigrating(@TempDir Path dir) throws Exception {
        // given a Tia DB created by a mapping run, and a datastore that doesn't manage its schema
        try (DataStore mappingStore = DataStoreFactory.fromConfig(dir.toString(), null, "tia", "", null,
                BRANCH, null, true)) {
            mappingStore.getTiaData();
        }

        // when it reads the mapping and the run history
        try (DataStore store = DataStoreFactory.fromConfig(dir.toString(), null, "tia", "", null, BRANCH,
                null, false)) {
            store.getTiaData();

            // then both reads succeed against the existing DB
            assertTrue(store.readTestRunHistory().isEmpty());
        }
    }

    /**
     * Run one statement against the embedded database, outside any datastore.
     *
     * @param dir the database directory
     * @param sql the statement to run
     * @throws SQLException if the statement fails
     */
    private static void execute(Path dir, String sql) throws SQLException {
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } finally {
            provider.close();
        }
    }

    /**
     * Report whether a schema exists in the embedded database.
     *
     * @param dir the database directory
     * @param schema the exact schema name
     * @return true if the schema exists
     * @throws SQLException if the metadata read fails
     */
    private static boolean schemaExists(Path dir, String schema) throws SQLException {
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get();
             ResultSet schemas = connection.getMetaData().getSchemas(null, schema)) {
            while (schemas.next()) {
                if (schema.equals(schemas.getString("TABLE_SCHEM"))) {
                    return true;
                }
            }
            return false;
        } finally {
            provider.close();
        }
    }

    /**
     * Count the tables in a schema of the embedded database.
     *
     * @param dir the database directory
     * @param schema the exact schema name
     * @return the number of tables in the schema
     * @throws SQLException if the metadata read fails
     */
    private static int countTables(Path dir, String schema) throws SQLException {
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get();
             ResultSet tables = connection.getMetaData().getTables(null, schema, "%", new String[]{"TABLE"})) {
            int count = 0;
            while (tables.next()) {
                count++;
            }
            return count;
        } finally {
            provider.close();
        }
    }

    /**
     * Report whether a table in a schema of the embedded database has a column.
     *
     * @param dir the database directory
     * @param schema the exact schema name
     * @param table the table name as written in the DDL
     * @param column the column name as written in the DDL
     * @return true if the column exists
     * @throws SQLException if the metadata read fails
     */
    private static boolean columnExists(Path dir, String schema, String table, String column) throws SQLException {
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get();
             ResultSet columns = connection.getMetaData().getColumns(null, schema, table.toUpperCase(),
                     column.toUpperCase())) {
            return columns.next();
        } finally {
            provider.close();
        }
    }
}
