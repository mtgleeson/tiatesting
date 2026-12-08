package org.tiatesting.core.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tiatesting.core.persistence.dialect.SqlDialect;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.function.Supplier;

import static org.tiatesting.core.persistence.TiaSchema.*;

/**
 * Owns the Tia relational schema: creates every table and index on a database's first contact.
 * {@link #ensureSchema} is the single bootstrap entry point every repository calls before its
 * first statement. There are no migrations - Tia is pre-release, so a database created by an
 * earlier Tia whose schema no longer matches is dropped and re-created rather than upgraded.
 */
class SchemaManager {
    // TEMPORARY: the columns created narrower than they are now, each with the width it was created
    // with and the type it is widened to. Remove with widenNarrowColumns().
    private static final NarrowColumn[] NARROW_COLUMNS = {
            // A SOURCE_METHOD trigger's name is a full method descriptor.
            new NarrowColumn(TABLE_TIA_TEST_RUN_HISTORY_TRIGGER, COL_TRIGGER_NAME, 1024, "VARCHAR"),
            new NarrowColumn(TABLE_TIA_DISTRIBUTED_RUN_TRIGGER, COL_TRIGGER_NAME, 1024, "VARCHAR"),
            // Brought in line with every other suite-name column.
            new NarrowColumn(TABLE_TIA_TEST_SUITES_FAILED, COL_TEST_SUITE_NAME, 255, "VARCHAR(500)"),
            // A CSV of absolute paths, one per source directory of a possibly many-module library.
            new NarrowColumn(TABLE_TIA_LIBRARY, COL_SOURCE_DIRS_CSV, 2000, "VARCHAR"),
    };

    private final Logger log = LoggerFactory.getLogger(SchemaManager.class);
    private final SqlDialect dialect;
    private final Supplier<Connection> connections;
    private final String jdbcUrl;
    // False for a run that does not update the mapping: such a run's DB user may hold no DDL rights,
    // so a missing DB or a pending migration is refused with an actionable error instead of attempted.
    private final boolean managesSchema;
    // Memoizes ensureSchema: once the DB is known to exist, later calls on this instance skip
    // the existence-check round trip.
    private boolean schemaEnsured;

    /**
     * Construct a schema manager for one datastore.
     *
     * @param dialect the SQL dialect rendering the vendor-specific DDL (identity and binary
     *                columns, table-existence lookup)
     * @param connections opens a connection with the per-branch schema selected; used to create
     *                    the tables on a database's first contact
     * @param jdbcUrl the database URL, for logging and error messages only
     * @param managesSchema whether this datastore may create the Tia tables and run the TEMPORARY
     *                      migrations. True for a run that updates the mapping; false for one that
     *                      doesn't, whose DB user may be granted no DDL rights. See the
     *                      "Read-only DB user for local runs" chapter in {@code WIKI.md}
     */
    SchemaManager(SqlDialect dialect, Supplier<Connection> connections, String jdbcUrl,
                  boolean managesSchema) {
        this.dialect = dialect;
        this.connections = connections;
        this.jdbcUrl = jdbcUrl;
        this.managesSchema = managesSchema;
    }

    /**
     * Ensure the Tia schema is ready for use on this connection, creating every table and index
     * on first contact. This is the single schema-bootstrap entry point - both the full-load path
     * ({@code JdbcDataStore.getTiaData}) and the targeted query and write methods call it, so none
     * depends on another having run first. An existing DB costs one existence check and no DDL.
     * Memoized per datastore instance: the schema can't disappear within a JVM, so repeat calls
     * skip even that check.
     * An existing DB also gets the TEMPORARY group-suite flag column check - see {@link
     * #hasGroupSuiteFlagColumns(Connection)} - the TEMPORARY test-support counter column check -
     * see {@link #hasTestSupportCounterColumns(Connection)} - and the TEMPORARY test run tables
     * check - see {@link #addTestRunTables()} - the TEMPORARY group counter column drop - see
     * {@link #dropGroupCounterColumns()} - the TEMPORARY updates-mapping column add - see {@link
     * #addUpdatesMappingColumn()} - the TEMPORARY coverage-failure column add - see {@link
     * #addCoverageFailureColumn()} - the TEMPORARY library line columns add - see {@link
     * #addLibraryLineColumns()} - the TEMPORARY release line columns add - see {@link
     * #addReleaseLineColumns()} - and the TEMPORARY narrow column widening - see {@link
     * #widenNarrowColumns()}.
     *
     * <p>A newly created DB is given the grants the existing Tia schemas give other roles - see
     * {@link #copySiblingSchemaGrants(Connection)}.
     *
     * <p>A schema manager that doesn't manage the schema (a run that doesn't update the mapping)
     * creates nothing and migrates nothing: a missing Tia DB or a pending migration throws a
     * {@link TiaPersistenceException} telling the user to run a mapping build first.
     *
     * @param connection the connection to check on
     * @return {@code true} if the Tia DB already existed before this call (or an earlier call
     *         on this instance bootstrapped it), {@code false} if it was just created empty
     * @throws SQLException if the existence check fails
     * @throws TiaPersistenceException if the DB is missing or needs a migration and this schema
     *         manager doesn't manage the schema
     */
    boolean ensureSchema(Connection connection) throws SQLException {
        if (schemaEnsured) {
            return true;
        }

        boolean dbExisted = checkTiaDBExists(connection);
        if (!dbExisted) {
            if (!managesSchema) {
                throw new TiaPersistenceException(missingDbMessage(connection.getSchema(), jdbcUrl));
            }
            log.debug("The Tia DB doesn't currently exist at {}", jdbcUrl);
            createTiaDB();
            copySiblingSchemaGrants(connection);
        } else if (!hasGroupSuiteFlagColumns(connection)) {
            migrate(connection, "add the distributed group suite flag columns", this::addGroupSuiteFlagColumns);
        }
        if (dbExisted && !hasTestSupportCounterColumns(connection)) {
            migrate(connection, "add the test-support counter columns", this::addTestSupportCounterColumns);
        }
        if (dbExisted && !checkTableExists(connection, TABLE_TIA_TEST_RUN)) {
            migrate(connection, "add the test run tables", this::addTestRunTables);
        }
        if (dbExisted && hasColumn(connection, TABLE_TIA_DISTRIBUTED_RUN_GROUP, COL_ACTUAL_DURATION_MS)) {
            migrate(connection, "drop the distributed group counter columns", this::dropGroupCounterColumns);
        }
        if (dbExisted && lacksColumn(connection, TABLE_TIA_DISTRIBUTED_RUN, COL_UPDATES_MAPPING)) {
            migrate(connection, "add the distributed run updates-mapping column", this::addUpdatesMappingColumn);
        }
        if (dbExisted && lacksColumn(connection, TABLE_TIA_TEST_RUN, COL_COVERAGE_FAILURE)) {
            migrate(connection, "add the test run coverage-failure column", this::addCoverageFailureColumn);
        }
        if (dbExisted && lacksColumn(connection, TABLE_TIA_LIBRARY_PUBLISH, COL_SOURCE_LINE)) {
            migrate(connection, "add the library publish line columns", this::addLibraryLineColumns);
        }
        if (dbExisted && (lacksColumn(connection, TABLE_TIA_LIBRARY_PUBLISH, COL_STAMP_BASELINE_COMMIT)
                || lacksColumn(connection, TABLE_TIA_LIBRARY_PUBLISH, COL_MODULE_ROOT))) {
            migrate(connection, "add the library publish release line columns", this::addReleaseLineColumns);
        }
        if (dbExisted && hasNarrowColumn(connection)) {
            migrate(connection, "widen the narrow columns", this::widenNarrowColumns);
        }

        schemaEnsured = true;
        return dbExisted;
    }

