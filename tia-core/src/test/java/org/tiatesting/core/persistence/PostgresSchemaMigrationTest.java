package org.tiatesting.core.persistence;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.tiatesting.core.model.LibraryPublish;
import org.tiatesting.core.model.PendingLibraryForcedSelection;
import org.tiatesting.core.model.RunOrigin;
import org.tiatesting.core.model.SelectionMode;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TestRunTrigger;
import org.tiatesting.core.model.TrackedLibrary;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * TEMPORARY: covers the one-off migrations that add the {@code observed} and {@code unrunnable}
 * columns to an existing {@code tia_distributed_run_group_suite} table, and the {@code
 * num_test_support_dependants} column to the history and selection-staging tables, against a real
 * Postgres - and the one that widens the columns created too narrow ({@code trigger_name} on the
 * two trigger tables, the failed-suite name and the library source dirs). Postgres folds
 * identifiers to lower case, unlike H2, so the column metadata checks are exercised on both. Remove
 * each test together with its migration in {@link SchemaManager}.
 *
 * <p>Skipped (not failed) when no Postgres is reachable on {@code localhost:5432}, exactly like
 * {@link PostgresClaimTest}.
 */
class PostgresSchemaMigrationTest {

    private static final String POSTGRES_URL = "jdbc:postgresql://localhost:5432/tiaperf";
    private static final String POSTGRES_USER = "tia";
    private static final String POSTGRES_PASSWORD = "tia";
    private static final String BRANCH = "migration";

    private DataStore postgresStore;

