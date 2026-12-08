package org.tiatesting.spock;

import org.tiatesting.core.model.SelectionMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.TestIdentifier;
import org.spockframework.runtime.model.SpecInfo;
import org.tiatesting.core.coverage.client.JacocoClient;
import org.tiatesting.core.distributed.DistributedRunCompleter;
import org.tiatesting.core.distributed.DistributedRunConfig;
import org.tiatesting.core.distributed.DistributedRunnerAssignment;
import org.tiatesting.core.distributed.DistributedRunnerContext;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunGroupStatus;
import org.tiatesting.core.model.DistributedRunPlan;
import org.tiatesting.core.model.DistributedRunStatus;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TiaData;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;
import org.tiatesting.core.testrunner.TestRunIdentity;
import org.tiatesting.core.testrunner.TestSuiteRunnabilityClassifier;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cover the other half of the Gradle/Spock distributed runner: that the runner context
 * {@link TiaSpockGlobalExtension} resolves before the run actually reaches the persist at the end
 * of it. That wiring was already in place, but until the context reached
 * {@code TestRunnerService.persistTestRunData} a distributed Gradle build persisted as a single
 * host - every runner rebuilding the method catalogue from an edge set holding only its own
 * group's suites, and stamping the commit as though the whole build were done. Nothing in the
 * build fails when that happens, which is why it is asserted here rather than left to inspection.
 *
 * <p>Driven against a real embedded-H2 {@link JdbcDataStore}, following the same fixture pattern as
 * {@code DistributedRunnerAssignmentTest} in {@code tia-core}: what is under test is which rows the
 * persist writes, and a fake store would only assert that the listener calls the methods the test
 * already knows it calls.
 */
class TiaSpockRunListenerDistributedTest {

    private static final String BRANCH = "main";
    private static final String PLAN_COMMIT = "commit-1";
    private static final String RUN_ID = "run-1";

    private JdbcDataStore dataStore;
    private File tempDir;