    /**
     * TEMPORARY one-off migration check: report whether {@code tia_distributed_run_group_suite}
     * already has the {@code observed} and {@code unrunnable} columns. Remove this method, {@link
     * #addGroupSuiteFlagColumns()} and their call in {@link #ensureSchema} once the shared database
     * has been migrated - Tia otherwise has no migrations (see the class javadoc).
     *
     * <p>Reads JDBC metadata on the caller's connection rather than probing with a query, so an
     * already-migrated schema costs one metadata read, opens no connection, takes no lock and can
     * never fail a statement inside a caller's transaction. Names are compared ignoring case, since
     * H2 folds unquoted identifiers to upper case and Postgres to lower case; the table name is
     * compared exactly because metadata patterns treat its underscores as wildcards.
     *
     * @param connection the caller's connection, with the per-branch schema selected
     * @return true when both columns exist (or the table itself is absent, so there is nothing to
     *         migrate)
     * @throws SQLException if the metadata read fails
     */
    private boolean hasGroupSuiteFlagColumns(Connection connection) throws SQLException {
        String schema = connection.getSchema();
        boolean tableFound = false;
        boolean observedFound = false;
        boolean unrunnableFound = false;
        for (String tableName : new String[]{TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE.toUpperCase(),
                TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE.toLowerCase()}) {
            try (ResultSet columns = connection.getMetaData().getColumns(null, schema, tableName, null)) {
                while (columns.next()) {
                    if (!TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE.equalsIgnoreCase(columns.getString("TABLE_NAME"))
                            || (schema != null && !schema.equals(columns.getString("TABLE_SCHEM")))) {
                        continue;
                    }
                    tableFound = true;
                    String column = columns.getString("COLUMN_NAME");
                    observedFound |= COL_OBSERVED.equalsIgnoreCase(column);
                    unrunnableFound |= COL_UNRUNNABLE.equalsIgnoreCase(column);
                }
            }
        }
        return !tableFound || (observedFound && unrunnableFound);
    }

    /**
     * TEMPORARY one-off migration check: report whether {@code tia_test_run_history} and {@code
     * tia_distributed_run_selection} already have the {@code num_test_support_dependants} column.
     * Remove this method, {@link #addTestSupportCounterColumns()}, {@link #lacksColumn} and their
     * call in {@link #ensureSchema} once the shared database has been migrated - Tia otherwise has
     * no migrations (see the class javadoc).
     *
     * <p>Reads JDBC metadata on the caller's connection, like {@link
     * #hasGroupSuiteFlagColumns(Connection)}, so an already-migrated schema costs two metadata reads
     * and opens no connection.
     *
     * @param connection the caller's connection, with the per-branch schema selected
     * @return true when both tables have the column (or are absent, so there is nothing to migrate)
     * @throws SQLException if a metadata read fails
     */
    private boolean hasTestSupportCounterColumns(Connection connection) throws SQLException {
        return !lacksColumn(connection, TABLE_TIA_TEST_RUN_HISTORY, COL_NUM_TEST_SUPPORT_DEPENDANTS)
                && !lacksColumn(connection, TABLE_TIA_DISTRIBUTED_RUN_SELECTION, COL_NUM_TEST_SUPPORT_DEPENDANTS);
    }

