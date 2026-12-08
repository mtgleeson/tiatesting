package org.tiatesting.core.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.dialect.SqlDialect;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link SchemaManager}'s bootstrap contract: the first {@code ensureSchema} on an empty
 * database creates every table and reports the DB as new, an existing DB runs no DDL, and later
 * calls are memoised.
 */
class SchemaManagerTest {

    @Test
    void ensureSchemaCreatesTablesOnFirstContactAndReportsNewDb(@TempDir Path dir) throws Exception {
        // given a schema manager over an empty embedded H2 database
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        H2Dialect dialect = new H2Dialect();
        SchemaManager schemaManager = new SchemaManager(dialect, opening(provider, new AtomicInteger()), provider.jdbcUrl(), true);

        try (Connection connection = provider.get()) {
            // when the schema is ensured for the first time
            boolean existed = schemaManager.ensureSchema(connection);

            // then the DB is reported as just created and the core, mapping and distributed tables exist
            assertFalse(existed);
            assertTrue(schemaManager.checkTableExists(connection, TiaSchema.TABLE_TIA_CORE));
            assertTrue(schemaManager.checkTableExists(connection, TiaSchema.TABLE_TIA_SOURCE_CLASS_METHOD));
            assertTrue(schemaManager.checkTableExists(connection, TiaSchema.TABLE_TIA_DISTRIBUTED_RUN));
            assertTrue(schemaManager.checkTableExists(connection, TiaSchema.TABLE_TIA_TEST_RUN_HISTORY_TRIGGER));
        } finally {
            provider.close();
        }
    }