    /**
     * Skip the test when the local Postgres instance is not reachable.
     */
    private static void assumePg() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", 5432), 500);
        } catch (IOException e) {
            assumeTrue(false, "spike Postgres not running");
        }
    }

    /**
     * Run statements on a raw connection with the test branch's schema on the search path.
     *
     * @param sql the statements to run in order
     * @throws SQLException if a statement fails
     */
    private static void executeInBranchSchema(final String... sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO \"" + BranchSchema.schemaName(BRANCH, null) + "\"");
            for (String each : sql) {
                statement.execute(each);
            }
        }
    }

    /**
     * Skip when Postgres is unreachable, then drop the branch schema so the test creates it from
     * scratch.
     *
     * @throws Exception if the guard or the drop fails
     */
    @BeforeEach
    void setUp() throws Exception {
        assumePg();
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP SCHEMA IF EXISTS " + BranchSchema.schemaName(BRANCH, null) + " CASCADE");
        }
    }

    /**
     * Close the datastore the test opened.
     */
    @AfterEach
    void tearDown() {
        if (postgresStore != null) {
            postgresStore.close();
        }
    }

    @Test
    void existingPostgresSchemaMissingTheGroupSuiteFlagsGetsThemAdded() throws Exception {
        // given a schema created by one store, then stripped back to the pre-flag table shape
        DataStore creator = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        creator.getTiaData();
        creator.close();
        executeInBranchSchema(
                "ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE + " DROP COLUMN " + TiaSchema.COL_OBSERVED,
                "ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE + " DROP COLUMN " + TiaSchema.COL_UNRUNNABLE);

        // when a later store makes first contact
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData();

        // then both columns are back
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT " + TiaSchema.COL_OBSERVED + ", "
                     + TiaSchema.COL_UNRUNNABLE + " FROM " + BranchSchema.schemaName(BRANCH, null) + "."
                     + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_GROUP_SUITE)) {
            assertFalse(resultSet.next());
        }
    }

    @Test
    void existingPostgresSchemaMissingTheTestSupportCounterGetsItAdded() throws Exception {
        // given a schema created by one store, then stripped back to the pre-counter table shapes
        DataStore creator = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        creator.getTiaData();
        creator.close();
        executeInBranchSchema(
                "ALTER TABLE " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY + " DROP COLUMN "
                        + TiaSchema.COL_NUM_TEST_SUPPORT_DEPENDANTS,
                "ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_SELECTION + " DROP COLUMN "
                        + TiaSchema.COL_NUM_TEST_SUPPORT_DEPENDANTS);

        // when a later store makes first contact
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData();

        // then the column is back on both tables
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             Statement statement = connection.createStatement()) {
            for (String table : new String[]{TiaSchema.TABLE_TIA_TEST_RUN_HISTORY,
                    TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_SELECTION}) {
                try (ResultSet resultSet = statement.executeQuery("SELECT "
                        + TiaSchema.COL_NUM_TEST_SUPPORT_DEPENDANTS + " FROM "
                        + BranchSchema.schemaName(BRANCH, null) + "." + table)) {
                    assertFalse(resultSet.next());
                }
            }
        }
    }

    @Test
    void existingPostgresSchemaMissingTheCoverageFailureColumnGetsItAdded() throws Exception {
        // given a schema created by one store, then stripped back to the pre-column run table
        DataStore creator = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        creator.getTiaData();
        creator.close();
        executeInBranchSchema(
                "ALTER TABLE " + TiaSchema.TABLE_TIA_TEST_RUN + " DROP COLUMN " + TiaSchema.COL_COVERAGE_FAILURE);

        // when a later store makes first contact and records a failure
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData();
        postgresStore.markTestRunCoverageFailed("run-1", 1000L, "at startup: java.io.IOException: refused");

        // then the column is back and holds it
        assertEquals("at startup: java.io.IOException: refused", postgresStore.readTestRunCoverageFailure("run-1"));
    }

    @Test
    void existingPostgresSchemaMissingTheLibraryLineColumnsGetsThemAdded() throws Exception {
        // given a schema created by one store, then stripped back to the pre-line library tables
        DataStore creator = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        creator.getTiaData();
        creator.close();
        executeInBranchSchema(
                "ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY + " DROP COLUMN " + TiaSchema.COL_FOLLOWED_LINE);
        executeInBranchSchema(
                "ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH + " DROP COLUMN " + TiaSchema.COL_SOURCE_LINE);

        // when a later store makes first contact and records a library following a line and a
        // publish on that line
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData();
        TrackedLibrary library = new TrackedLibrary("com.example:lib", "/projects/lib", null);
        library.setFollowedLine("main");
        postgresStore.persistTrackedLibrary(library);
        LibraryPublish publish = new LibraryPublish("com.example:lib", "1.0", "H1", "c1", 1L);
        publish.setSourceLine("main");
        postgresStore.persistLibraryPublish(publish, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());

        // then both columns are back and hold the lines
        assertEquals("main", postgresStore.readTrackedLibraries().get("com.example:lib").getFollowedLine());
        assertEquals("main", postgresStore.readLibraryPublishes("com.example:lib").get(0).getSourceLine());
    }

    /**
     * A schema whose ledger predates the release line columns gets both added; the existing row has
     * neither value and a new row holds both.
     *
     * @throws Exception if the database work fails
     */
    @Test
    void existingPostgresSchemaMissingTheReleaseLineColumnsGetsThemAdded() throws Exception {
        // given
        DataStore creator = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        creator.getTiaData();
        creator.persistTrackedLibrary(new TrackedLibrary("com.example:lib", "/projects/lib", null));
        creator.persistLibraryPublish(new LibraryPublish("com.example:lib", "1.0", "H1", "c1", 1L),
                Collections.<Integer>emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        creator.close();
        executeInBranchSchema("ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH + " DROP COLUMN "
                + TiaSchema.COL_STAMP_BASELINE_COMMIT);
        executeInBranchSchema("ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY_PUBLISH + " DROP COLUMN "
                + TiaSchema.COL_MODULE_ROOT);

        // when
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData();
        LibraryPublish publish = new LibraryPublish("com.example:lib", "1.1", "H2", "c2", 2L);
        publish.setStampBaselineCommit("c1");
        publish.setModuleRoot("//libs/widget/releases/1.1");
        postgresStore.persistLibraryPublish(publish, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());

        // then
        List<LibraryPublish> ledger = postgresStore.readLibraryPublishes("com.example:lib");
        assertNull(ledger.get(0).getStampBaselineCommit());
        assertNull(ledger.get(0).getModuleRoot());
        assertEquals("c1", ledger.get(1).getStampBaselineCommit());
        assertEquals("//libs/widget/releases/1.1", ledger.get(1).getModuleRoot());
    }

    @Test
    void existingPostgresSchemaWithNarrowFailedSuiteAndSourceDirsColumnsGetsThemWidened() throws Exception {
        // given a schema created by one store, then narrowed back to the old failed-suite and
        // library source-dirs widths
        DataStore creator = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        creator.getTiaData();
        creator.close();
        executeInBranchSchema(
                "ALTER TABLE " + TiaSchema.TABLE_TIA_TEST_SUITES_FAILED + " ALTER COLUMN "
                        + TiaSchema.COL_TEST_SUITE_NAME + " TYPE VARCHAR(255)",
                "ALTER TABLE " + TiaSchema.TABLE_TIA_LIBRARY + " ALTER COLUMN "
                        + TiaSchema.COL_SOURCE_DIRS_CSV + " TYPE VARCHAR(2000)");
        StringBuilder sourceDirs = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sourceDirs.append(i == 0 ? "" : ",").append("/builds/widgets/modules/widgets-module-").append(i)
                    .append("/src/main/java");
        }
        StringBuilder suite = new StringBuilder("com.example.widgets.WidgetAssemblyTest");
        for (int i = 0; i < 12; i++) {
            suite.append("$NestedScenarioGroupNumber").append(i);
        }
        Set<String> failed = Collections.singleton(suite.toString());

        // when a later store makes first contact and records a library with many source dirs and
        // a failed suite with a long nested-class name
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData();
        postgresStore.persistTrackedLibrary(new TrackedLibrary("com.example:lib", "/builds/widgets",
                sourceDirs.toString()));
        postgresStore.persistTestSuitesFailed(Collections.<String>emptySet(), failed);
        postgresStore.persistTestSuitesFailed(Collections.<String>emptySet(), failed);

        // then both values read back in full, and the repeated failed-suite write still finds the
        // name's key
        assertTrue(sourceDirs.length() > 2000);
        assertTrue(suite.length() > 255 && suite.length() <= 500);
        assertEquals(sourceDirs.toString(),
                postgresStore.readTrackedLibraries().get("com.example:lib").getSourceDirsCsv());
        assertEquals(failed, postgresStore.getTestSuitesFailed());
    }

    @Test
    void existingPostgresSchemaWithBoundedTriggerNamesGetsThemWidened() throws Exception {
        // given a schema created by one store, then narrowed back to the old 1024-character
        // trigger_name on both trigger tables
        DataStore creator = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        creator.getTiaData();
        creator.close();
        executeInBranchSchema(
                "ALTER TABLE " + TiaSchema.TABLE_TIA_TEST_RUN_HISTORY_TRIGGER + " ALTER COLUMN "
                        + TiaSchema.COL_TRIGGER_NAME + " TYPE VARCHAR(1024)",
                "ALTER TABLE " + TiaSchema.TABLE_TIA_DISTRIBUTED_RUN_TRIGGER + " ALTER COLUMN "
                        + TiaSchema.COL_TRIGGER_NAME + " TYPE VARCHAR(1024)");
        String longName = LongTriggerNames.highArityConstructorDescriptor();
        List<TestRunTrigger> triggers = Collections.singletonList(
                new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD, longName, 101, 89));
        TestRunSelectionDetails details = new TestRunSelectionDetails(triggers, 0, 0, 0, 0, 0, 0,
                SelectionMode.SELECTIVE);
        TestRunHistoryEntry entry = TestRunHistoryEntry.create(BRANCH, "c1", String.valueOf(1000L), false, 1000L,
                1, 0, 0, 5000L, 5000L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, "host"), details);

        // when a later store makes first contact and writes a trigger with a name over 1024
        // characters to both tables
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData();
        postgresStore.persistDistributedRunSelectionDetails("run-1", details);
        postgresStore.persistTestRunHistoryEntry(entry);
        postgresStore.persistTestRunTriggers(entry.getId(), triggers);

        // then both tables hold the name in full and the columns keep their NOT NULL
        assertTrue(longName.length() > 1024);
        assertEquals(longName, postgresStore.readDistributedRunSelectionDetails("run-1").getTriggers().get(0).getName());
        assertEquals(longName, postgresStore.readTestRunTriggers(entry.getId()).get(0).getName());
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT character_maximum_length, is_nullable"
                     + " FROM information_schema.columns WHERE table_schema = '"
                     + BranchSchema.schemaName(BRANCH, null) + "' AND column_name = '"
                     + TiaSchema.COL_TRIGGER_NAME + "'")) {
            int columnsSeen = 0;
            while (resultSet.next()) {
                columnsSeen++;
                assertNull(resultSet.getObject(1));
                assertEquals("NO", resultSet.getString(2));
            }
            assertEquals(2, columnsSeen);
        }
    }
}