    /**
     * Create a fresh embedded H2 database in a new temp directory and bootstrap its schema, so
     * each test starts from an isolated store with no run planned and cannot see another test's
     * claims.
     *
     * @throws Exception if the temp directory cannot be created or schema bootstrap fails
     */
    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-spock-listener-distributed-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new JdbcDataStore(new H2Dialect(),
                new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())),
                BranchSchema.schemaName(BRANCH, null), true);
        dataStore.getTiaData();

        // Seed a prior commit stamp, as every store a real run persists into already has one.
        TiaData tiaData = dataStore.getTiaCore();
        tiaData.setCommitValue("prior-commit");
        tiaData.setBranch(BRANCH);
        tiaData.setLastUpdated(Instant.now());
        dataStore.persistCoreData(tiaData);
    }

    /**
     * Clear the JVM-static skip observation a test may have written into via
     * {@link #recordSpecObservedViaSkip}, close the data store so its embedded H2 database releases
     * its file lock, then remove the temp directory. The skip set is otherwise never cleared within
     * one JVM - production relies on that, since one Gradle test worker JVM runs exactly one build -
     * but several {@code @Test} methods run in this one JVM, so a test that wrote into it must not
     * leak a spec name into the next test's observation.
     */
    @AfterEach
    void tearDown() {
        SharedSpockSkipObservation.suitesObservedViaSkip().clear();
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
    }

    /**
     * Persist a single-group run plan, so one runner's completion is enough to finish the build and
     * a test can assert on the seal without standing up a second runner.
     *
     * @param runId the run identifier to plan under
     */
    private void persistSingleGroupPlan(final String runId) {
        List<DistributedRunGroup> groups = new ArrayList<>();
        groups.add(DistributedRunGroup.pending(runId, 0, 1000L));
        Map<Integer, List<String>> suitesByGroup = new HashMap<>();
        suitesByGroup.put(0, Collections.singletonList("com.example.ATest"));
        dataStore.persistDistributedRunPlan(new DistributedRunPlan(
                DistributedRun.open(runId, BRANCH, PLAN_COMMIT, 1, 1, null, 1000L, 5000L, SelectionMode.SELECTIVE, null, true),
                groups, suitesByGroup, null));
    }

    /**
     * Claim a group the way the Gradle daemon's test-task action does, then build the context the
     * fork resolves from the runner key and group number the daemon forwards - the same shape
     * {@code DistributedForkProperties#contextFromSystemProperties()} produces on the other side of
     * that handoff, without going through real system properties here.
     *
     * @param runnerKey the identity to claim under
     * @return the claimed runner's context
     */
    private DistributedRunnerContext claimAsTheDaemonDoes(final String runnerKey) {
        DistributedRunnerAssignment assignment = DistributedRunnerAssignment.claim(dataStore,
                DistributedRunConfig.forRunner(RUN_ID, runnerKey), PLAN_COMMIT,
                System.currentTimeMillis());
        assertTrue(assignment.isClaimed(), "test setup expects a group to be available to claim");
        return DistributedRunnerContext.forClaimedGroup(RUN_ID, assignment.getRunnerKey(),
                assignment.getGroupNumber().intValue());
    }

    /**
     * Build the listener as the Spock extension builds it for a history-logging run, with the
     * given distributed context.
     *
     * @param distributedRunnerContext the claimed runner's context, or null for an ordinary build
     * @return the listener under test
     */
    private TiaSpockRunListener listenerFor(final DistributedRunnerContext distributedRunnerContext) {
        return new TiaSpockRunListener(BRANCH, PLAN_COMMIT, dataStore,
                Collections.singleton("com.example.ATest"), 0, false, true, null,
                TestRunSelectionDetails.empty(), distributedRunnerContext, new TestRunIdentity("spock-run", 1_000L));
    }

    /**
     * Drive the production skip-observation path directly, rather than the {@code
     * TiaSpockRunListener.specSkipped} hook Spock never actually calls: build a class-level JUnit
     * Platform {@link TestIdentifier} for the given spec name and feed it through a fresh {@link
     * TiaSpockSkipExecutionListener}, exactly as the listener {@link TiaSpockLauncherSessionListener}
     * registers would on a real skip. The identifier only needs a {@link ClassSource} naming the
     * spec and a container type - nothing else the listener reads.
     *
     * @param specName the fully-qualified spec name to record as observed via the skip path
     */
    private void recordSpecObservedViaSkip(final String specName) {
        TestDescriptor descriptor = new AbstractTestDescriptor(UniqueId.forEngine("stub-spock-engine"),
                specName, ClassSource.from(specName)) {
            @Override
            public Type getType() {
                return Type.CONTAINER;
            }
        };
        new TiaSpockSkipExecutionListener().executionSkipped(TestIdentifier.from(descriptor),
                "stubbed skip for test");
    }

    /**
     * Verify the context the extension claimed reaches the persist, by asserting on what only the
     * distributed flow writes: the group is marked complete and the run is sealed by this runner.
     * On the single-host path neither row would move, which is exactly the silent failure the
     * listener's previously hard-coded null context produced.
     */
    @Test
    void shouldPersistThroughTheDistributedFlowWhenTheExtensionClaimedAGroup() {
        // given
        persistSingleGroupPlan(RUN_ID);
        DistributedRunnerContext context = claimAsTheDaemonDoes("runner-a");
        TiaSpockRunListener listener = listenerFor(context);

        // when - the runner's tests finish, and then the Gradle task makes its explicit completion,
        // as it does once the test task's workers have all finished. The skip-observation listener
        // records this fork's one assigned suite first, so the completeness guard sees it as
        // observed - without it the guard would see zero observed against one assigned and block
        // the completion.
        recordSpecObservedViaSkip("com.example.ATest");
        listener.finishAllTests(Collections.singleton("com.example.ATest"), System.currentTimeMillis());
        DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), false, true,
                System.currentTimeMillis());

        // then
        DistributedRunGroup group = dataStore.readDistributedRunGroups(RUN_ID).get(0);
        assertEquals(DistributedRunGroupStatus.COMPLETED, group.getStatus(),
                "the runner must complete its group, which is what releases the barrier");
        assertEquals("runner-a", group.getRunnerKey());
        DistributedRun run = dataStore.readDistributedRun(RUN_ID);
        assertEquals(DistributedRunStatus.SEALED, run.getStatus(),
                "the only runner in the build must go on to seal it");
        assertEquals("runner-a", run.getSealedBy());
    }

    /**
     * Verify the build's one history row is the aggregated distributed row, keyed by the run id,
     * rather than the per-runner row a single-host persist writes. The run id on the row is what
     * tells the two apart in the stored history.
     */
    @Test
    void shouldRecordTheBuildsAggregatedHistoryRowAgainstTheRunId() {
        // given
        persistSingleGroupPlan(RUN_ID);
        DistributedRunnerContext context = claimAsTheDaemonDoes("runner-a");
        TiaSpockRunListener listener = listenerFor(context);

        // when - the runner's tests finish, and then the Gradle task makes its explicit completion.
        // The skip-observation listener records this fork's one assigned suite first, so the
        // completeness guard sees it as observed.
        recordSpecObservedViaSkip("com.example.ATest");
        listener.finishAllTests(Collections.singleton("com.example.ATest"), System.currentTimeMillis());
        DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), false, true,
                System.currentTimeMillis());

        // then
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size(), "a distributed build writes one row for the whole build: "
                + history);
        assertEquals(RUN_ID, history.get(0).getRunId(),
                "the row must be the aggregated distributed one, not a runner's own");
    }

    /**
     * Verify an ordinary Gradle build is untouched by any of this: with no context the listener
     * persists on the single-host path, writing its own history row and leaving every distributed
     * row exactly as the (unrelated) planned run left it.
     */
    @Test
    void shouldPersistOnTheSingleHostPathWhenTheBuildIsNotDistributed() {
        // given - a run planned and claimed by some other build, which this one must not touch
        persistSingleGroupPlan(RUN_ID);
        claimAsTheDaemonDoes("another-build");

        // when
        listenerFor(null).finishAllTests(Collections.singleton("com.example.ATest"),
                System.currentTimeMillis());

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
     * so the completion the Gradle task makes afterwards is refused and the build is never sealed.
     */
    @Test
    void shouldLeaveTheGroupOpenAndTheRunUnsealedWhenCoverageCollectionFailed() {
        // given - a mapping runner whose JaCoCo agent cannot be reached
        persistSingleGroupPlan(RUN_ID);
        DistributedRunnerContext context = claimAsTheDaemonDoes("runner-a");
        JacocoClient unreachable = new JacocoClient() {
            @Override
            public void initialize() throws IOException {
                throw new IOException("Connection refused");
            }
        };
        TiaSpockRunListener listener = new TiaSpockRunListener(BRANCH, PLAN_COMMIT, dataStore,
                Collections.singleton("com.example.ATest"), 0, true, true, null,
                TestRunSelectionDetails.empty(), context, new TestRunIdentity("spock-run", 1_000L), unreachable);
        SpecInfo spec = new SpecInfo();
        spec.setPackage("com.example");
        spec.setName("ATest");

        // when - the spec runs, and then the Gradle task makes its explicit completion
        listener.beforeSpec(spec);
        listener.afterSpec(spec);
        listener.finishAllTests(Collections.singleton("com.example.ATest"), System.currentTimeMillis());
        boolean completed = DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), true, true, System.currentTimeMillis());

        // then
        assertFalse(completed);
        assertEquals(DistributedRunGroupStatus.CLAIMED,
                dataStore.readDistributedRunGroups(RUN_ID).get(0).getStatus(),
                "a group whose runner collected no coverage must stay open");
        assertEquals(DistributedRunStatus.OPEN, dataStore.readDistributedRun(RUN_ID).getStatus());
        assertTrue(dataStore.getTestSuitesTracked().isEmpty());
        assertTrue(dataStore.readTestRunHistory().isEmpty());
    }
}