    @Test
    void ensureSchemaStillCreatesTheDbWhenCopyingGrantsFails(@TempDir Path dir) throws Exception {
        // given a schema manager over an empty database whose dialect fails to read the existing
        // schemas' grants
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        H2Dialect h2 = new H2Dialect();
        SqlDialect failingGrants = (SqlDialect) Proxy.newProxyInstance(SqlDialect.class.getClassLoader(),
                new Class<?>[]{SqlDialect.class}, (proxy, method, args) -> {
                    if (method.getName().equals("siblingSchemaGrantStatements")) {
                        throw new SQLException("permission denied for table pg_class");
                    }
                    try {
                        return method.invoke(h2, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        SchemaManager schemaManager = new SchemaManager(failingGrants, opening(provider, new AtomicInteger()),
                provider.jdbcUrl(), true);

        try (Connection connection = provider.get()) {
            // when the schema is ensured for the first time
            boolean existed = schemaManager.ensureSchema(connection);

            // then the DB is still created: the failed copy is only logged
            assertFalse(existed);
            assertTrue(schemaManager.checkTableExists(connection, TiaSchema.TABLE_TIA_CORE));
        } finally {
            provider.close();
        }
    }

    @Test
    void ensureSchemaCreatesEveryTiaSchemaTableOnFirstContact(@TempDir Path dir) throws Exception {
        // given a schema manager over an empty embedded H2 database, and every table name
        // TiaSchema declares
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        SchemaManager schemaManager = new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true);
        List<String> tableNames = declaredTableNames();

        try (Connection connection = provider.get()) {
            // when the schema is ensured for the first time
            schemaManager.ensureSchema(connection);

            // then every declared table exists - there are no migrations to add one later
            assertFalse(tableNames.isEmpty());
            for (String tableName : tableNames) {
                assertTrue(schemaManager.checkTableExists(connection, tableName), tableName + " was not created");
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void groupSuiteRowsCarryObservedAndUnrunnableFlagsDefaultingToFalse(@TempDir Path dir) throws Exception {
        // given a freshly bootstrapped database
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        SchemaManager schemaManager = new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true);

        try (Connection connection = provider.get()) {
            schemaManager.ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                // when a plan row is inserted naming only the assignment columns, as the plan write does
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE + " ("
                        + TiaSchema.COL_RUN_ID + ", " + TiaSchema.COL_GROUP_NUMBER + ", "
                        + TiaSchema.COL_TEST_SUITE_NAME + ") VALUES ('run-1', 0, 'com.example.FooTest')");

                // then both completeness flags default to false
                try (ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_OBSERVED + ", "
                        + TiaSchema.COL_UNRUNNABLE + " FROM " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE)) {
                    assertTrue(resultSet.next());
                    assertFalse(resultSet.getBoolean(1));
                    assertFalse(resultSet.getBoolean(2));
                }
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbMissingTheGroupSuiteFlagsGetsThemAddedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose group-suite table predates the observed/unrunnable flags
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE
                        + " DROP COLUMN " + TiaSchema.COL_OBSERVED);
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE
                        + " DROP COLUMN " + TiaSchema.COL_UNRUNNABLE);
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first adds both columns on a connection of its own, and the second finds
            // them already there and opens nothing
            assertTrue(existed);
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_OBSERVED + ", "
                         + TiaSchema.COL_UNRUNNABLE + " FROM " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE)) {
                assertFalse(resultSet.next());
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbMissingTheTestSupportCounterGetsItAddedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose history and selection-staging tables predate the counter
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY
                        + " DROP COLUMN " + TiaSchema.COL_NUM_TEST_SUPPORT_DEPENDANTS);
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_SELECTION
                        + " DROP COLUMN " + TiaSchema.COL_NUM_TEST_SUPPORT_DEPENDANTS);
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first adds the column to both tables on a connection of its own, and the
            // second finds them already there and opens nothing
            assertTrue(existed);
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement()) {
                for (String table : new String[]{TiaSchema.TABLE_TIA_TEST_RUN_HISTORY,
                        TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_SELECTION}) {
                    try (ResultSet resultSet = statement.executeQuery("SELECT "
                            + TiaSchema.COL_NUM_TEST_SUPPORT_DEPENDANTS + " FROM " + table)) {
                        assertFalse(resultSet.next());
                    }
                }
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbMissingTheTestRunTablesGetsThemAddedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB created before the run and contribution tables existed
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE " + TiaSchema.TABLE_TIA_TEST_RUN_JVM);
                statement.execute("DROP TABLE " + TiaSchema.TABLE_TIA_TEST_RUN);
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first creates both tables on a connection of its own, and the second opens nothing
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT * FROM " + TiaSchema.TABLE_TIA_TEST_RUN_JVM)) {
                assertFalse(resultSet.next());
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbMissingTheUpdatesMappingColumnGetsItAddedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose distributed-run table predates the column and holds one run
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN
                        + " DROP COLUMN " + TiaSchema.COL_UPDATES_MAPPING);
                statement.execute("DROP INDEX " + TiaSchema.IDX_DISTRIBUTED_RUN_TRIGGER_RUN_ID);
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN
                        + " (run_id, branch, commit_value, status, group_count, estimated_total_ms, created_at)"
                        + " VALUES ('old-run', 'main', 'c1', 'OPEN', 1, 0, 1)");
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first adds the column and index on a connection of its own, the existing row
            // reads back as a mapping-owning run, and the second finds them already there
            assertTrue(existed);
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_UPDATES_MAPPING
                         + " FROM " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN)) {
                assertTrue(resultSet.next());
                assertTrue(resultSet.getBoolean(1));
            }
            try (ResultSet indexes = connection.getMetaData().getIndexInfo(null, connection.getSchema(),
                    TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_TRIGGER.toUpperCase(), false, false)) {
                boolean found = false;
                while (indexes.next()) {
                    found |= TiaSchema.IDX_DISTRIBUTED_RUN_TRIGGER_RUN_ID.equalsIgnoreCase(indexes.getString("INDEX_NAME"));
                }
                assertTrue(found, "the trigger run_id index should exist after the migration");
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbWithTheGroupCounterColumnsGetsThemDroppedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose group table still stores the figures on its row
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP + " ADD COLUMN "
                        + TiaSchema.COL_ACTUAL_DURATION_MS + " BIGINT");
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP + " ADD COLUMN "
                        + TiaSchema.COL_SUITES_RAN + " INT DEFAULT 0");
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP + " ADD COLUMN "
                        + TiaSchema.COL_SUITES_FAILED + " INT DEFAULT 0");
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP + " ADD COLUMN "
                        + TiaSchema.COL_SUITES_DURATION_MS + " BIGINT DEFAULT 0");
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first drops all four columns on a connection of its own, and the second
            // opens nothing
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            List<String> columns = new ArrayList<>();
            try (ResultSet resultSet = connection.getMetaData().getColumns(null, connection.getSchema(),
                    TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP.toUpperCase(), null)) {
                while (resultSet.next()) {
                    columns.add(resultSet.getString("COLUMN_NAME").toLowerCase());
                }
            }
            assertTrue(columns.contains(TiaSchema.COL_SUITES_OBSERVED));
            for (String dropped : new String[]{TiaSchema.COL_ACTUAL_DURATION_MS, TiaSchema.COL_SUITES_RAN,
                    TiaSchema.COL_SUITES_FAILED, TiaSchema.COL_SUITES_DURATION_MS}) {
                assertFalse(columns.contains(dropped), dropped + " was not dropped");
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void ensureSchemaIsMemoisedAfterTheFirstCall(@TempDir Path dir) throws Exception {
        // given a schema manager that has already bootstrapped an empty database
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        AtomicInteger connectionsOpened = new AtomicInteger();
        SchemaManager schemaManager = new SchemaManager(new H2Dialect(), opening(provider, connectionsOpened), provider.jdbcUrl(), true);

        try (Connection connection = provider.get()) {
            schemaManager.ensureSchema(connection);
            int openedByBootstrap = connectionsOpened.get();

            // when the schema is ensured again
            boolean existed = schemaManager.ensureSchema(connection);

            // then it reports the DB as existing without opening another connection to create tables
            assertTrue(existed);
            assertEquals(1, openedByBootstrap);
            assertEquals(openedByBootstrap, connectionsOpened.get());
        } finally {
            provider.close();
        }
    }

    @Test
    void ensureSchemaReportsExistingDbForAFreshManager(@TempDir Path dir) throws Exception {
        // given a database bootstrapped by one schema manager
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // when a second, fresh manager ensures the same schema
            AtomicInteger connectionsOpened = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, connectionsOpened), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then it sees the existing DB and does not run the create path
            assertTrue(existed);
            assertEquals(0, connectionsOpened.get());
        } finally {
            provider.close();
        }
    }

    /**
     * Collect the value of every {@code TABLE_} constant declared on {@link TiaSchema}, so the
     * bootstrap test covers a newly added table without being edited.
     *
     * @return the declared table names
     * @throws IllegalAccessException if a constant cannot be read
     */
    private static List<String> declaredTableNames() throws IllegalAccessException {
        List<String> names = new ArrayList<>();
        for (Field field : TiaSchema.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getName().startsWith("TABLE_")) {
                field.setAccessible(true);
                names.add((String) field.get(null));
            }
        }
        return names;
    }

    /**
     * Build a connection supplier over the provider that counts the connections it opens.
     *
     * @param provider the provider to open connections from
     * @param counter incremented once per connection opened
     * @return the counting supplier
     */
    private static Supplier<Connection> opening(H2ConnectionProvider provider, AtomicInteger counter) {
        return () -> {
            counter.incrementAndGet();
            try {
                return provider.get();
            } catch (SQLException e) {
                throw new TiaPersistenceException(e);
            }
        };
    }

    @Test
    void existingDbMissingTheCoverageFailureColumnGetsItAddedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose run table predates the column and holds one run
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_TEST_RUN
                        + " DROP COLUMN " + TiaSchema.COL_COVERAGE_FAILURE);
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_TEST_RUN + " (id, start_ms) VALUES ('old-run', 1)");
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first adds the column on a connection of its own, the existing run reads
            // back with no coverage failure, and the second finds it already there
            assertTrue(existed);
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_COVERAGE_FAILURE
                         + " FROM " + TiaSchema.TABLE_TIA_TEST_RUN)) {
                assertTrue(resultSet.next());
                assertNull(resultSet.getString(1));
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbWithBoundedTriggerNamesGetsThemWidenedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose trigger tables still limit trigger_name to 1024 characters,
        // and a history row for a trigger to belong to
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        String longName = LongTriggerNames.highArityConstructorDescriptor();
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                for (String table : new String[]{TiaSchema.TABLE_TIA_TEST_RUN_HISTORY_TRIGGER,
                        TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_TRIGGER}) {
                    statement.execute("ALTER TABLE " + table + " ALTER COLUMN " + TiaSchema.COL_TRIGGER_NAME
                            + " SET DATA TYPE VARCHAR(1024)");
                }
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY + " ("
                        + TiaSchema.COL_ID + ", " + TiaSchema.COL_RUN_TIMESTAMP + ") VALUES ('h1', 1)");
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first widens both columns on a connection of its own, the second finds them
            // already widened, both tables take a name over 1024 characters, and both columns keep
            // their NOT NULL
            assertTrue(existed);
            assertTrue(longName.length() > 1024);
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY_TRIGGER + " ("
                        + TiaSchema.COL_HISTORY_ID + ", " + TiaSchema.COL_TRIGGER_TYPE + ", "
                        + TiaSchema.COL_TRIGGER_NAME + ", " + TiaSchema.COL_TEST_COUNT
                        + ") VALUES ('h1', 'SOURCE_METHOD', '" + longName + "', 1)");
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_TRIGGER + " ("
                        + TiaSchema.COL_RUN_ID + ", " + TiaSchema.COL_TRIGGER_TYPE + ", "
                        + TiaSchema.COL_TRIGGER_NAME + ", " + TiaSchema.COL_TEST_COUNT
                        + ") VALUES ('run-1', 'SOURCE_METHOD', '" + longName + "', 1)");
                for (String table : new String[]{TiaSchema.TABLE_TIA_TEST_RUN_HISTORY_TRIGGER,
                        TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_TRIGGER}) {
                    try (ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_TRIGGER_NAME
                            + " FROM " + table)) {
                        assertTrue(resultSet.next());
                        assertEquals(longName, resultSet.getString(1));
                    }
                    try (ResultSet columns = connection.getMetaData().getColumns(null, connection.getSchema(),
                            table.toUpperCase(), TiaSchema.COL_TRIGGER_NAME.toUpperCase())) {
                        assertTrue(columns.next());
                        assertEquals(DatabaseMetaData.columnNoNulls, columns.getInt("NULLABLE"));
                    }
                }
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbWithNarrowFailedSuiteAndSourceDirsColumnsGetsThemWidenedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose failed-suite name is still VARCHAR(255) and whose library
        // source dirs are still VARCHAR(2000), holding one failed suite
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        String longSuite = "com.example." + repeat('s', 400);
        String longSourceDirs = repeat('d', 3000);
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_TEST_SUITES_FAILED + " ALTER COLUMN "
                        + TiaSchema.COL_TEST_SUITE_NAME + " SET DATA TYPE VARCHAR(255)");
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY + " ALTER COLUMN "
                        + TiaSchema.COL_SOURCE_DIRS_CSV + " SET DATA TYPE VARCHAR(2000)");
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_TEST_SUITES_FAILED + " ("
                        + TiaSchema.COL_TEST_SUITE_NAME + ") VALUES ('com.example.OldTest')");
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first widens both columns on a connection of its own, the second opens
            // nothing, the existing row survives, the failed-suite name keeps its primary key, and
            // both columns take values past their old widths
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_TEST_SUITES_FAILED + " ("
                        + TiaSchema.COL_TEST_SUITE_NAME + ") VALUES ('" + longSuite + "')");
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_LIBRARY + " ("
                        + TiaSchema.COL_GROUP_ARTIFACT + ", " + TiaSchema.COL_SOURCE_DIRS_CSV
                        + ") VALUES ('com.example:lib', '" + longSourceDirs + "')");
                try (ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM "
                        + TiaSchema.TABLE_TIA_TEST_SUITES_FAILED)) {
                    assertTrue(resultSet.next());
                    assertEquals(2, resultSet.getInt(1));
                }
                try (ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_SOURCE_DIRS_CSV
                        + " FROM " + TiaSchema.TABLE_TIA_LIBRARY)) {
                    assertTrue(resultSet.next());
                    assertEquals(longSourceDirs, resultSet.getString(1));
                }
            }
            try (ResultSet keys = connection.getMetaData().getPrimaryKeys(null, connection.getSchema(),
                    TiaSchema.TABLE_TIA_TEST_SUITES_FAILED.toUpperCase())) {
                assertTrue(keys.next());
                assertEquals(TiaSchema.COL_TEST_SUITE_NAME, keys.getString("COLUMN_NAME").toLowerCase());
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void freshDbStoresSourceDirsLongerThan2000Characters(@TempDir Path dir) throws Exception {
        // given a freshly bootstrapped database
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        String longSourceDirs = repeat('d', 3000);
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                // when a library listing more than 2000 characters of source dirs is written
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_LIBRARY + " ("
                        + TiaSchema.COL_GROUP_ARTIFACT + ", " + TiaSchema.COL_SOURCE_DIRS_CSV
                        + ") VALUES ('com.example:lib', '" + longSourceDirs + "')");

                // then it reads back in full
                try (ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_SOURCE_DIRS_CSV
                        + " FROM " + TiaSchema.TABLE_TIA_LIBRARY)) {
                    assertTrue(resultSet.next());
                    assertEquals(longSourceDirs, resultSet.getString(1));
                }
            }
        } finally {
            provider.close();
        }
    }

    /**
     * Build a string of one character repeated, since Java 8 has no {@code String.repeat}.
     *
     * @param c the character to repeat
     * @param count how many times to repeat it
     * @return the repeated string
     */
    private static String repeat(final char c, final int count) {
        StringBuilder builder = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            builder.append(c);
        }
        return builder.toString();
    }

    @Test
    void freshDbStoresTriggerNamesLongerThan1024Characters(@TempDir Path dir) throws Exception {
        // given a freshly bootstrapped database and a history row for a trigger to belong to
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        String longName = LongTriggerNames.highArityConstructorDescriptor();
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY + " ("
                        + TiaSchema.COL_ID + ", " + TiaSchema.COL_RUN_TIMESTAMP + ") VALUES ('h1', 1)");

                // when a trigger with a name over 1024 characters is written to the history table
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY_TRIGGER + " ("
                        + TiaSchema.COL_HISTORY_ID + ", " + TiaSchema.COL_TRIGGER_TYPE + ", "
                        + TiaSchema.COL_TRIGGER_NAME + ", " + TiaSchema.COL_TEST_COUNT
                        + ") VALUES ('h1', 'SOURCE_METHOD', '" + longName + "', 1)");

                // then it reads back in full
                try (ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_TRIGGER_NAME
                        + " FROM " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY_TRIGGER)) {
                    assertTrue(resultSet.next());
                    assertEquals(longName, resultSet.getString(1));
                }
            }
        } finally {
            provider.close();
        }
    }

    /**
     * An existing DB whose ledger predates the release line columns gets both added once, by the
     * first JVM to make contact; the existing ledger row holds neither value.
     *
     * @param dir the database directory
     * @throws Exception if the database work fails
     */
    @Test
    void existingDbMissingTheReleaseLineColumnsGetsThemAddedOnce(@TempDir Path dir) throws Exception {
        assertReleaseLineColumnsAddedOnce(dir, TiaSchema.COL_STAMP_BASELINE_COMMIT, TiaSchema.COL_MODULE_ROOT);
    }

    /**
     * An existing DB that already has the stamp baseline column but not the module root column
     * gets the module root added once.
     *
     * @param dir the database directory
     * @throws Exception if the database work fails
     */
    @Test
    void existingDbMissingOnlyTheModuleRootColumnGetsItAddedOnce(@TempDir Path dir) throws Exception {
        assertReleaseLineColumnsAddedOnce(dir, TiaSchema.COL_MODULE_ROOT);
    }

    /**
     * Drop the given ledger columns from a fresh schema holding one ledger row, then check the
     * first schema check adds them back (opening one migration connection) and a second check
     * opens none, leaving the existing row's values null.
     *
     * @param dir the database directory
     * @param droppedColumns the {@code tia_library_publish} columns to drop before the check
     * @throws Exception if the database work fails
     */
    private void assertReleaseLineColumnsAddedOnce(Path dir, String... droppedColumns) throws Exception {
        // given
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                for (String column : droppedColumns) {
                    statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH + " DROP COLUMN " + column);
                }
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_LIBRARY + " ("
                        + TiaSchema.COL_GROUP_ARTIFACT + ") VALUES ('com.example:lib')");
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH + " ("
                        + TiaSchema.COL_GROUP_ARTIFACT + ", " + TiaSchema.COL_PUBLISH_SEQ + ", "
                        + TiaSchema.COL_PUBLISHED_VERSION + ", " + TiaSchema.COL_PUBLISHED_AT
                        + ") VALUES ('com.example:lib', 1, '1.0', 1)");
            }

            // when
            AtomicInteger openedByFirst = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then
            assertTrue(existed);
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_STAMP_BASELINE_COMMIT
                         + ", " + TiaSchema.COL_MODULE_ROOT + " FROM " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH)) {
                assertTrue(resultSet.next());
                assertNull(resultSet.getString(1));
                assertNull(resultSet.getString(2));
            }
        } finally {
            provider.close();
        }
    }

    @Test
    void existingDbMissingTheLibraryLineColumnsGetsThemAddedOnce(@TempDir Path dir) throws Exception {
        // given an existing DB whose library tables predate the line columns and hold one library
        H2ConnectionProvider provider = new H2ConnectionProvider(H2ConnectionSettings.embedded(dir.toString()));
        try (Connection connection = provider.get()) {
            new SchemaManager(new H2Dialect(), opening(provider, new AtomicInteger()), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY
                        + " DROP COLUMN " + TiaSchema.COL_FOLLOWED_LINE);
                statement.execute("ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH
                        + " DROP COLUMN " + TiaSchema.COL_SOURCE_LINE);
                statement.execute("INSERT INTO " + TiaSchema.TABLE_TIA_LIBRARY + " ("
                        + TiaSchema.COL_GROUP_ARTIFACT + ") VALUES ('com.example:lib')");
            }

            // when two fresh managers (two later JVMs) ensure the schema in turn
            AtomicInteger openedByFirst = new AtomicInteger();
            boolean existed = new SchemaManager(new H2Dialect(), opening(provider, openedByFirst), provider.jdbcUrl(), true)
                    .ensureSchema(connection);
            AtomicInteger openedBySecond = new AtomicInteger();
            new SchemaManager(new H2Dialect(), opening(provider, openedBySecond), provider.jdbcUrl(), true)
                    .ensureSchema(connection);

            // then the first adds both columns on a connection of its own, the existing library
            // follows no line yet, and the second finds them already there
            assertTrue(existed);
            assertEquals(1, openedByFirst.get());
            assertEquals(0, openedBySecond.get());
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_FOLLOWED_LINE
                         + " FROM " + TiaSchema.TABLE_TIA_LIBRARY)) {
                assertTrue(resultSet.next());
                assertNull(resultSet.getString(1));
            }
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_SOURCE_LINE
                         + " FROM " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH)) {
                assertFalse(resultSet.next());
            }
        } finally {
            provider.close();
        }
    }
}