    /**
     * TEMPORARY: report whether a table exists in the connection's schema without a column. Names
     * are compared ignoring case, since H2 folds unquoted identifiers to upper case and Postgres to
     * lower case; the table name is compared exactly because metadata patterns treat its underscores
     * as wildcards. Remove with {@link #hasTestSupportCounterColumns(Connection)}, {@link
     * #addUpdatesMappingColumn()} and {@link #addCoverageFailureColumn()}, whichever goes last.
     *
     * @param connection the caller's connection, with the per-branch schema selected
     * @param table the table name
     * @param column the column name
     * @return true when the table exists and doesn't have the column
     * @throws SQLException if the metadata read fails
     */
    private static boolean lacksColumn(Connection connection, String table, String column) throws SQLException {
        String schema = connection.getSchema();
        boolean tableFound = false;
        for (String tableName : new String[]{table.toUpperCase(), table.toLowerCase()}) {
            try (ResultSet columns = connection.getMetaData().getColumns(null, schema, tableName, null)) {
                while (columns.next()) {
                    if (!table.equalsIgnoreCase(columns.getString("TABLE_NAME"))
                            || (schema != null && !schema.equals(columns.getString("TABLE_SCHEM")))) {
                        continue;
                    }
                    tableFound = true;
                    if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                        return false;
                    }
                }
            }
        }
        return tableFound;
    }

    /**
     * TEMPORARY: report whether a table in the connection's schema has a column. {@link #lacksColumn}
     * cannot answer this, since it reports false for an absent table. Names are compared the same
     * way. Remove with {@link #dropGroupCounterColumns()}.
     *
     * @param connection the caller's connection, with the per-branch schema selected
     * @param table the table name
     * @param column the column name
     * @return true only when the table exists and has the column
     * @throws SQLException if the metadata read fails
     */
    private static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
        String schema = connection.getSchema();
        for (String tableName : new String[]{table.toUpperCase(), table.toLowerCase()}) {
            try (ResultSet columns = connection.getMetaData().getColumns(null, schema, tableName, null)) {
                while (columns.next()) {
                    if (!table.equalsIgnoreCase(columns.getString("TABLE_NAME"))
                            || (schema != null && !schema.equals(columns.getString("TABLE_SCHEM")))) {
                        continue;
                    }
                    if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * TEMPORARY: read a column's declared size from the JDBC metadata of the connection's schema.
     * Names are compared the same way as {@link #lacksColumn}. Remove with {@link
     * #widenNarrowColumns()}.
     *
     * @param connection the caller's connection, with the per-branch schema selected
     * @param table the table name
     * @param column the column name
     * @return the column's {@code COLUMN_SIZE}, or -1 when the table or the column is absent
     * @throws SQLException if the metadata read fails
     */
    private static int columnSize(Connection connection, String table, String column) throws SQLException {
        String schema = connection.getSchema();
        for (String tableName : new String[]{table.toUpperCase(), table.toLowerCase()}) {
            try (ResultSet columns = connection.getMetaData().getColumns(null, schema, tableName, null)) {
                while (columns.next()) {
                    if (!table.equalsIgnoreCase(columns.getString("TABLE_NAME"))
                            || (schema != null && !schema.equals(columns.getString("TABLE_SCHEM")))) {
                        continue;
                    }
                    if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                        return columns.getInt("COLUMN_SIZE");
                    }
                }
            }
        }
        return -1;
    }

    /**
     * TEMPORARY one-off migration check: report whether any of the {@link #NARROW_COLUMNS} still has
     * the width it was created with. Remove this method, {@link #columnSize}, {@link
     * #widenNarrowColumns()}, {@link NarrowColumn}, {@link #NARROW_COLUMNS} and their call in {@link
     * #ensureSchema} once the shared database has been migrated - Tia otherwise has no migrations
     * (see the class javadoc).
     *
     * <p>Reads JDBC metadata on the caller's connection, like {@link
     * #hasGroupSuiteFlagColumns(Connection)}, so an already-migrated schema costs one metadata read
     * per column and opens no connection. A widened column reports a larger size on both H2 and
     * Postgres (an unbounded one far larger), so only the old width matches.
     *
     * @param connection the caller's connection, with the per-branch schema selected
     * @return true when at least one column is still at its old width
     * @throws SQLException if a metadata read fails
     */
    private static boolean hasNarrowColumn(Connection connection) throws SQLException {
        for (NarrowColumn narrow : NARROW_COLUMNS) {
            if (narrow.isAtLegacyWidth(connection)) {
                return true;
            }
        }
        return false;
    }

    /**
     * TEMPORARY one-off migration: widen each of the {@link #NARROW_COLUMNS} still at the width it
     * was created with:
     * <ul>
     *   <li>{@code trigger_name} on {@code tia_test_run_history_trigger} and {@code
     *   tia_distributed_run_trigger}, from {@code VARCHAR(1024)} to unbounded. A {@code
     *   SOURCE_METHOD} trigger's name is a full method descriptor, which a high-arity constructor
     *   can take past 1024 characters, failing the plan step's trigger write.</li>
     *   <li>{@code tia_test_suites_failed.test_suite_name}, from {@code VARCHAR(255)} to {@code
     *   VARCHAR(500)}, the width of every other suite-name column, so a failed suite whose name is
     *   stored elsewhere can be stored here too.</li>
     *   <li>{@code tia_library.source_dirs_csv}, from {@code VARCHAR(2000)} to unbounded, since a
     *   library with many modules lists more absolute paths than 2000 characters hold.</li>
     * </ul>
     * See {@link #hasNarrowColumn(Connection)} for when to remove it.
     *
     * <p>{@code SET DATA TYPE} is accepted by both H2 and Postgres, keeps the column's {@code NOT
     * NULL} and primary key, and on Postgres widening a varchar doesn't rewrite the table. Each
     * column's width is checked again on this connection and only a column still at its old width is
     * altered, so a column another JVM already widened is left alone; re-running the statement on a
     * widened column would change nothing anyway, so two JVMs migrating the same schema at once is
     * harmless. Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction.
     *
     * @throws TiaPersistenceException if a metadata read or a statement fails
     */
    private void widenNarrowColumns() {
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            for (NarrowColumn narrow : NARROW_COLUMNS) {
                if (narrow.isAtLegacyWidth(connection)) {
                    log.info("Widening {}.{} to {} at {}", narrow.table, narrow.column, narrow.widenedType, jdbcUrl);
                    statement.execute("ALTER TABLE " + narrow.table + " ALTER COLUMN " + narrow.column
                            + " SET DATA TYPE " + narrow.widenedType);
                }
            }
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * TEMPORARY: a varchar column created narrower than the schema now declares it, for {@link
     * #widenNarrowColumns()}. Remove with it.
     */
    private static final class NarrowColumn {
        private final String table;
        private final String column;
        private final int legacyWidth;
        private final String widenedType;

        /**
         * Describe one column to widen.
         *
         * @param table the table holding the column
         * @param column the column name
         * @param legacyWidth the width the column was created with
         * @param widenedType the SQL type it is widened to, as the current DDL declares it
         */
        NarrowColumn(String table, String column, int legacyWidth, String widenedType) {
            this.table = table;
            this.column = column;
            this.legacyWidth = legacyWidth;
            this.widenedType = widenedType;
        }

        /**
         * Report whether the column still has the width it was created with.
         *
         * @param connection a connection with the per-branch schema selected
         * @return true when the column exists and its declared size is the old width
         * @throws SQLException if the metadata read fails
         */
        boolean isAtLegacyWidth(Connection connection) throws SQLException {
            return columnSize(connection, table, column) == legacyWidth;
        }
    }

    /**
     * TEMPORARY one-off migration: drop the {@code actual_duration_ms}, {@code suites_ran}, {@code
     * suites_failed} and {@code suites_duration_ms} columns from a {@code tia_distributed_run_group}
     * table created while a group's figures were stored on its row. They are now derived from the
     * runner JVMs' contributions in {@code tia_test_run_jvm}. Remove this method, {@link
     * #hasColumn}, the {@code COL_ACTUAL_DURATION_MS} and {@code COL_SUITES_DURATION_MS} constants
     * and the call in {@link #ensureSchema} once the shared database has been migrated - Tia
     * otherwise has no migrations (see the class javadoc).
     *
     * <p>Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction. {@code DROP COLUMN IF EXISTS} makes two
     * runners migrating the same schema at once harmless.
     *
     * @throws TiaPersistenceException if a statement fails
     */
    private void dropGroupCounterColumns() {
        log.info("Dropping the stored figure columns from {} at {}", TABLE_TIA_DISTRIBUTED_RUN_GROUP, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            for (String column : new String[]{COL_ACTUAL_DURATION_MS, COL_SUITES_RAN, COL_SUITES_FAILED,
                    COL_SUITES_DURATION_MS}) {
                statement.execute("ALTER TABLE " + TABLE_TIA_DISTRIBUTED_RUN_GROUP + " DROP COLUMN IF EXISTS "
                        + column);
            }
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * TEMPORARY one-off migration: add the {@code updates_mapping} column to a {@code
     * tia_distributed_run} table created before it existed, and the {@code run_id} index on {@code
     * tia_distributed_run_trigger} that the run-scoped retention delete relies on. Existing rows
     * default to TRUE - a mapping-owning run - so the next primary plan deletes them exactly as the
     * old wholesale clear did. Remove this method and its call in {@link #ensureSchema} once the
     * shared database has been migrated - Tia otherwise has no migrations (see the class javadoc).
     *
     * <p>Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction. {@code IF NOT EXISTS} makes two runners
     * migrating the same schema at once harmless.
     *
     * @throws TiaPersistenceException if a statement fails
     */
    private void addUpdatesMappingColumn() {
        log.info("Adding the {} column to {} at {}", COL_UPDATES_MAPPING, TABLE_TIA_DISTRIBUTED_RUN, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + TABLE_TIA_DISTRIBUTED_RUN + " ADD COLUMN IF NOT EXISTS "
                    + COL_UPDATES_MAPPING + " BOOLEAN DEFAULT TRUE NOT NULL");
            statement.execute(buildCreateDistributedRunTriggerRunIdIndexSql());
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * TEMPORARY one-off migration: add the {@code num_test_support_dependants} column to a {@code
     * tia_test_run_history} and {@code tia_distributed_run_selection} table created before it
     * existed. Nullable with no default, like the other selection counters, so existing rows read
     * back as "not recorded". See {@link #hasTestSupportCounterColumns(Connection)} for when to
     * remove it.
     *
     * <p>Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction. {@code ADD COLUMN IF NOT EXISTS} makes two
     * runners migrating the same schema at once harmless.
     *
     * @throws TiaPersistenceException if either statement fails
     */
    private void addTestSupportCounterColumns() {
        log.info("Adding the {} column to {} and {} at {}", COL_NUM_TEST_SUPPORT_DEPENDANTS,
                TABLE_TIA_TEST_RUN_HISTORY, TABLE_TIA_DISTRIBUTED_RUN_SELECTION, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + TABLE_TIA_TEST_RUN_HISTORY
                    + " ADD COLUMN IF NOT EXISTS " + COL_NUM_TEST_SUPPORT_DEPENDANTS + " INT");
            statement.execute("ALTER TABLE " + TABLE_TIA_DISTRIBUTED_RUN_SELECTION
                    + " ADD COLUMN IF NOT EXISTS " + COL_NUM_TEST_SUPPORT_DEPENDANTS + " INT");
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * TEMPORARY one-off migration: add the {@code observed} and {@code unrunnable} columns to a
     * {@code tia_distributed_run_group_suite} table created before they existed. See {@link
     * #hasGroupSuiteFlagColumns(Connection)} for when to remove it.
     *
     * <p>Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction. {@code ADD COLUMN IF NOT EXISTS} makes two
     * runners migrating the same schema at once harmless.
     *
     * @throws TiaPersistenceException if either statement fails
     */
    private void addGroupSuiteFlagColumns() {
        log.info("Adding the {} and {} columns to {} at {}", COL_OBSERVED, COL_UNRUNNABLE,
                TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE
                    + " ADD COLUMN IF NOT EXISTS " + COL_OBSERVED + " BOOLEAN DEFAULT FALSE NOT NULL");
            statement.execute("ALTER TABLE " + TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE
                    + " ADD COLUMN IF NOT EXISTS " + COL_UNRUNNABLE + " BOOLEAN DEFAULT FALSE NOT NULL");
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * Create every Tia table and index on a database that has none yet, over a fresh connection.
     * Every statement is {@code IF NOT EXISTS}, so re-running it over a partly created database
     * is harmless. All statements are batched onto one
     * {@link Statement} and sent with a single {@code executeBatch} call to keep a server-mode or
     * Postgres bootstrap to one wire round trip.
     *
     * @throws TiaPersistenceException if any DDL statement fails
     */
    private void createTiaDB(){
        log.info("Creating the Tia DB");
        String createCoreTableSql = "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_CORE + " (" +
                COL_COMMIT_VALUE + " VARCHAR(255) PRIMARY KEY, " +
                COL_BRANCH + " VARCHAR(255), " +
                COL_LAST_UPDATED + " TIMESTAMP WITH TIME ZONE, " +
                COL_NUM_RUNS + " BIGINT, " +
                COL_AVG_RUN_TIME + " BIGINT, " +
                COL_NUM_SUCCESS_RUNS + " BIGINT," +
                COL_NUM_FAIL_RUNS + " BIGINT, " +
                COL_ALL_TESTS_RUN_TIME + " BIGINT DEFAULT 0, " +
                COL_NUM_ALL_TESTS_RUNS + " BIGINT DEFAULT 0, " +
                COL_FIXED_OVERHEAD_MS + " BIGINT DEFAULT 0, " +
                COL_CAPTURE_OVERHEAD_PER_SUITE_MS + " BIGINT DEFAULT 0, " +
                COL_NUM_OVERHEAD_MEASUREMENTS + " BIGINT DEFAULT 0)";

        // Same width as tia_test_suite.name and every other suite-name column, so any suite Tia
        // tracks can be recorded as failed.
        String createTestSuitesFailedTableSql ="CREATE TABLE IF NOT EXISTS " + TABLE_TIA_TEST_SUITES_FAILED + " " +
                "(" + COL_TEST_SUITE_NAME + " VARCHAR(500) PRIMARY KEY)";

        // method_name is declared unbounded (VARCHAR with no length) because it stores a method's
        // full descriptor including its complete parameter-type list, which can exceed any fixed
        // width for high-arity methods and constructors.
        String createSourceMethodTableSql = "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_SOURCE_METHOD + " " +
                "(" + COL_ID + " INT PRIMARY KEY, " +
                COL_METHOD_NAME + " VARCHAR, " +
                COL_LINE_NUMBER_START + " INT, " +
                COL_LINE_NUMBER_END + " INT, " +
                COL_LINE_RANGES + " VARCHAR, " +
                COL_EXECUTED_RUN_COUNT + " BIGINT DEFAULT 0, " +
                COL_TRIGGERED_RUN_COUNT + " BIGINT DEFAULT 0)";

        String createTestSuiteTableSql = "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_TEST_SUITE + " " +
                "(" + COL_ID + " " + dialect.identityColumnDefinition() + ", " +
                COL_NAME + " VARCHAR(500), " +
                COL_SOURCE_FILENAME + " VARCHAR(500), " +
                COL_NUM_RUNS + " BIGINT, " +
                COL_AVG_RUN_TIME + " BIGINT, " +
                COL_NUM_SUCCESS_RUNS + " BIGINT, " +
                COL_NUM_FAIL_RUNS + " BIGINT, " +
                COL_DEVELOPER_DISABLED + " BOOLEAN DEFAULT FALSE, " +
                COL_UNSEALED + " BOOLEAN DEFAULT FALSE)";

        // Unique index on tia_test_suite.name. This is the conflict target for the suite upsert
        // (H2 MERGE ... KEY(name) / Postgres INSERT ... ON CONFLICT (name)). Postgres requires the
        // ON CONFLICT target to be backed by a real unique constraint or index, so the constraint
        // MUST sit on name.
        String createTestSuiteNameIndexSql = "CREATE UNIQUE INDEX IF NOT EXISTS " + TABLE_TIA_TEST_SUITE + "_" + COL_NAME + "_idx ON " +
                TABLE_TIA_TEST_SUITE + " (" + COL_NAME + ")";

        String createSourceClassTableSql = "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_SOURCE_CLASS + " " +
                "(" + COL_ID + " " + dialect.identityColumnDefinition() + ", " +
                COL_TIA_TEST_SUITE_ID + " BIGINT, " +
                COL_SOURCE_FILENAME + " VARCHAR(500))";

        // Index on tia_source_class.tia_test_suite_id is essential for the suite-scoped
        // "DELETE FROM tia_source_class WHERE tia_test_suite_id = ?" run on every suite persist:
        // without it, each delete is a full scan of all tia_source_class rows - observed at ~30%
        // of CPU on a 940K-row tia_source_class table.
        String createSourceClassTestSuiteIndexSql = buildCreateSourceClassTestSuiteIndexSql();

        String createSourceClassMethodTableSql = "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_SOURCE_CLASS_METHOD +
                " (" + COL_TIA_SOURCE_CLASS_ID + " BIGINT, " +
                COL_TIA_SOURCE_METHOD_ID + " INT, " +
                "PRIMARY KEY (" + COL_TIA_SOURCE_CLASS_ID + ", " + COL_TIA_SOURCE_METHOD_ID + "))";

        // Indexes backing the targeted select-tests queries (changed-files-to-tracked-methods
        // filename lookup and methods-to-covering-suites method-id lookup).
        String createSourceClassFilenameIndexSql = buildCreateSourceClassFilenameIndexSql();
        String createSourceClassMethodMethodIdIndexSql = buildCreateSourceClassMethodMethodIdIndexSql();

        String createLibraryTableSql = buildCreateLibraryTableSql();
        String createPendingLibraryMethodTableSql = buildCreatePendingLibraryImpactedMethodTableSql();
        String createPendingLibraryForcedSelectionTableSql = buildCreatePendingLibraryForcedSelectionTableSql();
        String createLibraryPublishTableSql = buildCreateLibraryPublishTableSql();
        String createTestRunHistoryTableSql = buildCreateTestRunHistoryTableSql();
        String createTestRunHistoryIndexSql = buildCreateTestRunHistoryIndexSql();
        String createIdBlockTableSql = buildCreateIdBlockTableSql();

        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.addBatch(createCoreTableSql);
            statement.addBatch(createSourceMethodTableSql);
            statement.addBatch(createTestSuitesFailedTableSql);
            statement.addBatch(createTestSuiteTableSql);
            statement.addBatch(createTestSuiteNameIndexSql);
            statement.addBatch(createSourceClassTableSql);
            statement.addBatch(createSourceClassTestSuiteIndexSql);
            statement.addBatch(createSourceClassMethodTableSql);
            statement.addBatch(createSourceClassFilenameIndexSql);
            statement.addBatch(createSourceClassMethodMethodIdIndexSql);
            statement.addBatch(createIdBlockTableSql);
            statement.addBatch(createLibraryTableSql);
            statement.addBatch(createPendingLibraryMethodTableSql);
            statement.addBatch(createPendingLibraryForcedSelectionTableSql);
            statement.addBatch(createLibraryPublishTableSql);
            statement.addBatch(createTestRunHistoryTableSql);
            statement.addBatch(createTestRunHistoryIndexSql);
            statement.addBatch(buildCreateTestRunHistoryTriggerTableSql());
            statement.addBatch(buildCreateTestRunTableSql());
            statement.addBatch(buildCreateTestRunJvmTableSql());
            statement.addBatch(buildCreateTestRunJvmGroupIndexSql());
            statement.addBatch(buildCreateDistributedRunTableSql());
            statement.addBatch(buildCreateDistributedRunGroupTableSql());
            statement.addBatch(buildCreateDistributedRunGroupSuiteTableSql());
            statement.addBatch(buildCreateDistributedRunMethodStageTableSql());
            statement.addBatch(buildCreateDistributedRunCoveredMethodTableSql());
            statement.addBatch(buildCreateDistributedRunGroupStatusIndexSql());
            statement.addBatch(buildCreateDistributedRunSelectionTableSql());
            statement.addBatch(buildCreateDistributedRunTriggerTableSql());
            statement.addBatch(buildCreateDistributedRunTriggerRunIdIndexSql());
            statement.executeBatch();
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
        log.info("Finished creating the Tia DB");
    }

    /**
     * Give a newly created Tia DB the access other roles have on the existing Tia schemas, so a
     * restricted user granted access on one branch's schema - one that reads the mapping and writes
     * only run history - can use a new branch's schema without a DBA. The statements come from
     * {@link SqlDialect#siblingSchemaGrantStatements}; a vendor with nothing to copy returns none.
     * See the "Read-only DB user for local runs" chapter in {@code WIKI.md}.
     *
     * <p>A failure is logged at WARN and swallowed: this is the mapping build, and its run must not
     * fail because another user's access couldn't be copied. The WARN says what to grant by hand.
     *
     * @param connection the connection the DB was created on, pinned to the new schema
     */
    private void copySiblingSchemaGrants(Connection connection) {
        String schema = null;
        try {
            schema = connection.getSchema();
            if (schema == null || schema.trim().isEmpty()) {
                return;
            }
            List<String> grants = dialect.siblingSchemaGrantStatements(connection, schema,
                    BranchSchema.SCHEMA_PREFIX);
            if (grants.isEmpty()) {
                return;
            }
            try (Connection grantConnection = connections.get();
                 Statement statement = grantConnection.createStatement()) {
                for (String grant : grants) {
                    log.debug("Copying a grant onto schema '{}': {}", schema, grant);
                    statement.execute(grant);
                }
            }
            log.info("Gave the new Tia schema '{}' the {} grant(s) the existing Tia schemas give other "
                    + "roles.", schema, grants.size());
        } catch (SQLException | TiaPersistenceException e) {
            log.warn("Could not copy the existing Tia schemas' grants onto the new schema '{}' at {}. A "
                    + "restricted DB user (for example one used by runs that don't update the mapping) "
                    + "needs its access granted on it by hand.", schema, jdbcUrl, e);
        }
    }

    /**
     * Run one TEMPORARY migration, or refuse it when this schema manager doesn't manage the schema.
     * A run that doesn't update the mapping may use a DB user with no DDL rights, so instead of
     * failing on a raw permission error it stops with a message naming the build that can migrate.
     *
     * @param connection the connection the migration check ran on, for the schema name
     * @param description what the migration does, for the error message
     * @param migration the migration to run
     * @throws SQLException if reading the connection's schema fails
     * @throws TiaPersistenceException if this schema manager doesn't manage the schema
     */
    private void migrate(Connection connection, String description, Runnable migration) throws SQLException {
        if (!managesSchema) {
            throw new TiaPersistenceException(pendingMigrationMessage(connection.getSchema(), jdbcUrl,
                    description));
        }
        migration.run();
    }

    /**
     * Build the error shown when a run that doesn't update the mapping finds no Tia DB to read.
     *
     * @param schema the schema the run looked in
     * @param jdbcUrl the database URL
     * @return the actionable, user-facing error message
     */
    static String missingDbMessage(String schema, String jdbcUrl) {
        return "The Tia DB doesn't exist in schema '" + schema + "' at " + jdbcUrl + ". A run that "
                + "doesn't update the mapping (tiaUpdateDBMapping=false, Gradle: updateDBMapping = false) "
                + "doesn't create it. Run Tia with tiaUpdateDBMapping=true first (normally the CI "
                + "build) to create the DB and build the mapping.";
    }

    /**
     * Build the error shown when a run that doesn't update the mapping finds the Tia DB needs a
     * migration for this version of Tia.
     *
     * @param schema the schema that needs migrating
     * @param jdbcUrl the database URL
     * @param description what the pending migration does
     * @return the actionable, user-facing error message
     */
    static String pendingMigrationMessage(String schema, String jdbcUrl, String description) {
        return "The Tia DB in schema '" + schema + "' at " + jdbcUrl + " needs updating for this "
                + "version of Tia (" + description + "). A run that doesn't update the mapping "
                + "(tiaUpdateDBMapping=false, Gradle: updateDBMapping = false) doesn't change the DB "
                + "schema. Run Tia with tiaUpdateDBMapping=true using this version first (normally "
                + "the CI build).";
    }

    /**
     * Check whether the Tia DB exists, using the {@code tia_core} table as its marker.
     *
     * @param connection the open connection to query metadata on
     * @return true if the Tia tables have been created
     * @throws SQLException if metadata access fails
     */
    private boolean checkTiaDBExists(Connection connection) throws SQLException {
        return checkTableExists(connection, TABLE_TIA_CORE);
    }

    /**
     * Check whether a table exists, delegating to the dialect so vendor identifier case-folding is
     * handled correctly (H2 folds unquoted names to upper case; other vendors differ).
     *
     * @param connection the open connection to query metadata on
     * @param tableName the unquoted table name as written in the DDL
     * @return true if the table exists
     * @throws SQLException if metadata access fails
     */
    boolean checkTableExists(Connection connection, String tableName) throws SQLException {
        return dialect.tableExists(connection, tableName);
    }

    /**
     * DDL for the index on {@code tia_source_class.tia_test_suite_id}. Backs the suite-scoped
     * {@code DELETE FROM tia_source_class WHERE tia_test_suite_id = ?} run on every suite persist,
     * which would otherwise scan every source-class row.
     *
     * @return the {@code CREATE INDEX IF NOT EXISTS} statement for the suite-id index
     */
    private static String buildCreateSourceClassTestSuiteIndexSql() {
        return "CREATE INDEX IF NOT EXISTS " + COL_TIA_TEST_SUITE_ID + "_idx ON "
                + TABLE_TIA_SOURCE_CLASS + " (" + COL_TIA_TEST_SUITE_ID + ")";
    }

    /**
     * DDL for the index on {@code tia_source_class.source_filename}. Backs the targeted
     * select-tests query that resolves changed source files to their tracked methods
     * (the changed-files-to-tracked-methods lookup) - without it the filename {@code IN} predicate scans every source-class row.
     * Named with the {@code idx_} prefix to keep it distinct from the other schema-global H2 index
     * names ({@code source_filename} is also a column on {@code tia_source_class}).
     *
     * @return the {@code CREATE INDEX IF NOT EXISTS} statement for the filename index
     */
    private static String buildCreateSourceClassFilenameIndexSql() {
        return "CREATE INDEX IF NOT EXISTS idx_source_class_filename ON "
                + TABLE_TIA_SOURCE_CLASS + " (" + COL_SOURCE_FILENAME + ")";
    }

    /**
     * DDL for the index on {@code tia_source_class_method.tia_source_method_id}. Backs the
     * targeted select-tests query that resolves impacted method ids to their covering test
     * suites (the methods-to-covering-suites lookup). The table's composite primary key leads with
     * {@code tia_source_class_id}, so a method-id-leading lookup cannot use it.
     *
     * @return the {@code CREATE INDEX IF NOT EXISTS} statement for the method-id index
     */
    private static String buildCreateSourceClassMethodMethodIdIndexSql() {
        return "CREATE INDEX IF NOT EXISTS idx_source_class_method_method_id ON "
                + TABLE_TIA_SOURCE_CLASS_METHOD + " (" + COL_TIA_SOURCE_METHOD_ID + ")";
    }

    /**
     * Build the DDL for the {@code tia_id_block} table. It holds one row per application-assigned
     * id space, recording the next unallocated value, so concurrent writers can reserve disjoint
     * id blocks instead of each reading {@code MAX(id)} and colliding.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the id-block table
     */
    private String buildCreateIdBlockTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_ID_BLOCK + " ("
                + COL_BLOCK_NAME + " VARCHAR(100) PRIMARY KEY, "
                + COL_NEXT_VALUE + " BIGINT NOT NULL)";
    }

    /**
     * Build the DDL for the {@code tia_library} table.
     */
    private String buildCreateLibraryTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_LIBRARY + " ("
                + COL_GROUP_ARTIFACT + " VARCHAR(512) PRIMARY KEY, "
                + COL_PROJECT_DIR + " VARCHAR(1000), "
                // Unbounded: a CSV of absolute paths, one per source directory of the library's
                // modules, has no natural limit.
                + COL_SOURCE_DIRS_CSV + " VARCHAR, "
                + COL_MAPPING_BASELINE_COMMIT + " VARCHAR(128), "
                + COL_LAST_APPLIED_SEQ + " BIGINT, "
                + COL_FOLLOWED_LINE + " VARCHAR(2000))";
    }

    /**
     * Build the DDL for the {@code tia_pending_library_impacted_method} table.
     */
    private String buildCreatePendingLibraryImpactedMethodTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_PENDING_LIBRARY_IMPACTED_METHOD + " ("
                + COL_GROUP_ARTIFACT + " VARCHAR(512) NOT NULL, "
                + COL_STAMP_VERSION + " VARCHAR(128) NOT NULL, "
                + COL_PUBLISH_SEQ + " BIGINT NOT NULL, "
                + COL_TIA_SOURCE_METHOD_ID + " INT NOT NULL, "
                + "PRIMARY KEY (" + COL_GROUP_ARTIFACT + ", " + COL_PUBLISH_SEQ + ", " + COL_TIA_SOURCE_METHOD_ID + "), "
                + "FOREIGN KEY (" + COL_GROUP_ARTIFACT + ") REFERENCES " + TABLE_TIA_LIBRARY + "(" + COL_GROUP_ARTIFACT + ") ON DELETE CASCADE)";
    }

    /**
     * Build the DDL for the {@code tia_pending_library_forced_selection} table - one row per
     * (library build, rule, suite-name pattern); RUN_ALL stores a single row with a NULL pattern.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the forced-selection table.
     */
    private String buildCreatePendingLibraryForcedSelectionTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_PENDING_LIBRARY_FORCED_SELECTION + " ("
                + COL_GROUP_ARTIFACT + " VARCHAR(512) NOT NULL, "
                + COL_STAMP_VERSION + " VARCHAR(128) NOT NULL, "
                + COL_PUBLISH_SEQ + " BIGINT NOT NULL, "
                + COL_RULE_NAME + " VARCHAR(256) NOT NULL, "
                + COL_MODE + " VARCHAR(32) NOT NULL, "
                + COL_SUITE_NAME_PATTERN + " VARCHAR(512), "
                + "FOREIGN KEY (" + COL_GROUP_ARTIFACT + ") REFERENCES " + TABLE_TIA_LIBRARY
                + "(" + COL_GROUP_ARTIFACT + ") ON DELETE CASCADE)";
    }

    /**
     * Build the DDL for the {@code tia_library_publish} table - the publish ledger, one row per
     * published build of a tracked library, ordered per library by {@code publish_seq}.
     * See the publish-ledger section of the library publish-time stamping chapter in {@code WIKI.md}.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the publish ledger
     */
    private String buildCreateLibraryPublishTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_LIBRARY_PUBLISH + " ("
                + COL_GROUP_ARTIFACT + " VARCHAR(512) NOT NULL, "
                + COL_PUBLISH_SEQ + " BIGINT NOT NULL, "
                + COL_PUBLISHED_VERSION + " VARCHAR(128) NOT NULL, "
                + COL_JAR_HASH + " VARCHAR(128), "
                + COL_COMMIT_VALUE + " VARCHAR(128), "
                + COL_SOURCE_LINE + " VARCHAR(2000), "
                + COL_STAMP_BASELINE_COMMIT + " VARCHAR(128), "
                + COL_MODULE_ROOT + " VARCHAR(2000), "
                + COL_PUBLISHED_AT + " BIGINT NOT NULL, "
                + "PRIMARY KEY (" + COL_GROUP_ARTIFACT + ", " + COL_PUBLISH_SEQ + "), "
                + "FOREIGN KEY (" + COL_GROUP_ARTIFACT + ") REFERENCES " + TABLE_TIA_LIBRARY + "(" + COL_GROUP_ARTIFACT + ") ON DELETE CASCADE)";
    }

    /**
     * Build the DDL for the {@code tia_test_run_history} table.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the history table
     */
    private String buildCreateTestRunHistoryTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_TEST_RUN_HISTORY + " ("
                + COL_ID + " VARCHAR(64) NOT NULL PRIMARY KEY, "
                + COL_RUN_TIMESTAMP + " BIGINT NOT NULL, "
                + COL_BRANCH + " VARCHAR(255), "
                + COL_COMMIT_VALUE + " VARCHAR(255), "
                + COL_NUM_SUITES_RAN + " INT, "
                + COL_NUM_SUITES_IGNORED + " INT, "
                + COL_NUM_SUITES_FAILED + " INT, "
                + COL_DURATION_MS + " BIGINT, "
                + COL_UPDATED_DB_MAPPING + " BOOLEAN, "
                + COL_TIME_SAVINGS + " BIGINT DEFAULT 0, "
                + COL_SAVINGS_PERCENT + " INT DEFAULT 0, "
                + COL_WALL_CLOCK_SAVINGS + " BIGINT DEFAULT 0, "
                + COL_WALL_CLOCK_SAVINGS_PERCENT + " INT DEFAULT 0, "
                // Distributed builds only; null on a single-host run.
                + COL_RUN_ID + " VARCHAR(255), "
                + COL_WALL_CLOCK_MS + " BIGINT, "
                + COL_GROUP_COUNT + " INT, "
                + COL_GROUPS_AVAILABLE + " INT, "
                // Where the run came from. Nullable throughout: null means "not known", which is
                // what a run whose hostname would not resolve and a distributed build (no single
                // host ran it) genuinely are.
                + COL_RUN_SOURCE + " VARCHAR(32), "
                + COL_HOST_NAME + " VARCHAR(255), "
                // The selection-breakdown counters. Nullable with no DEFAULT: an all-tests run
                // reads back null - "not recorded" - rather than a made-up zero.
                + COL_NUM_MODIFIED_TEST_FILES + " INT, "
                + COL_NUM_NEW_TEST_FILES + " INT, "
                + COL_NUM_PREVIOUSLY_FAILED + " INT, "
                + COL_NUM_UNSEALED_MAPPING + " INT, "
                + COL_NUM_PENDING_LIBRARY + " INT, "
                + COL_NUM_TEST_SUPPORT_DEPENDANTS + " INT, "
                // True for a retry of failed tests (a Surefire rerun or a Gradle test-retry round),
                // which is credited no savings.
                + COL_RERUN + " BOOLEAN DEFAULT FALSE, "
                // How the run's selection was decided (SELECTIVE, SEED, SELECT_ALL or RESEED).
                + COL_SELECTION_MODE + " VARCHAR(16))";
    }

    /**
     * Build the DDL for the index on {@code tia_test_run_history.run_timestamp}. Backs the
     * default sort by recency in the report read path ({@code ORDER BY run_timestamp DESC}).
     *
     * @return the {@code CREATE INDEX IF NOT EXISTS} statement for the timestamp index
     */
    private String buildCreateTestRunHistoryIndexSql() {
        return "CREATE INDEX IF NOT EXISTS " + IDX_TEST_RUN_HISTORY_TS + " ON "
                + TABLE_TIA_TEST_RUN_HISTORY + " (" + COL_RUN_TIMESTAMP + ")";
    }

    /**
     * Build the DDL for the {@code tia_test_run_history_trigger} table: one row per selection
     * trigger (a changed source method or a fired static rule) attributed to a history row,
     * foreign-keyed to it so the trigger rows are cascade-deleted with their parent.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the trigger table
     */
    private String buildCreateTestRunHistoryTriggerTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_TEST_RUN_HISTORY_TRIGGER + " ("
                + COL_HISTORY_ID + " VARCHAR(64) NOT NULL, "
                + COL_TRIGGER_TYPE + " VARCHAR(16) NOT NULL, "
                // Unbounded, like tia_source_method.method_name: a SOURCE_METHOD trigger's name is
                // the method's full descriptor, which can exceed any fixed width.
                + COL_TRIGGER_NAME + " VARCHAR NOT NULL, "
                + COL_TEST_COUNT + " INT NOT NULL, "
                + "FOREIGN KEY (" + COL_HISTORY_ID + ") REFERENCES " + TABLE_TIA_TEST_RUN_HISTORY
                + "(" + COL_ID + ") ON DELETE CASCADE)";
    }

    /**
     * Build the DDL for the {@code tia_test_run} table: one row per run, single-host or distributed.
     * It is the parent of the run's {@code tia_test_run_jvm} contributions and the row every JVM of
     * the run locks while it rebuilds the run's history rows. See the "Test run history" chapter in
     * {@code WIKI.md}.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the run table
     */
    private static String buildCreateTestRunTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_TEST_RUN + " ("
                + COL_ID + " VARCHAR(255) NOT NULL PRIMARY KEY, "
                + COL_START_MS + " BIGINT NOT NULL, "
                // Set by a mapping JVM whose coverage collection failed, so no other JVM of the run
                // persists and the run is never sealed - see the "Persist flow and crash safety"
                // chapter in WIKI.md. Null on every other run.
                + COL_COVERAGE_FAILURE + " VARCHAR(" + COVERAGE_FAILURE_MAX_LENGTH + "))";
    }

    /**
     * TEMPORARY one-off migration: add the {@code coverage_failure} column to a {@code tia_test_run}
     * table created before it existed. Nullable with no default, so existing runs read back as
     * having had no coverage failure. Remove this method and its call in {@link #ensureSchema} once
     * the shared database has been migrated - Tia otherwise has no migrations (see the class
     * javadoc).
     *
     * <p>Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction. {@code IF NOT EXISTS} makes two JVMs
     * migrating the same schema at once harmless.
     *
     * @throws TiaPersistenceException if the statement fails
     */
    private void addCoverageFailureColumn() {
        log.info("Adding the {} column to {} at {}", COL_COVERAGE_FAILURE, TABLE_TIA_TEST_RUN, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + TABLE_TIA_TEST_RUN + " ADD COLUMN IF NOT EXISTS "
                    + COL_COVERAGE_FAILURE + " VARCHAR(" + COVERAGE_FAILURE_MAX_LENGTH + ")");
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * TEMPORARY one-off migration: add the {@code followed_line} column to a {@code tia_library}
     * table and the {@code source_line} column to a {@code tia_library_publish} table created
     * before they existed. Existing rows get NULL, which matches any line, so existing ledgers and
     * pending stamps keep draining as before. Remove this method and its call in {@link
     * #ensureSchema} once the shared database has been migrated - Tia otherwise has no migrations
     * (see the class javadoc).
     *
     * <p>{@code source_line} is added last because it is the column {@link #ensureSchema} checks:
     * a migration interrupted between the two statements is found incomplete and run again.
     * Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction. {@code IF NOT EXISTS} makes two JVMs
     * migrating the same schema at once harmless.
     *
     * @throws TiaPersistenceException if a statement fails
     */
    private void addLibraryLineColumns() {
        log.info("Adding the {} column to {} and the {} column to {} at {}", COL_FOLLOWED_LINE,
                TABLE_TIA_LIBRARY, COL_SOURCE_LINE, TABLE_TIA_LIBRARY_PUBLISH, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + TABLE_TIA_LIBRARY + " ADD COLUMN IF NOT EXISTS "
                    + COL_FOLLOWED_LINE + " VARCHAR(2000)");
            statement.execute("ALTER TABLE " + TABLE_TIA_LIBRARY_PUBLISH + " ADD COLUMN IF NOT EXISTS "
                    + COL_SOURCE_LINE + " VARCHAR(2000)");
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * TEMPORARY one-off migration: add the {@code stamp_baseline_commit} and {@code module_root}
     * columns to a {@code tia_library_publish} table created before they existed. Existing rows get
     * NULL, so no earlier publish's stamp is trusted on a line switch (those switches select every
     * suite, as before) and no earlier publish can relocate a release's forced-selection window
     * (it falls back to the changelist range, as before).
     * Remove this method and its call in {@link #ensureSchema} once the shared database has been
     * migrated - Tia otherwise has no migrations (see the class javadoc).
     *
     * <p>Runs on a fresh connection, like {@link #createTiaDB()}, so the DDL (which H2 commits
     * implicitly) never touches a caller's transaction. {@code IF NOT EXISTS} makes two JVMs
     * migrating the same schema at once harmless.
     *
     * @throws TiaPersistenceException if the statement fails
     */
    private void addReleaseLineColumns() {
        log.info("Adding the {} and {} columns to {} at {}", COL_STAMP_BASELINE_COMMIT, COL_MODULE_ROOT,
                TABLE_TIA_LIBRARY_PUBLISH, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + TABLE_TIA_LIBRARY_PUBLISH + " ADD COLUMN IF NOT EXISTS "
                    + COL_STAMP_BASELINE_COMMIT + " VARCHAR(128)");
            statement.execute("ALTER TABLE " + TABLE_TIA_LIBRARY_PUBLISH + " ADD COLUMN IF NOT EXISTS "
                    + COL_MODULE_ROOT + " VARCHAR(2000)");
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * Build the DDL for the {@code tia_test_run_jvm} table: one row per (run, test JVM, attempt
     * kind) holding that JVM's running totals. The suite-name columns are unbounded because they list
     * failures, and a rerun's suites, by name.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the contribution table
     */
    private static String buildCreateTestRunJvmTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_TEST_RUN_JVM + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL, "
                + COL_JVM_ID + " VARCHAR(64) NOT NULL, "
                + COL_RERUN + " BOOLEAN NOT NULL, "
                + COL_GROUP_NUMBER + " INT, "
                + COL_SUITES_RAN + " INT NOT NULL, "
                + COL_SUITES_FAILED + " VARCHAR, "
                + COL_RERUN_SUITES + " VARCHAR, "
                + COL_TEST_TIME_MS + " BIGINT NOT NULL, "
                + COL_SUITES_TIME_MS + " BIGINT NOT NULL, "
                + COL_FIRST_START_MS + " BIGINT NOT NULL, "
                + COL_LAST_END_MS + " BIGINT NOT NULL, "
                + "PRIMARY KEY (" + COL_RUN_ID + ", " + COL_JVM_ID + ", " + COL_RERUN + "), "
                + "FOREIGN KEY (" + COL_RUN_ID + ") REFERENCES " + TABLE_TIA_TEST_RUN
                + "(" + COL_ID + ") ON DELETE CASCADE)";
    }

    /**
     * Build the DDL for the index backing a distributed group's contribution lookup.
     *
     * @return the {@code CREATE INDEX IF NOT EXISTS} statement for the contribution group index
     */
    private static String buildCreateTestRunJvmGroupIndexSql() {
        return "CREATE INDEX IF NOT EXISTS " + IDX_TEST_RUN_JVM_GROUP + " ON "
                + TABLE_TIA_TEST_RUN_JVM + " (" + COL_RUN_ID + ", " + COL_GROUP_NUMBER + ")";
    }

    /**
     * TEMPORARY one-off migration: create {@code tia_test_run} and {@code tia_test_run_jvm} on a
     * database created before they existed. Remove it and its call in {@link #ensureSchema} once the
     * shared database has them - Tia otherwise has no migrations (see the class javadoc). Runs on a
     * fresh connection, like {@link #createTiaDB()}, and every statement is {@code IF NOT EXISTS}.
     *
     * @throws TiaPersistenceException if a statement fails
     */
    private void addTestRunTables() {
        log.info("Adding the {} and {} tables at {}", TABLE_TIA_TEST_RUN, TABLE_TIA_TEST_RUN_JVM, jdbcUrl);
        try (Connection connection = connections.get();
             Statement statement = connection.createStatement()) {
            statement.execute(buildCreateTestRunTableSql());
            statement.execute(buildCreateTestRunJvmTableSql());
            statement.execute(buildCreateTestRunJvmGroupIndexSql());
        } catch (SQLException e) {
            throw new TiaPersistenceException(e);
        }
    }

    /**
     * Build the DDL for the {@code tia_distributed_run} table, which holds one row per logical
     * distributed build. The row is inserted {@code OPEN} in the same transaction as its groups,
     * so a runner never observes a half-written plan.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the run table
     */
    private String buildCreateDistributedRunTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_DISTRIBUTED_RUN + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL PRIMARY KEY, "
                + COL_BRANCH + " VARCHAR(255) NOT NULL, "
                + COL_COMMIT_VALUE + " VARCHAR(255) NOT NULL, "
                + COL_STATUS + " VARCHAR(16) NOT NULL, "
                + COL_GROUP_COUNT + " INT NOT NULL, "
                + COL_TARGET_RUN_TIME_MS + " BIGINT, "
                + COL_ESTIMATED_TOTAL_MS + " BIGINT NOT NULL, "
                + COL_CREATED_AT + " BIGINT NOT NULL, "
                + COL_SEALED_BY + " VARCHAR(255), "
                + COL_SEALED_AT + " BIGINT, "
                + COL_DRAIN_RESULT + " " + dialect.binaryColumnType() + ", "
                + COL_SELECTION_MODE + " VARCHAR(16) DEFAULT 'SELECTIVE', "
                + COL_GROUPS_AVAILABLE + " INT, "
                + COL_RUN_SOURCE + " VARCHAR(32), "
                // Whether the run owns mapping updates (tiaUpdateDBMapping). Mapping-owning runs
                // supersede each other; the rest are only reaped by age - see the "Concurrent
                // distributed builds" chapter in WIKI.md.
                + COL_UPDATES_MAPPING + " BOOLEAN DEFAULT TRUE NOT NULL)";
    }

    /**
     * Build the DDL for the {@code tia_distributed_run_group} table, one row per runner slice.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the group table
     */
    private String buildCreateDistributedRunGroupTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_DISTRIBUTED_RUN_GROUP + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL, "
                + COL_GROUP_NUMBER + " INT NOT NULL, "
                + COL_STATUS + " VARCHAR(16) NOT NULL, "
                + COL_RUNNER_KEY + " VARCHAR(255), "
                + COL_CLAIMED_AT + " BIGINT, "
                + COL_COMPLETED_AT + " BIGINT, "
                + COL_ESTIMATED_MS + " BIGINT NOT NULL, "
                + COL_SUITES_OBSERVED + " INT DEFAULT 0, "
                + "PRIMARY KEY (" + COL_RUN_ID + ", " + COL_GROUP_NUMBER + "))";
    }

    /**
     * Build the DDL for the {@code tia_distributed_run_group_suite} table, which records which
     * suites belong to which group. Each row also carries two completeness flags: {@code observed},
     * set by the runner's test JVM for each assigned suite it saw finish or skip, and
     * {@code unrunnable}, set at completion for an unobserved suite the compiled test classes prove
     * can never run. See "The completeness guard" in the distributed test runs chapter of
     * {@code WIKI.md}.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the group-suite table
     */
    private String buildCreateDistributedRunGroupSuiteTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL, "
                + COL_GROUP_NUMBER + " INT NOT NULL, "
                + COL_TEST_SUITE_NAME + " VARCHAR(500) NOT NULL, "
                + COL_OBSERVED + " BOOLEAN DEFAULT FALSE NOT NULL, "
                + COL_UNRUNNABLE + " BOOLEAN DEFAULT FALSE NOT NULL, "
                + "PRIMARY KEY (" + COL_RUN_ID + ", " + COL_GROUP_NUMBER + ", " + COL_TEST_SUITE_NAME + "))";
    }

    /**
     * Build the DDL for the {@code tia_distributed_run_method_stage} table. Runners stage their
     * method trackers here so the sealer can write the method catalogue once, after the barrier.
     * The {@code method_name} column is declared unbounded (VARCHAR with no length) because a
     * method descriptor includes its full parameter-type list and can exceed any fixed width for
     * high-arity methods and constructors.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the method staging table
     */
    private String buildCreateDistributedRunMethodStageTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_DISTRIBUTED_RUN_METHOD_STAGE + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL, "
                + COL_ID + " INT NOT NULL, "
                + COL_METHOD_NAME + " VARCHAR, "
                + COL_LINE_NUMBER_START + " INT, "
                + COL_LINE_NUMBER_END + " INT, "
                + COL_LINE_RANGES + " VARCHAR, "
                + "PRIMARY KEY (" + COL_RUN_ID + ", " + COL_ID + "))";
    }

    /**
     * Build the DDL for the {@code tia_distributed_run_covered_method} table. Runners stage the ids
     * of the methods their suites executed here, one row per id per run, so the sealer can count
     * each method's executed runs from the union. See the "Method run stats" chapter in
     * {@code WIKI.md}.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the covered method table
     */
    private String buildCreateDistributedRunCoveredMethodTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_DISTRIBUTED_RUN_COVERED_METHOD + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL, "
                + COL_ID + " INT NOT NULL, "
                + "PRIMARY KEY (" + COL_RUN_ID + ", " + COL_ID + "))";
    }

    /**
     * Build the DDL for the index backing group lookups by status within one run. Both the claim
     * query and the barrier check filter one run's groups by status, and the composite primary
     * key leads with {@code run_id} but has no status component.
     *
     * @return the {@code CREATE INDEX IF NOT EXISTS} statement for the group status index
     */
    private String buildCreateDistributedRunGroupStatusIndexSql() {
        return "CREATE INDEX IF NOT EXISTS " + IDX_DISTRIBUTED_RUN_GROUP_STATUS + " ON "
                + TABLE_TIA_DISTRIBUTED_RUN_GROUP + " (" + COL_RUN_ID + ", " + COL_STATUS + ")";
    }

    /**
     * Build the DDL for the {@code tia_distributed_run_selection} table: one row per distributed
     * run holding the same six scalar selection-source counters {@code
     * tia_test_run_history} stores, staged here by the planner so the sealer can later copy them
     * onto the build's single history row - see the "Run history details" chapter in {@code
     * WIKI.md}.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the selection-counters table
     */
    private String buildCreateDistributedRunSelectionTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_DISTRIBUTED_RUN_SELECTION + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL PRIMARY KEY, "
                + COL_NUM_MODIFIED_TEST_FILES + " INT, "
                + COL_NUM_NEW_TEST_FILES + " INT, "
                + COL_NUM_PREVIOUSLY_FAILED + " INT, "
                + COL_NUM_UNSEALED_MAPPING + " INT, "
                + COL_NUM_PENDING_LIBRARY + " INT, "
                + COL_NUM_TEST_SUPPORT_DEPENDANTS + " INT)";
    }

    /**
     * Build the DDL for the {@code tia_distributed_run_trigger} table: one row per selection
     * trigger staged for a distributed run, mirroring {@code tia_test_run_history_trigger}'s shape
     * but keyed by run id rather than history id, and with no foreign key - the run-id-keyed
     * tables are cleared explicitly by {@link DistributedRunRepository#persistDistributedRunSelectionDetails} and by
     * {@link DistributedRunRepository#persistDistributedRunPlan}'s run-scoped retention delete, not by a cascade.
     *
     * @return the {@code CREATE TABLE IF NOT EXISTS} statement for the selection-trigger table
     */
    private String buildCreateDistributedRunTriggerTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + TABLE_TIA_DISTRIBUTED_RUN_TRIGGER + " ("
                + COL_RUN_ID + " VARCHAR(255) NOT NULL, "
                + COL_TRIGGER_TYPE + " VARCHAR(16) NOT NULL, "
                // Unbounded for the same reason as tia_test_run_history_trigger.trigger_name.
                + COL_TRIGGER_NAME + " VARCHAR NOT NULL, "
                + COL_TRIGGER_METHOD_ID + " INT, "
                + COL_TEST_COUNT + " INT NOT NULL)";
    }

    /**
     * Build the DDL for the index on {@code tia_distributed_run_trigger.run_id}. The table has no
     * key, so without it the plan write's run-scoped delete and the selection-details restage
     * would each scan every trigger row of every run in the schema.
     *
     * @return the {@code CREATE INDEX IF NOT EXISTS} statement for the trigger run id index
     */
    private static String buildCreateDistributedRunTriggerRunIdIndexSql() {
        return "CREATE INDEX IF NOT EXISTS " + IDX_DISTRIBUTED_RUN_TRIGGER_RUN_ID + " ON "
                + TABLE_TIA_DISTRIBUTED_RUN_TRIGGER + " (" + COL_RUN_ID + ")";
    }
}
