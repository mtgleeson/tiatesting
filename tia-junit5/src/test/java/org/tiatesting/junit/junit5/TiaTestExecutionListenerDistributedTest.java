package org.tiatesting.junit.junit5;

import org.tiatesting.core.testrunner.TestRunIdentity;
import org.tiatesting.core.model.SelectionMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.agent.ForkSystemProperties;
import org.tiatesting.core.distributed.DistributedForkProperties;
import org.tiatesting.core.distributed.DistributedRunCompleter;
import org.tiatesting.core.distributed.DistributedRunnerContext;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunGroupStatus;
import org.tiatesting.core.model.DistributedRunPlan;
import org.tiatesting.core.model.DistributedRunStatus;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.TiaData;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;
import org.tiatesting.core.testrunner.TestSuiteRunnabilityClassifier;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Cover the last link in the JUnit 5 distributed runner: that the run id, runner key and group
 * number the Maven goal forwarded through the fork properties file reach
 * {@code TestRunnerService.persistTestRunData} at the end of the run.
 *
 * <p>This is asserted rather than assumed because the failure it guards against is silent. With no
 * context the listener persists as a single host: it rebuilds the method catalogue from an edge set
 * holding only its own group's suites, drops every method the other groups reach, and stamps the
 * commit as though the whole build were done - so the next build's diff cannot see those methods
 * and the suites covering them stop being selected. No test fails, and the build goes green.
 *
 * <p>Driven against a real embedded-H2 {@link JdbcDataStore}, because what is under test is which
 * rows the persist writes. The two {@code testPlanExecution*} hooks are called with a null test
 * plan: the listener does not read the argument in either, and building a real one would add a
 * launcher to the fixture without testing anything more.
 */
class TiaTestExecutionListenerDistributedTest {

    private static final String BRANCH = "main";
    private static final String PLAN_COMMIT = "commit-1";
    private static final String RUN_ID = "run-1";
    private static final String SUITE = "com.example.ATest";

    private static final String[] MANAGED_PROPERTIES = {
            "tiaEnabled", "tiaUpdateDBMapping", "tiaUpdateDBTestRunHistory",
            "tiaBranch", "tiaCommitValue",
            "tiaSelectedTests", "tiaIgnoredTestSuiteCount",
            ForkSystemProperties.PROP_TEST_CLASSES_DIRS, "test",
            H2ConnectionSettings.PROP_DB_FILE_PATH, H2ConnectionSettings.PROP_DB_URL,
            DistributedForkProperties.PROP_DISTRIBUTED, DistributedForkProperties.PROP_RUN_ID,
            DistributedForkProperties.PROP_RUNNER_KEY, DistributedForkProperties.PROP_GROUP_NUMBER,
            TestRunIdentity.PROP_TEST_RUN_ID, TestRunIdentity.PROP_TEST_RUN_START_MS
    };

    private Map<String, String> savedProperties;
    private JdbcDataStore dataStore;
    private File tempDir;

