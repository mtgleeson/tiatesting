package org.tiatesting.core.persistence;

import org.tiatesting.core.model.SelectionMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.library.LibraryImpactDrainResult;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunPlan;
import org.tiatesting.core.model.DistributedRunRetention;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TestRunTrigger;
import org.tiatesting.core.distributed.DistributedRunSealer;
import org.tiatesting.core.distributed.DistributedRunnerContext;
import org.tiatesting.core.model.ClassImpactTracker;
import org.tiatesting.core.model.MethodImpactTracker;
import org.tiatesting.core.model.TestSuiteTracker;
import org.tiatesting.core.model.TiaData;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Execution-coverage test for the distributed-run plan store against a real Postgres. H2 cannot
 * catch a Postgres-only DDL or type error - the binary/uuid handling differs between dialects, and
 * this project has already been bitten once by a constraint that passed on H2 and failed on
 * Postgres (see {@link PostgresPersistTest}). Round-trips a plan, a null {@code targetRunTimeMs},
 * and the run-scoped retention delete that {@link JdbcDataStoreDistributedPlanTest} covers on H2 -
 * primary supersession, concurrent preflight runs kept, abandoned runs reaped - so the same
 * behaviour is proven against Postgres too.
 *
 * <p>Guarded exactly like {@link PostgresPersistTest}: skipped (not failed) when no Postgres is
 * reachable on {@code localhost:5432}, so the normal build stays green without the Postgres
 * harness running. See the pluggable-datastore WIKI chapter.
 */
class PostgresDistributedPlanTest {

    private static final String POSTGRES_URL = "jdbc:postgresql://localhost:5432/tiaperf";
    private static final String POSTGRES_USER = "tia";
    private static final String POSTGRES_PASSWORD = "tia";
    private static final String BRANCH = "main";

    private DataStore postgresStore;