    /**
     * Save and clear every system property these tests set, create a fresh embedded H2 database in
     * a new temp directory, and point the listener's datastore construction at it. The core row is
     * seeded with a prior commit stamp, as every store a real run persists into already has one.
     *
     * @throws Exception if the temp directory cannot be created or schema bootstrap fails
     */
    @BeforeEach
    void setUp() throws Exception {
        savedProperties = new LinkedHashMap<>();
        for (String key : MANAGED_PROPERTIES) {
            savedProperties.put(key, System.getProperty(key));
            System.clearProperty(key);
        }

        tempDir = File.createTempFile("tia-junit5-distributed-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new JdbcDataStore(new H2Dialect(),
                new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())),
                BranchSchema.schemaName(BRANCH, null), true);
        dataStore.getTiaData();

        TiaData tiaData = dataStore.getTiaCore();
        tiaData.setCommitValue("prior-commit");
        tiaData.setBranch(BRANCH);
        tiaData.setLastUpdated(Instant.now());
        dataStore.persistCoreData(tiaData);

        System.setProperty("tiaEnabled", "true");
        // Written to the fork properties file by the build JVM and republished here by the Tia
        // agent: the listener reads both from system properties rather than from a repository.
        System.setProperty("tiaBranch", BRANCH);
        System.setProperty("tiaCommitValue", PLAN_COMMIT);
        System.setProperty(TestRunIdentity.PROP_TEST_RUN_ID, "run-1");
        System.setProperty(TestRunIdentity.PROP_TEST_RUN_START_MS, "1000");
        System.setProperty(H2ConnectionSettings.PROP_DB_FILE_PATH, tempDir.getAbsolutePath());
        System.setProperty("tiaSelectedTests", SUITE);
    }

    /**
     * Close the datastore so embedded H2 releases its file lock, remove the temp directory, and
     * restore the system properties saved in {@link #setUp()} so these tests leave the JVM as they
     * found it.
     */
    @AfterEach
    void tearDown() {
        if (dataStore != null) {
            dataStore.close();
        }
        if (tempDir != null && tempDir.exists()) {
            File[] files = tempDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    file.delete();
                }
            }
            tempDir.delete();
        }
        for (Map.Entry<String, String> entry : savedProperties.entrySet()) {
            if (entry.getValue() == null) {
                System.clearProperty(entry.getKey());
            } else {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * Persist a single-group run plan, so one runner's completion is enough to finish the build and
     * a test can assert on the seal without standing up a second runner.
     */
    private void persistSingleGroupPlan() {
        persistSingleGroupPlan(SelectionMode.SELECTIVE);
    }

    /**
     * Persist a single-group run plan of a given selection mode. A seed plan is a full run, whose
     * completeness guard is the loosened one.
     *
     * @param selectionMode how the plan's selection was decided
     */
    private void persistSingleGroupPlan(final SelectionMode selectionMode) {
        List<DistributedRunGroup> groups = new ArrayList<>();
        groups.add(DistributedRunGroup.pending(RUN_ID, 0, 1000L));
        Map<Integer, List<String>> suitesByGroup = new HashMap<>();
        suitesByGroup.put(0, Collections.singletonList(SUITE));
        dataStore.persistDistributedRunPlan(new DistributedRunPlan(
                DistributedRun.open(RUN_ID, BRANCH, PLAN_COMMIT, 1, 1, null, 1000L, 5000L, selectionMode, null, true),
                groups, suitesByGroup, null));
    }

    /**
     * Run a mapping fork's lifecycle for a runner whose coverage collection failed, then drive the
     * completion the build tool makes once the fork has exited. The failure is recorded on the
     * shared state up front, standing in for a dump that failed while the suite ran, so no JaCoCo
     * agent is needed; {@code SUITE} is pre-seeded as observed for the reason {@link
     * #runTheListener()} gives.
     *
     * @return whether the completion flipped the group to {@code COMPLETED}
     */
    private boolean runTheListenerWithFailedCoverageAndComplete() {
        System.setProperty(ForkSystemProperties.PROP_UPDATE_DB_MAPPING, "true");
        SharedTestRunData sharedTestRunData = new SharedTestRunData();
        sharedTestRunData.getSuitesObserved().add(SUITE);
        sharedTestRunData.getCoverageCollectionStatus().recordFailure("for the test suite " + SUITE,
                new IOException("Socket closed unexpectedly."));
        TiaTestExecutionListener listener = new TiaTestExecutionListener(sharedTestRunData);
        listener.testPlanExecutionStarted(null);
        listener.testPlanExecutionFinished(null);

        return DistributedRunCompleter.completeAndSeal(dataStore,
                DistributedForkProperties.contextFromSystemProperties(),
                TestSuiteRunnabilityClassifier.disabled(), true, true, System.currentTimeMillis());
    }

    /**
     * Assert the runner's group is still claimed, the run is unsealed and nothing the run would
     * have written is in the store: the stored commit, the tracked suites and the history.
     */
    private void assertTheRunIsLeftUnsealedWithNothingWritten() {
        assertEquals(DistributedRunGroupStatus.CLAIMED,
                dataStore.readDistributedRunGroups(RUN_ID).get(0).getStatus(),
                "a group whose runner collected no coverage must stay open");
        assertEquals(DistributedRunStatus.OPEN, dataStore.readDistributedRun(RUN_ID).getStatus());
        assertEquals("prior-commit", dataStore.getTiaData().getCommitValue());
        assertTrue(dataStore.getTestSuitesTracked().isEmpty());
        assertTrue(dataStore.readTestRunHistory().isEmpty());
    }

    /**
     * Claim the plan's group for a runner key and publish the resulting handoff as system
     * properties, standing in for the Maven goal's claim plus the Tia agent's {@code premain}
     * republishing of the fork properties file.
     *
     * @param runnerKey the identity to claim under
     */
    private void givenAClaimedDistributedFork(final String runnerKey) {
        DistributedRunGroup claimed = dataStore.claimNextPendingGroup(RUN_ID, runnerKey,
                System.currentTimeMillis());
        assertNotNull(claimed, "test setup expects a group to be available to claim");
        Map<String, String> forkProperties = DistributedForkProperties.forkProperties(RUN_ID,
                runnerKey, Integer.valueOf(claimed.getGroupNumber()));
        for (Map.Entry<String, String> entry : forkProperties.entrySet()) {
            System.setProperty(entry.getKey(), entry.getValue());
        }
    }

    /**
     * Run a whole fork's lifecycle for a run in which the suite executed but no coverage was
     * collected, which is all this fixture needs: the flags leave mapping and stats off, so the
     * persist writes only its recording, and then the explicit completion the {@code
     * dist-complete} goal performs once Surefire has finished retrying is driven directly.
     *
     * <p>{@code SUITE} is pre-seeded into the shared data's observed set rather than driven through
     * real {@code executionFinished}/{@code executionSkipped} calls, standing in for the JUnit
     * Platform lifecycle this fixture does not otherwise exercise (the two {@code testPlanExecution*}
     * hooks below take a null test plan). Without it the completeness guard would see zero suites
     * observed against the plan's one assigned suite and block every completion in this class,
     * regardless of which build tool or distributed logic is under test here.
     *
     * <p>The completion is driven directly, since this fixture stops at the JUnit 5 listener
     * boundary and does not stand up the goal that would otherwise make it. It reads the same
     * distributed context and update-DB flags the listener itself resolved from system properties -
     * mirroring what a real fork's build tool reads back after the fork has exited - rather than
     * hard-coding them, so a test that changes those properties cannot silently drift out of step
     * with what the listener actually persisted under.
     */
    private void runTheListener() {
        SharedTestRunData sharedTestRunData = new SharedTestRunData();
        sharedTestRunData.getSuitesObserved().add(SUITE);
        TiaTestExecutionListener listener =
                new TiaTestExecutionListener(sharedTestRunData);
        listener.testPlanExecutionStarted(null);
        listener.testPlanExecutionFinished(null);

        DistributedRunnerContext context = DistributedForkProperties.contextFromSystemProperties();
        if (context != null && context.isClaimed()) {
            boolean updateDBMapping = Boolean.parseBoolean(
                    System.getProperty(ForkSystemProperties.PROP_UPDATE_DB_MAPPING));
            boolean updateDBTestRunHistory = !"false".equalsIgnoreCase(
                    System.getProperty(ForkSystemProperties.PROP_UPDATE_DB_TEST_RUN_HISTORY));
            DistributedRunCompleter.completeAndSeal(dataStore, context,
                    TestSuiteRunnabilityClassifier.disabled(), updateDBMapping,
                    updateDBTestRunHistory, System.currentTimeMillis());
        }
    }

    /**
     * Verify a distributed fork persists through the distributed flow, by asserting on what only
     * that flow writes: the group the build JVM claimed is marked complete under the forwarded
     * runner key, and the run is sealed. Neither row moves on the single-host path.
     */
    @Test
    void shouldPersistThroughTheDistributedFlowWhenTheForkWasGivenAClaimedGroup() {
        // given
        persistSingleGroupPlan();
        givenAClaimedDistributedFork("runner-a");

        // when
        runTheListener();

        // then
        DistributedRunGroup group = dataStore.readDistributedRunGroups(RUN_ID).get(0);
        assertEquals(DistributedRunGroupStatus.COMPLETED, group.getStatus(),
                "the fork must complete the group the build JVM claimed, which releases the barrier");
        assertEquals("runner-a", group.getRunnerKey(),
                "the completion must be recorded under the forwarded key, not one derived here");
        DistributedRun run = dataStore.readDistributedRun(RUN_ID);
        assertEquals(DistributedRunStatus.SEALED, run.getStatus(),
                "the only runner in the build must go on to seal it");
        assertEquals("runner-a", run.getSealedBy());
    }

    /**
     * Verify the build's one history row is the aggregated distributed row, keyed by the forwarded
     * run id, rather than the per-runner row a single-host persist writes.
     */
    @Test
    void shouldRecordTheBuildsAggregatedHistoryRowAgainstTheForwardedRunId() {
        // given
        persistSingleGroupPlan();
        givenAClaimedDistributedFork("runner-a");

        // when
        runTheListener();

        // then
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size(), "a distributed build writes one row for the whole build: "
                + history);
        assertEquals(RUN_ID, history.get(0).getRunId(),
                "the row must be the aggregated distributed one, not a runner's own");
    }

    /**
     * Verify an ordinary build's fork is untouched by any of this: with the distributed property
     * absent the listener persists on the single-host path, writing its own history row and leaving
     * every distributed row exactly as the (unrelated) planned run left it.
     */
    @Test
    void shouldPersistOnTheSingleHostPathWhenTheForkIsNotDistributed() {
        // given - a run planned and claimed by some other build, which this one must not touch
        persistSingleGroupPlan();
        dataStore.claimNextPendingGroup(RUN_ID, "another-build", System.currentTimeMillis());

        // when
        runTheListener();

        // then
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size(), history.toString());
        assertNull(history.get(0).getRunId(),
                "a single-host run's history row belongs to no distributed run");
        assertEquals(DistributedRunGroupStatus.CLAIMED,
                dataStore.readDistributedRunGroups(RUN_ID).get(0).getStatus(),
                "a non-distributed run must not complete anybody's group");
        assertEquals(DistributedRunStatus.OPEN, dataStore.readDistributedRun(RUN_ID).getStatus(),
                "a non-distributed run must not seal anybody's run");
    }

    /**
     * Verify a distributed runner whose coverage collection failed reports nothing for its group,
     * so the completion the build tool makes afterwards is refused and the build is never sealed.
     */
    @Test
    void shouldLeaveTheGroupOpenAndTheRunUnsealedWhenCoverageCollectionFailed() {
        // given
        persistSingleGroupPlan();
        givenAClaimedDistributedFork("runner-a");

        // when
        boolean completed = runTheListenerWithFailedCoverageAndComplete();

        // then
        assertFalse(completed);
        assertTheRunIsLeftUnsealedWithNothingWritten();
    }

    /**
     * Verify the same on a seed run, whose loosened completeness guard asks only that the group
     * observed something: a runner that reported nothing still cannot complete it.
     */
    @Test
    void shouldLeaveASeedRunsGroupOpenWhenCoverageCollectionFailed() {
        // given
        persistSingleGroupPlan(SelectionMode.SEED);
        givenAClaimedDistributedFork("runner-a");

        // when
        boolean completed = runTheListenerWithFailedCoverageAndComplete();

        // then
        assertFalse(completed);
        assertTheRunIsLeftUnsealedWithNothingWritten();
    }

}