    /**
     * Skip the test (rather than fail it) when the local Postgres instance is not reachable, via
     * a quick raw TCP connect with a short timeout, so the normal build stays green on machines
     * without the Postgres harness running.
     */
    private static void assumePg() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", 5432), 500);
        } catch (IOException e) {
            assumeTrue(false, "spike Postgres not running");
        }
    }

    /**
     * Drop the per-branch schema so each test starts from an empty store and the current DDL is
     * recreated in full on first contact. The whole schema is dropped rather than individual
     * tables because {@code SchemaManager.ensureSchema} creates tables only when {@code tia_core}
     * is absent, so a partial drop would leave the store missing tables.
     *
     * @throws SQLException if the cleanup connection or the drop statement fails
     */
    private static void cleanDistributedTables() throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP SCHEMA IF EXISTS " + BranchSchema.schemaName(BRANCH, null)
                    + " CASCADE");
        }
    }

    /**
     * Skip when Postgres is unreachable, drop the branch schema, and open a fresh
     * Postgres-backed store through the production factory, so each test starts from a clean
     * schema and the current DDL is recreated on first contact.
     *
     * @throws Exception if the connection guard, table cleanup, or store construction fails
     */
    @BeforeEach
    void setUp() throws Exception {
        assumePg();
        cleanDistributedTables();
        postgresStore = DataStoreFactory.fromConfig(null, POSTGRES_URL, POSTGRES_USER, POSTGRES_PASSWORD,
                null, BRANCH, null, true);
        postgresStore.getTiaData(); // bootstrap the core schema on first contact
    }

    /**
     * Close the Postgres datastore opened by the test, releasing its connection.
     */
    @AfterEach
    void tearDown() {
        if (postgresStore != null) {
            postgresStore.close();
        }
    }

    /**
     * Verify that persisting a two-group plan against Postgres round-trips the run, its group
     * count and its run source exactly, and that a group's suite assignment reads back in
     * suite-name order - proving the plan-write transaction and its {@code BYTEA}/varchar columns
     * behave the same on Postgres as they do on H2.
     */
    @Test
    void shouldRoundTripAPlanOnPostgres() {
        // given
        DistributedRun run = DistributedRun.open("pg-run-1", BRANCH, "commit-1", 2, 2, 60000L, 90000L, 1234L, SelectionMode.SELECTIVE, "CI", true);
        Map<Integer, List<String>> suites = new HashMap<>();
        suites.put(0, Arrays.asList("com.example.BTest", "com.example.ATest"));
        suites.put(1, Arrays.asList("com.example.CTest"));
        DistributedRunPlan plan = new DistributedRunPlan(run, Arrays.asList(
                DistributedRunGroup.pending("pg-run-1", 0, 50000L),
                DistributedRunGroup.pending("pg-run-1", 1, 40000L)), suites, null);

        // when
        postgresStore.persistDistributedRunPlan(plan);

        // then
        assertEquals(run, postgresStore.readDistributedRun("pg-run-1"));
        assertEquals(2, postgresStore.readDistributedRunGroups("pg-run-1").size());
        assertEquals(Arrays.asList("com.example.ATest", "com.example.BTest"),
                postgresStore.readDistributedRunGroupSuites("pg-run-1", 0));
    }

    /**
     * Verify that a run planned in static-groups mode (no configured target run time) round-trips
     * a null {@code targetRunTimeMs} on Postgres rather than a coerced zero, since a JDBC
     * nullable-long read that only checked {@code getLong} would silently turn "not configured"
     * into "configured as zero" - and Postgres's JDBC driver handles SQL NULL differently enough
     * from H2's that this is worth proving separately.
     */
    @Test
    void shouldPreserveNullTargetRunTimeOnPostgres() {
        // given
        DistributedRun run = DistributedRun.open("pg-run-2", BRANCH, "commit-1", 1, 1, null, 10L, 7L, SelectionMode.SELECTIVE, null, true);
        Map<Integer, List<String>> suites = new HashMap<>();
        suites.put(0, Arrays.asList("com.example.ATest"));
        postgresStore.persistDistributedRunPlan(new DistributedRunPlan(run,
                Arrays.asList(DistributedRunGroup.pending("pg-run-2", 0, 10L)), suites, null));

        // when
        DistributedRun read = postgresStore.readDistributedRun("pg-run-2");

        // then
        assertNull(read.getTargetRunTimeMs());
    }

    /**
     * Verify that the library-impact drain the plan already performed round-trips through the
     * Postgres {@code BYTEA} column. The drain deletes pending rows and advances sequences before
     * the plan is written and cannot be repeated, so this is the dialect that matters most: a
     * binary bind that worked on H2's {@code BLOB} but not on {@code BYTEA} would lose the cleanup
     * permanently on exactly the databases distributed runs require.
     */
    @Test
    void shouldRoundTripTheDrainResultOnPostgres() {
        // given
        LibraryImpactDrainResult drainResult = new LibraryImpactDrainResult();
        drainResult.addDrainedBatch("com.example:lib", 1L);
        drainResult.addDrainedForcedBatch("com.example:other", 7L);
        drainResult.setAppliedSeq("com.example:lib", 2L);
        DistributedRun run = DistributedRun.open("pg-run-drain", BRANCH, "commit-1", 1, 1, null, 10L, 7L, SelectionMode.SELECTIVE, null, true);
        Map<Integer, List<String>> suites = new HashMap<>();
        suites.put(0, Arrays.asList("com.example.ATest"));

        // when
        postgresStore.persistDistributedRunPlan(new DistributedRunPlan(run,
                Arrays.asList(DistributedRunGroup.pending("pg-run-drain", 0, 10L)), suites, drainResult));
        DistributedRun read = postgresStore.readDistributedRun("pg-run-drain");
        LibraryImpactDrainResult readDrain = postgresStore.readDistributedRunDrainResult("pg-run-drain");

        // then
        assertEquals(run, read);
        assertEquals(1, readDrain.getDrainedBatchKeys().size());
        assertEquals("com.example:lib", readDrain.getDrainedBatchKeys().get(0).getGroupArtifact());
        assertEquals(1, readDrain.getDrainedForcedBatchKeys().size());
        assertEquals(Long.valueOf(2L), readDrain.getAppliedSeqByLibrary().get("com.example:lib"));
    }

    /**
     * Verify that a plan carrying no drain result reads back a null drain result on Postgres rather
     * than an empty instance or a driver error, since binding SQL NULL to a {@code BYTEA} column and
     * reading it back is handled differently enough by the Postgres driver from H2's to be worth
     * proving separately.
     */
    @Test
    void shouldPreserveANullDrainResultOnPostgres() {
        // given
        DistributedRun run = DistributedRun.open("pg-run-nodrain", BRANCH, "commit-1", 1, 1, null, 10L, 7L, SelectionMode.SELECTIVE, null, true);
        Map<Integer, List<String>> suites = new HashMap<>();
        suites.put(0, Arrays.asList("com.example.ATest"));
        postgresStore.persistDistributedRunPlan(new DistributedRunPlan(run,
                Arrays.asList(DistributedRunGroup.pending("pg-run-nodrain", 0, 10L)), suites, null));

        // when
        LibraryImpactDrainResult read = postgresStore.readDistributedRunDrainResult("pg-run-nodrain");

        // then
        assertNull(read);
    }

    /**
     * Verify that writing a second plan on Postgres clears every trace of the first run before
     * inserting the new one, and that only the new run is visible afterwards. Postgres clears the
     * distributed tables with {@code TRUNCATE TABLE} rather than H2's {@code DELETE FROM}; a stray
     * {@code TRUNCATE} that ran outside the persist transaction would still pass this assertion
     * on its own, but would leave the clear un-rollback-able if a later insert failed - both
     * dialects must clear identically inside the same transaction.
     */
    @Test
    void shouldClearThePreviousRunOnPostgres() {
        // given
        Map<Integer, List<String>> suites = new HashMap<>();
        suites.put(0, Arrays.asList("com.example.ATest"));
        postgresStore.persistDistributedRunPlan(new DistributedRunPlan(
                DistributedRun.open("pg-run-3", BRANCH, "commit-1", 1, 1, null, 10L, 7L, SelectionMode.SELECTIVE, null, true),
                Arrays.asList(DistributedRunGroup.pending("pg-run-3", 0, 10L)), suites, null));

        // when
        postgresStore.persistDistributedRunPlan(new DistributedRunPlan(
                DistributedRun.open("pg-run-4", BRANCH, "commit-2", 1, 1, null, 10L, 8L, SelectionMode.SELECTIVE, null, true),
                Arrays.asList(DistributedRunGroup.pending("pg-run-4", 0, 10L)), suites, null));

        // then
        assertNull(postgresStore.readDistributedRun("pg-run-3"));
        assertEquals("pg-run-4", postgresStore.readDistributedRun("pg-run-4").getRunId());
        assertEquals(1, postgresStore.readAllDistributedRuns().size());
    }

    /**
     * A plan with no groups is sealed by the plan step itself. On Postgres that seal must advance
     * the commit and write the build's history row while leaving {@code tia_source_method}
     * untouched - same rows, same line numbers, same run counts - so it takes no
     * {@code TRUNCATE} lock that would block every other reader of the schema.
     */
    @Test
    void shouldSealAZeroGroupPlanWithoutRewritingTheCatalogueOnPostgres() {
        // given - a sealed prior commit, a catalogue every row of which an edge references, and a
        // plan with no groups
        TiaData core = postgresStore.getTiaCore();
        core.setCommitValue("prior-commit");
        core.setLastUpdated(Instant.now());
        postgresStore.persistCoreData(core);

        TestSuiteTracker suite = new TestSuiteTracker("com.example.ATest");
        suite.setClassesImpacted(Collections.singletonList(
                new ClassImpactTracker("com/example/A.java", new HashSet<>(Collections.singleton(101)))));
        postgresStore.persistTestSuites(Collections.singletonMap(suite.getName(), suite));
        MethodImpactTracker stored = new MethodImpactTracker("com/example/A.a.()V", 3, 9);
        stored.setExecutedRunCount(4);
        stored.setTriggeredRunCount(2);
        postgresStore.persistSourceMethods(Collections.singletonMap(101, stored));

        postgresStore.persistDistributedRunPlan(new DistributedRunPlan(
                DistributedRun.open("pg-run-empty", BRANCH, "commit-2", 0, 1, null, 0L, 1234L,
                        SelectionMode.SELECTIVE, "CI", true),
                Collections.emptyList(), Collections.emptyMap(), null));

        // when
        boolean sealed = new DistributedRunSealer(postgresStore,
                DistributedRunnerContext.forPlanner("pg-run-empty")).sealIfElected(true, true, 9000L);

        // then
        assertTrue(sealed);
        assertEquals("commit-2", postgresStore.getTiaCore().getCommitValue());
        assertEquals(1, postgresStore.readTestRunHistory().size());
        Map<Integer, MethodImpactTracker> catalogue = postgresStore.getMethodsTracked();
        assertEquals(Collections.singleton(101), catalogue.keySet());
        assertEquals(3, catalogue.get(101).getLineNumberStart());
        assertEquals(9, catalogue.get(101).getLineNumberEnd());
        assertEquals(4L, catalogue.get(101).getExecutedRunCount());
        assertEquals(2L, catalogue.get(101).getTriggeredRunCount());
    }

    /**
     * Verify on Postgres that a {@code SOURCE_METHOD} trigger whose name is longer than 1024
     * characters - a high-arity constructor's full descriptor - is staged by the plan step and
     * copied onto the build's history row by the seal, in full both times. A zero-group plan is
     * used because the plan step seals it inline, which runs the real sealer without any runner.
     */
    @Test
    void shouldStageAndSealATriggerNameLongerThan1024CharactersOnPostgres() {
        // given a sealed prior commit, a zero-group plan, and its staged breakdown with a long
        // source-method trigger name
        TiaData core = postgresStore.getTiaCore();
        core.setCommitValue("prior-commit");
        core.setLastUpdated(Instant.now());
        postgresStore.persistCoreData(core);
        String longName = LongTriggerNames.highArityConstructorDescriptor();
        TestRunSelectionDetails details = new TestRunSelectionDetails(Collections.singletonList(
                new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD, longName, 101, 89)),
                0, 0, 0, 0, 0, 0, SelectionMode.SELECTIVE);
        postgresStore.persistDistributedRunPlan(new DistributedRunPlan(
                DistributedRun.open("pg-run-long", BRANCH, "commit-2", 0, 1, null, 0L, 1234L,
                        SelectionMode.SELECTIVE, "CI", true),
                Collections.emptyList(), Collections.emptyMap(), null));

        // when
        postgresStore.persistDistributedRunSelectionDetails("pg-run-long", details);
        TestRunSelectionDetails staged = postgresStore.readDistributedRunSelectionDetails("pg-run-long");
        boolean sealed = new DistributedRunSealer(postgresStore,
                DistributedRunnerContext.forPlanner("pg-run-long")).sealIfElected(true, true, 9000L);

        // then the name is staged and recorded on the history row without truncation
        assertTrue(longName.length() > 1024);
        assertEquals(longName, staged.getTriggers().get(0).getName());
        assertTrue(sealed);
        List<TestRunHistoryEntry> history = postgresStore.readTestRunHistory();
        assertEquals(1, history.size());
        List<TestRunTrigger> recorded = postgresStore.readTestRunTriggers(history.get(0).getId());
        assertEquals(1, recorded.size());
        assertEquals(longName, recorded.get(0).getName());
    }

    /**
     * Verify on Postgres that a staging write whose trigger batch fails part way leaves the
     * previously staged breakdown exactly as it was. pgjdbc in autocommit would have committed the
     * deletes, the counters row and the batch entries before the rejected one; the transaction
     * rolls all of them back.
     */
    @Test
    void shouldKeepThePreviousBreakdownWhenAStagingWriteFailsOnPostgres() {
        // given a staged breakdown, and a new one whose second trigger the database rejects
        TestRunSelectionDetails staged = new TestRunSelectionDetails(Collections.singletonList(
                new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD, "com.example.A.foo()V", 777, 5)),
                1, 0, 0, 0, 0, 0, SelectionMode.SELECTIVE);
        postgresStore.persistDistributedRunSelectionDetails("pg-run-1", staged);
        TestRunSelectionDetails rejected = new TestRunSelectionDetails(Arrays.asList(
                new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD, "com.example.B.bar()V", 888, 3),
                new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD, null, 889, 2)),
                7, 7, 0, 7, 7, 7, SelectionMode.SELECTIVE);

        // when
        assertThrows(TiaPersistenceException.class,
                () -> postgresStore.persistDistributedRunSelectionDetails("pg-run-1", rejected));
        TestRunSelectionDetails read = postgresStore.readDistributedRunSelectionDetails("pg-run-1");

        // then
        assertEquals(1, read.getNumModifiedTestFiles());
        assertEquals(1, read.getTriggers().size());
        assertEquals("com.example.A.foo()V", read.getTriggers().get(0).getName());
    }

    /**
     * Build a one-group plan with the given mapping ownership and creation time, so a retention
     * test controls exactly what the rule sees.
     *
     * @param runId the run id
     * @param updatesMapping whether the build owns mapping updates
     * @param createdAtMs the plan's creation time, also the retention rule's "now"
     * @return the plan
     */
    private static DistributedRunPlan planFor(String runId, boolean updatesMapping, long createdAtMs) {
        return new DistributedRunPlan(
                DistributedRun.open(runId, BRANCH, "commit-1", 1, 1, null, 10L, createdAtMs,
                        SelectionMode.SELECTIVE, null, updatesMapping),
                Arrays.asList(DistributedRunGroup.pending(runId, 0, 10L)),
                Collections.singletonMap(0, Arrays.asList("com.example.ATest")), null);
    }

    /**
     * Verify on Postgres that concurrent preflight runs and the primary run all survive each
     * other's plans, while a second primary plan still supersedes the first - the run-scoped
     * {@code DELETE ... WHERE run_id IN (...)} that replaced the wholesale {@code TRUNCATE}.
     */
    @Test
    void shouldKeepConcurrentPreflightRunsAndSupersedeOnlyThePrimaryOnPostgres() {
        // given
        postgresStore.persistDistributedRunPlan(planFor("pg-pre-a", false, 1000L));
        postgresStore.persistDistributedRunPlan(planFor("pg-pre-b", false, 2000L));
        postgresStore.persistDistributedRunPlan(planFor("pg-prim-1", true, 3000L));

        // when
        postgresStore.persistDistributedRunPlan(planFor("pg-prim-2", true, 4000L));

        // then
        assertNull(postgresStore.readDistributedRun("pg-prim-1"));
        assertEquals("pg-pre-a", postgresStore.readDistributedRun("pg-pre-a").getRunId());
        assertEquals(Collections.singletonList("com.example.ATest"),
                postgresStore.readDistributedRunGroupSuites("pg-pre-b", 0));
        assertEquals(3, postgresStore.readAllDistributedRuns().size());
    }

    /**
     * Verify on Postgres that an unsealed preflight run past the abandoned age is reaped by a
     * later plan, rows in every run-scoped table included.
     */
    @Test
    void shouldReapAnAbandonedPreflightRunOnPostgres() {
        // given
        postgresStore.persistDistributedRunPlan(planFor("pg-pre-old", false, 1000L));
        postgresStore.persistDistributedRunSelectionDetails("pg-pre-old", TestRunSelectionDetails.empty());

        // when
        postgresStore.persistDistributedRunPlan(planFor("pg-pre-new", false,
                1001L + DistributedRunRetention.ABANDONED_AGE_MS));

        // then
        assertNull(postgresStore.readDistributedRun("pg-pre-old"));
        assertTrue(postgresStore.readDistributedRunGroups("pg-pre-old").isEmpty());
        assertEquals(1, postgresStore.readAllDistributedRuns().size());
    }
}
