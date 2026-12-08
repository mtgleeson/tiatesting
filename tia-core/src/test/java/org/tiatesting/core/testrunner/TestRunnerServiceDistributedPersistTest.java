package org.tiatesting.core.testrunner;

import org.tiatesting.core.model.TestRunContribution;
import org.tiatesting.core.model.SelectionMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.distributed.DistributedRunCompleter;
import org.tiatesting.core.distributed.DistributedRunnerContext;
import org.tiatesting.core.model.ClassImpactTracker;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunGroupStatus;
import org.tiatesting.core.model.DistributedRunPlan;
import org.tiatesting.core.model.MethodImpactTracker;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TestStats;
import org.tiatesting.core.model.TestSuiteTracker;
import org.tiatesting.core.model.TiaData;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.SealedRunData;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;

import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lock the distributed runner's half of {@link TestRunnerService#persistTestRunData}: a runner in a
 * distributed build writes its own suites' mapping rows, stages the method trackers it observed,
 * updates the failed set and then marks its group complete - and does none of the whole-build work
 * (no method catalogue, no seal, no commit advance, no history row), which belongs to whichever
 * runner finishes last.
 *
 * <p>Two properties here are correctness, not tidiness, and each has a test whose failure would be
 * a silent under-selection on the next build:
 * <ul>
 *   <li>the claim is re-verified before any write, so a runner from a superseded build writes
 *       nothing rather than leaving rows from an old commit under the commit a newer build has
 *       already sealed;</li>
 *   <li>{@code completeGroup} is the last write the runner makes, because it is what releases the
 *       barrier the sealer's catalogue rebuild waits on.</li>
 * </ul>
 *
 * <p>Tests run against a real embedded H2 {@link JdbcDataStore} subclassed to record the order of
 * its write calls, so both the ordering assertions and the persisted state are checked against the
 * same store the production code writes to.
 */
class TestRunnerServiceDistributedPersistTest {

    private static final String RUN_ID = "run-1";
    private static final String RUNNER_KEY = "runner-a";
    private static final String PLAN_COMMIT = "plan-commit";

    private RecordingDataStore dataStore;
    private TestRunnerService service;
    private File tempDir;

    /**
     * Create a fresh embedded H2 store in its own temp directory, seed a known prior commit value
     * so tests can assert a distributed runner never advances it, and build the service under test.
     *
     * @throws Exception if the temp directory cannot be created or the schema bootstrap fails
     */
    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-distributed-persist-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new RecordingDataStore(tempDir);
        dataStore.getTiaData();

        TiaData tiaData = dataStore.getTiaData();
        tiaData.setCommitValue("prior-commit");
        tiaData.setLastUpdated(Instant.now());
        dataStore.persistCoreData(tiaData);
        dataStore.callOrder.clear();

        service = new TestRunnerService(dataStore);
    }

    /**
     * Close the store so embedded H2 releases its file lock, then remove the temp directory.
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
    }

    /**
     * A distributed runner stages the method trackers it observed rather than rebuilding the
     * method catalogue: the catalogue is rebuilt wholesale from the edge table and would drop
     * every method reachable only from a group that has not finished yet, so only the run's sealer
     * may write it, after the barrier.
     */
    @Test
    void distributedRunnerStagesItsMethodTrackersInsteadOfWritingTheCatalogue() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);

        // then
        assertEquals(1, Collections.frequency(dataStore.callOrder, "persistStagedMethodTrackers"),
                "a distributed runner must stage the trackers it observed exactly once");
        Map<Integer, MethodImpactTracker> staged = dataStore.readStagedMethodTrackers(RUN_ID);
        assertEquals(1, staged.size(), "the run's staged trackers must carry this runner's method");
        assertEquals("com/example/Some.someMethod.()V", staged.get(42).getMethodName());

        // and - nothing wrote the catalogue
        assertEquals(0, Collections.frequency(dataStore.callOrder, "persistSourceMethods"),
                "a distributed runner must not rewrite the method catalogue");
        assertEquals(0, Collections.frequency(dataStore.callOrder, "persistSealedRunData"),
                "a distributed runner must not seal");
    }

    /**
     * A distributed runner neither seals nor advances the stored commit value, and never writes
     * the core row at all: the commit stamp describes the whole build, and the Tia-level run stats
     * are aggregated by the sealer from every group rather than incremented once per runner.
     */
    @Test
    void distributedRunnerDoesNotSealAndLeavesTheStoredCommitValueAlone() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);

        // then
        assertEquals(0, Collections.frequency(dataStore.callOrder, "persistSealedRunData"),
                "only the run's sealer may write the seal bundle");
        assertEquals(0, Collections.frequency(dataStore.callOrder, "persistCoreData"),
                "a distributed runner must not write the core row");
        assertEquals("prior-commit", dataStore.getTiaData().getCommitValue(),
                "a distributed runner must not advance the stored commit value");
    }

    /**
     * A distributed runner writes no history row even when history logging is on: one build
     * produces one aggregated row, written by the sealer, rather than one row per runner.
     */
    @Test
    void distributedRunnerWritesNoHistoryRow() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);

        // then
        assertEquals(0, Collections.frequency(dataStore.callOrder, "persistTestRunHistoryEntry"),
                "a distributed runner must not write a per-runner history row");
        assertTrue(dataStore.readTestRunHistory().isEmpty(),
                "the history table must be empty until the sealer writes the build's row");
    }

    /**
     * A distributed runner still writes the two things that are safe ahead of the stored commit:
     * its own suites' mapping rows and the incrementally-maintained failed-suite set.
     */
    @Test
    void distributedRunnerWritesItsSuiteMappingAndFailedSet() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);

        // then
        assertTrue(dataStore.getTestSuitesTracked().containsKey("com.example.SomeTest"),
                "the runner's suite mapping row must be written");
        assertTrue(dataStore.getTestSuitesFailed().contains("com.example.FailedTest"),
                "the runner's failed suites must be added to the stored failed set");
    }

    /**
     * A distributed runner's suite write flags each suite unsealed, exactly as a single-host run's
     * does. The sealer's re-seed clear-out keeps precisely the flagged suites, so this is what lets a
     * distributed re-seed tell the suites any group ran from the rest. See the "Forced runs and
     * re-seed" chapter in {@code WIKI.md}.
     */
    @Test
    void distributedRunnerFlagsItsSuitesUnsealed() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);

        // then
        assertTrue(dataStore.getTestSuitesTracked().get("com.example.SomeTest").isUnsealed(),
                "a runner's suite must stay flagged unsealed until the sealer clears it");
    }

    /**
     * {@code completeGroup} is the last write the runner makes. Completing the group is what
     * releases the barrier, so a group marked complete before its mapping rows land would let the
     * sealer rebuild the catalogue from an edge set still missing them - silent under-selection.
     * It comes from the build tool's explicit completion rather than from the persist, so the run of
     * writes it has to follow is every test plan's, not just the last one's. {@code
     * reportGroupProgress} is not subject to this ordering - it happens inside the persist itself,
     * since it does not release the barrier - but it must still land before the completion that
     * later reads it back.
     */
    @Test
    void distributedRunnerCompletesItsGroupAfterEveryMappingWrite() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);
        DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), true, true,
                System.currentTimeMillis());

        // then
        int completeIdx = dataStore.callOrder.indexOf("completeGroup");
        assertTrue(completeIdx >= 0, "the runner must complete its group. Call order: " + dataStore.callOrder);
        assertEquals(dataStore.callOrder.size() - 1, completeIdx,
                "completeGroup must be the runner's last write. Call order: " + dataStore.callOrder);
        assertTrue(dataStore.callOrder.indexOf("persistTestSuites") < completeIdx,
                "the suite mapping must be written before the group is completed. Call order: " + dataStore.callOrder);
        assertTrue(dataStore.callOrder.indexOf("persistTestSuitesFailed") < completeIdx,
                "the failed set must be written before the group is completed. Call order: " + dataStore.callOrder);
        assertTrue(dataStore.callOrder.indexOf("persistStagedMethodTrackers") < completeIdx,
                "the trackers must be staged before the group is completed. Call order: " + dataStore.callOrder);
        // completeIdx is already asserted above to be the last index in callOrder, so a
        // non-negative progressIdx is necessarily before it - no need to re-assert "< completeIdx".
        int progressIdx = dataStore.callOrder.indexOf("reportGroupProgress");
        assertTrue(progressIdx >= 0,
                "progress must be reported at least once during the persist. Call order: "
                        + dataStore.callOrder);
    }

    /**
     * The point of this change: the completeness guard's stored figure must be derived from a real
     * {@link TestRunResult}'s {@link TestRunResult#getSuitesObserved()}, not from hand-picked numbers
     * passed straight to the data store, and not from {@link TestRunResult#getRunnerTestSuites()} -
     * which on Maven can be a project-wide directory scan reporting every suite in the project
     * regardless of how far this runner actually got. A runner whose JVM observed only 2 of its
     * group's 3 assigned suites must have the group record 2, not 3, even when
     * {@code runnerTestSuites} (the deletion-detection set) reports the full project-wide 3 - and the
     * group must stay short of complete, since the guard's whole purpose is to block exactly this
     * case: sealing on an edge set the runner never finished writing.
     */
    @Test
    void distributedRunnerReportsOnlyThePartiallyObservedSuiteCountEvenWhenRunnerTestSuitesIsLarger() {
        // given - 3 suites assigned to the one group, but this JVM only observed 2 of them
        persistPlanWithOneGroupOfSuites(RUN_ID, 3);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        TestRunResult partialResult = makeResultWithPartialObservation();

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), partialResult, context);
        DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), true, true,
                System.currentTimeMillis());

        // then
        DistributedRunGroup group = readGroup(RUN_ID, 0);
        assertEquals(2, group.getSuitesObserved(),
                "the stored observed count must come from getSuitesObserved() (2), not the larger "
                        + "getRunnerTestSuites() (3)");
        assertEquals(DistributedRunGroupStatus.CLAIMED, group.getStatus(),
                "a group short of its assigned suite count must not complete, even though "
                        + "runnerTestSuites alone would have satisfied 3 >= 3");
    }

    /**
     * The completed group carries the measurements the sealer aggregates into the build's single
     * history row: this runner's test-execution duration and its ran / failed suite counters,
     * derived from the JVM's contribution. The ran count is every suite the plan finished, the
     * failed one included, as on a single-host row.
     */
    @Test
    void completedGroupRecordsTheRunnersDurationAndCounters() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        long runStart = System.currentTimeMillis() - 4000L;

        // when
        service.persistTestRunData(true, true, "new-commit", "main", runStart,
                makeResult(), context);
        DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), true, true,
                System.currentTimeMillis());

        // then
        DistributedRunGroup group = readGroup(RUN_ID, 0);
        assertEquals(DistributedRunGroupStatus.COMPLETED, group.getStatus());
        assertEquals(RUNNER_KEY, group.getRunnerKey());
        assertNotNull(group.getActualDurationMs());
        assertTrue(group.getActualDurationMs() >= 4000L,
                "the recorded duration must be this runner's test-execution time, was "
                        + group.getActualDurationMs());
        assertEquals(2, group.getSuitesRan(),
                "the group must record the suites this runner finished - the failed one included");
        assertEquals(1, group.getSuitesFailed(), "the group must record this runner's failed suites");
    }

    /**
     * A suite that fails its first attempt and its Surefire retry is one suite that ran and one that
     * failed, on the group and so on the build's one history row: a retry counts the suite neither
     * twice as run nor twice as failed.
     */
    @Test
    void aSuiteRetriedInTheSameJvmCountsOnceAsRunAndOnceAsFailed() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        TestRunResult firstAttempt = makeResult();
        TestRunResult retry = nextPlanOf(firstAttempt, TestRunResultFixture.planOutcome(
                Collections.singleton("com.example.FailedTest"), Collections.singleton("com.example.FailedTest")));

        // when
        service.persistTestRunData(true, true, "new-commit", "main", System.currentTimeMillis(),
                firstAttempt, context);
        service.persistTestRunData(true, true, "new-commit", "main", System.currentTimeMillis(),
                retry, context);

        // then
        DistributedRunGroup group = readGroup(RUN_ID, 0);
        assertEquals(2, group.getSuitesRan(), "the retried suite must count once as run");
        assertEquals(1, group.getSuitesFailed(), "and once as failed");
    }

    /**
     * The group's failed count is the JVM-wide count of suites whose latest execution failed, not
     * the latest plan's own count. A later plan that ran only a different suite, which passed, has
     * no failures of its own, but a suite that failed in an earlier plan and was not retried is
     * still failing, and the group must still say so.
     */
    @Test
    void groupSuitesFailedIsTheJvmWideCountNotTheAttempts() {
        // given
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        TestRunResult firstPlan = makeResult();
        TestRunResult laterPlanWithNoFailuresOfItsOwn = nextPlanOf(firstPlan, TestRunResultFixture.planOutcome(
                Collections.singleton("com.example.OtherTest"), Collections.<String>emptySet()));
        service.persistTestRunData(true, true, "new-commit", "main", System.currentTimeMillis(),
                firstPlan, context);

        // when
        service.persistTestRunData(true, true, "new-commit", "main", System.currentTimeMillis(),
                laterPlanWithNoFailuresOfItsOwn, context);

        // then
        assertEquals(1, readGroup(RUN_ID, 0).getSuitesFailed());
    }

    /**
     * A suite outside the plan is run by every runner. The second runner's fresh JVM must not take
     * its run of the suite for a retry because the first runner, working another group, failed it:
     * the cross-JVM rerun lookup reads only the asking JVM's own group.
     */
    @Test
    void aSuiteAnotherGroupFailedIsAFirstAttemptOnThisGroup() {
        // given runner A's JVM failed the suite in group 0
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext runnerA = claimGroup(RUN_ID, "runner-a");
        DistributedRunnerContext runnerB = claimGroup(RUN_ID, "runner-b");
        service.persistTestRunData(false, true, "new-commit", "main", System.currentTimeMillis(),
                makeResult(), runnerA);
        TestRunResult runnerBsFirstPlan = new TestRunResult(new HashMap<String, TestSuiteTracker>(),
                new HashSet<String>(), Collections.singleton("com.example.FailedTest"),
                Collections.singleton("com.example.FailedTest"), Collections.singleton("com.example.FailedTest"),
                new HashMap<Integer, MethodImpactTracker>(), new TestStats(), null, 3,
                TestRunResultFixture.planOutcome(Collections.singleton("com.example.FailedTest"),
                        Collections.<String>emptySet()),
                TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());

        // when runner B's fresh JVM runs the same suite in group 1
        service.persistTestRunData(false, true, "new-commit", "main", System.currentTimeMillis(),
                runnerBsFirstPlan, runnerB);

        // then its contribution is a first attempt, not a rerun
        List<TestRunContribution> groupOne = new ArrayList<>();
        for (TestRunContribution contribution : dataStore.readTestRunContributions(RUN_ID)) {
            if (Integer.valueOf(runnerB.getGroupNumber()).equals(contribution.getGroupNumber())) {
                groupOne.add(contribution);
            }
        }
        assertEquals(1, groupOne.size());
        assertFalse(groupOne.get(0).isRerun());
    }

    /**
     * The group also records how much of that duration went on named suites, summed from the run
     * result's own trackers rather than passed in as a number. That split is what lets the sealer
     * charge each runner's fixed per-JVM overhead once for the build instead of once per group; see
     * {@code DistributedRunTotals}. Asserting it through a real {@link TestRunResult} is deliberate -
     * a figure hand-written straight at the datastore would pass whatever the runner actually
     * computed, which is the failure mode every earlier bug in this group's counters shared.
     */
    @Test
    void completedGroupRecordsTheSuiteAttributableShareOfItsDuration() {
        // given - two timed suites, 1200ms and 800ms, inside a runner window of at least 4s
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        long runStart = System.currentTimeMillis() - 4000L;
        TestRunResult result = makeResultWithSuiteRunTimes(1200L, 800L);

        // when
        service.persistTestRunData(true, true, "new-commit", "main", runStart, result, context);
        DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), true, true,
                System.currentTimeMillis());

        // then
        DistributedRunGroup group = readGroup(RUN_ID, 0);
        assertEquals(2000L, group.getSuitesDurationMs(),
                "the group must record the summed run time of the suites this runner timed");
        assertTrue(group.getActualDurationMs() > group.getSuitesDurationMs(),
                "the runner's total window must exceed its suite time - the gap is the fixed "
                        + "per-JVM overhead the sealer charges once, and a runner reporting no gap "
                        + "would leave nothing to correct");
    }

    /**
     * The straggler protection: a runner whose plan rows a newer build's plan write has already
     * cleared writes nothing at all - no suite rows, no staged trackers, no failed set and no
     * completion. Persisting anyway would leave mapping rows from the superseded build's commit
     * under the commit the newer build seals.
     */
    @Test
    void runnerWhoseClaimIsGoneWritesNothing() {
        // given - the claim is taken, then a newer build's plan supersedes this run
        persistPlan(RUN_ID, 2);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        persistPlan("run-2", 1);
        dataStore.callOrder.clear();

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);

        // then
        assertEquals(Collections.<String>emptyList(), dataStore.callOrder,
                "a runner whose claim is gone must make no writes at all");
        assertFalse(dataStore.getTestSuitesTracked().containsKey("com.example.SomeTest"),
                "no suite mapping row may be written for a superseded run");
        assertTrue(dataStore.readStagedMethodTrackers(RUN_ID).isEmpty(),
                "no trackers may be staged for a superseded run");
        assertTrue(dataStore.getTestSuitesFailed().isEmpty(),
                "the failed set must not be touched by a superseded run");
    }

    /**
     * A runner whose group is now held by another runner key - the same claim being dead, seen
     * from the other direction - also writes nothing, since the guard is on the claim's identity
     * and not merely on the run existing.
     */
    @Test
    void runnerWhoseGroupIsHeldByAnotherRunnerWritesNothing() {
        // given - the context names a group that runner-b holds
        persistPlan(RUN_ID, 2);
        claimGroup(RUN_ID, "runner-b");
        DistributedRunnerContext context = DistributedRunnerContext.forClaimedGroup(RUN_ID, RUNNER_KEY, 0);
        dataStore.callOrder.clear();

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), context);

        // then
        assertEquals(Collections.<String>emptyList(), dataStore.callOrder,
                "a runner that does not hold the group must make no writes at all");
        assertEquals(DistributedRunGroupStatus.CLAIMED, readGroup(RUN_ID, 0).getStatus(),
                "the holder's claim must be left untouched");
    }

    /**
     * A surplus runner - one a pipeline fanned out wider than the plan's group count, which
     * claimed no group and therefore ran nothing - writes nothing. It has no group to complete and
     * no coverage worth merging, and persisting the tracked-suite map it read would rewrite rows
     * it did not produce.
     */
    @Test
    void surplusRunnerWritesNothing() {
        // given
        persistPlan(RUN_ID, 1);
        claimGroup(RUN_ID, "runner-b");
        DistributedRunnerContext context = DistributedRunnerContext.surplusRunner(RUN_ID, RUNNER_KEY);
        dataStore.callOrder.clear();

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeEmptyResult(), context);

        // then
        assertEquals(Collections.<String>emptyList(), dataStore.callOrder,
                "a surplus runner must make no writes at all");
    }

    /**
     * The single-host flow is unchanged by the distributed branch: a null context still seals in
     * one bundle, advances the stored commit value and writes its own history row. A regression
     * that routed ordinary builds down the runner path would show up here as an unadvanced commit.
     */
    @Test
    void nonDistributedRunStillSealsAndWritesItsHistoryRow() {
        // given - no distributed context at all

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), makeResult(), null);

        // then
        assertEquals(1, Collections.frequency(dataStore.callOrder, "persistSealedRunData"),
                "a single-host run must still seal exactly once");
        assertEquals("new-commit", dataStore.getTiaData().getCommitValue(),
                "a single-host run must still advance the stored commit value");
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size(), "a single-host run must still write its own history row");
        assertEquals(0, Collections.frequency(dataStore.callOrder, "persistStagedMethodTrackers"),
                "a single-host run must not stage trackers");
        assertEquals(0, Collections.frequency(dataStore.callOrder, "completeGroup"),
                "a single-host run has no group to complete");
    }

    /**
     * <b>The case the intersection exists for.</b> On Maven, Tia's own group-based deselection
     * injects {@code @Disabled}/{@code @Ignore} onto every suite outside this runner's group, and
     * those classes are still discovered and loaded - so each one fires {@code executionSkipped} and
     * lands in {@link TestRunResult#getSuitesObserved()} exactly like one of this group's own
     * suites. A runner that observed only 2 of its own 3 assigned suites, plus 3 suites belonging to
     * other groups, must record 2 and stay short of complete. Counting the raw observed set instead
     * would see 5, satisfy {@code 5 >= 3} on the first persist, complete the group, release the
     * barrier and let the build seal on an edge set this runner never finished writing.
     */
    @Test
    void distributedRunnerDoesNotCountSuitesObservedThatBelongToAnotherGroup() {
        // given - 3 suites assigned to this group, of which this JVM observed 2, plus 3 foreign ones
        persistPlanWithOneGroupOfSuites(RUN_ID, 3);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        TestRunResult resultWithForeignSuites = makeResultWithForeignSuitesObserved();

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), resultWithForeignSuites, context);
        DistributedRunCompleter.completeAndSeal(dataStore, context,
                TestSuiteRunnabilityClassifier.disabled(), true, true,
                System.currentTimeMillis());

        // then
        assertEquals(Collections.singletonList(new HashSet<>(Arrays.asList(
                        "com.example.Suite0Test", "com.example.Suite1Test"))),
                dataStore.observedSuitesReported,
                "the progress report must name only this group's own observed suites, never the "
                        + "foreign suites Tia disabled for other groups");
        DistributedRunGroup group = readGroup(RUN_ID, 0);
        assertEquals(2, group.getSuitesObserved(),
                "only the observed suites assigned to this group may count (2), not the raw observed "
                        + "set including the 3 suites Tia disabled for other groups (5)");
        assertEquals(DistributedRunGroupStatus.CLAIMED, group.getStatus(),
                "a group that observed only 2 of its 3 assigned suites must not complete, however "
                        + "many foreign suites its JVM also saw");
    }

    /**
     * Build a run result in the shape a Maven distributed runner actually produces: its observed set
     * holds part of its own group's assignment plus every suite Tia deselected onto another group,
     * since Tia disables those rather than filtering them out and the engine still reports them as
     * skipped.
     *
     * @return a result observing 2 of the group's 3 assigned suites and 3 suites it was never
     *         assigned
     */
    private TestRunResult makeResultWithForeignSuitesObserved() {
        Set<String> runnerSuites = new HashSet<>(Arrays.asList(
                "com.example.Suite0Test", "com.example.Suite1Test", "com.example.Suite2Test"));
        Set<String> observed = new HashSet<>(Arrays.asList(
                "com.example.Suite0Test", "com.example.Suite1Test",
                "com.example.OtherGroupATest", "com.example.OtherGroupBTest",
                "com.example.OtherGroupCTest"));

        return new TestRunResult(new HashMap<String, TestSuiteTracker>(), new HashSet<String>(),
                runnerSuites, observed, observed, new HashMap<Integer, MethodImpactTracker>(),
                new TestStats(), null, 0, TestRunResultFixture.syntheticPlanOutcome(2, 0), TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * <b>A runner that executed none of its assigned suites writes no mapping for them.</b> The
     * damage this prevents is worse here than on a single host: with no test-classes directory list
     * configured, {@code runnerTestSuites} is this JVM's own observations, so on an empty run it is
     * empty - and {@code removeDeletedTestSuites} reads an empty runner set as "every tracked suite
     * has been deleted from the repository" and deletes the project's whole stored mapping.
     *
     * <p>The build-level guard in {@code DistributedRunSealer} cannot cover this: it runs after the
     * barrier, by which point the deletion has happened, and in this very shape it never runs at all -
     * a runner that observed nothing never satisfies the completeness guard, so its group never
     * completes and no sealer is elected.
     */
    @Test
    void aRunnerThatRanNoneOfItsAssignedSuitesDoesNotDeleteTheTrackedMapping() {
        // given - two tracked suites, both assigned to this runner's group, and a runner that ran
        // neither and observed neither (the no-directory-list shape)
        seedTrackedSuites("com.example.SomeTest", "com.example.FailedTest");
        persistPlan(RUN_ID, 1);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), emptyRunnerResult(new HashSet<String>()), context);

        // then
        Map<String, TestSuiteTracker> tracked = dataStore.getTestSuitesTracked();
        assertTrue(tracked.containsKey("com.example.SomeTest"));
        assertTrue(tracked.containsKey("com.example.FailedTest"),
                "an empty runner proves nothing about deletion, so the mapping must survive");
    }

    /**
     * The other half of the same write. With a directory list configured the runner does know the
     * suites still exist, so nothing is deleted - but every suite it was given now looks
     * "selected, discovered, did not execute", which is the shape that marks a suite disabled in
     * source. Flagging them all off one misconfigured build would feed the sealer's ignored-suite
     * count and can flip a later build's all-tests-run decision.
     */
    @Test
    void aRunnerThatRanNoneOfItsAssignedSuitesDoesNotFlagThemDeveloperDisabled() {
        // given - the same two suites, discovered on disk this time, and executed by nobody
        seedTrackedSuites("com.example.SomeTest", "com.example.FailedTest");
        persistPlan(RUN_ID, 1);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);
        Set<String> discovered = new HashSet<>(Arrays.asList("com.example.SomeTest",
                "com.example.FailedTest"));

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), emptyRunnerResult(discovered), context);

        // then
        Map<String, TestSuiteTracker> tracked = dataStore.getTestSuitesTracked();
        assertEquals(false, tracked.get("com.example.SomeTest").isDeveloperDisabled());
        assertEquals(false, tracked.get("com.example.FailedTest").isDeveloperDisabled());
    }

    /**
     * A previously-failed suite stays in the force-run set, for the same reason it does on the
     * single-host path: the failed set is maintained by removing this runner's selection and adding
     * back what failed, and an empty runner failed nothing only because it ran nothing.
     */
    @Test
    void aRunnerThatRanNoneOfItsAssignedSuitesLeavesTheFailedSetAlone() {
        // given - a suite that failed on an earlier build and is in this runner's selection again
        seedTrackedSuites("com.example.SomeTest", "com.example.FailedTest");
        dataStore.persistTestSuitesFailed(Collections.emptySet(), new HashSet<>(Arrays.asList("com.example.FailedTest")));
        persistPlan(RUN_ID, 1);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), emptyRunnerResult(new HashSet<String>()), context);

        // then
        assertTrue(dataStore.getTestSuitesFailed().contains("com.example.FailedTest"),
                "a suite that failed earlier must stay force-run until a run actually passes it");
    }

    /**
     * Progress is still reported. The group's counters and duration are facts about this runner
     * whatever it managed to run, and reporting them is what lets the barrier release so the build can
     * reach the sealer - which is the only place an empty <em>build</em> can be recognised. Withholding
     * the report instead would hang the build on a group that never closes.
     */
    @Test
    void aRunnerThatRanNoneOfItsAssignedSuitesStillReportsItsGroupProgress() {
        // given
        seedTrackedSuites("com.example.SomeTest", "com.example.FailedTest");
        persistPlan(RUN_ID, 1);
        DistributedRunnerContext context = claimGroup(RUN_ID, RUNNER_KEY);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), emptyRunnerResult(new HashSet<String>()), context);

        // then
        DistributedRunGroup group = readGroup(RUN_ID, 0);
        assertEquals(0, group.getSuitesRan());
        assertNotNull(group.getActualDurationMs(), "the runner's duration is still its own to report");
        assertEquals(1, Collections.frequency(dataStore.callOrder, "reportGroupProgress"));
    }

    /**
     * Build the result a runner produces when it executed none of the suites it was given: no
     * trackers, no failures, a non-empty selection, and nothing observed.
     *
     * @param runnerTestSuites the suites the runner still considers to exist - empty when no
     *                         test-classes directory list is configured, the discovered set when one is
     * @return the empty runner's result
     */
    private TestRunResult emptyRunnerResult(final Set<String> runnerTestSuites) {
        Set<String> selected = new HashSet<>(Arrays.asList("com.example.SomeTest",
                "com.example.FailedTest"));
        return new TestRunResult(new HashMap<String, TestSuiteTracker>(), new HashSet<String>(),
                runnerTestSuites, new HashSet<String>(), selected,
                new HashMap<Integer, MethodImpactTracker>(), new TestStats(), null, 3, TestRunResultFixture.syntheticPlanOutcome(0, 0),
                TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * Store the given suite names as tracked, so a deletion or a flag change made by the persist is
     * visible when they are read back.
     *
     * @param suiteNames the suite names to track
     */
    private void seedTrackedSuites(final String... suiteNames) {
        Map<String, TestSuiteTracker> tracked = new HashMap<>();
        for (String suiteName : suiteNames) {
            tracked.put(suiteName, new TestSuiteTracker(suiteName));
        }
        dataStore.persistTestSuites(tracked);
    }

    /**
     * Build and persist a distributed run plan, which also clears any previously planned run - the
     * supersession a straggler runner has to survive. Group 0 - the one every single-runner test in
     * this file claims - is assigned exactly the two suite names {@link #makeResult()} reports as
     * observed, so the completeness guard's intersection against the group's own assignment is
     * non-empty and these tests exercise a real completion rather than the vacuous "any suite
     * observed, regardless of name" shape the guard used to allow.
     *
     * @param runId the run identifier to plan under
     * @param groupCount how many groups the plan is split into
     */
    private void persistPlan(final String runId, final int groupCount) {
        List<DistributedRunGroup> groups = new ArrayList<>();
        Map<Integer, List<String>> suites = new HashMap<>();
        for (int i = 0; i < groupCount; i++) {
            groups.add(DistributedRunGroup.pending(runId, i, 1000L));
            if (i == 0) {
                suites.put(i, Arrays.asList("com.example.SomeTest", "com.example.FailedTest"));
            } else {
                suites.put(i, Arrays.asList("com.example.Suite" + i + "Test"));
            }
        }
        DistributedRun run = DistributedRun.open(runId, "main", PLAN_COMMIT, groupCount, groupCount, null,
                1000L * groupCount, 1234L, SelectionMode.SELECTIVE, null, true);
        dataStore.persistDistributedRunPlan(new DistributedRunPlan(run, groups, suites, null));
    }

    /**
     * Build and persist a single-group plan with {@code suiteCount} suites all assigned to that one
     * group, so the completeness guard has a concrete assigned count to compare the reported
     * observed count against.
     *
     * @param runId the run identifier to plan under
     * @param suiteCount how many suites to assign to the run's one group
     */
    private void persistPlanWithOneGroupOfSuites(final String runId, final int suiteCount) {
        List<DistributedRunGroup> groups = new ArrayList<>();
        groups.add(DistributedRunGroup.pending(runId, 0, 1000L));
        List<String> suiteNames = new ArrayList<>();
        for (int i = 0; i < suiteCount; i++) {
            suiteNames.add("com.example.Suite" + i + "Test");
        }
        Map<Integer, List<String>> suites = new HashMap<>();
        suites.put(0, suiteNames);
        DistributedRun run = DistributedRun.open(runId, "main", PLAN_COMMIT, 1, 1, null, 1000L, 1234L, SelectionMode.SELECTIVE, null, true);
        dataStore.persistDistributedRunPlan(new DistributedRunPlan(run, groups, suites, null));
    }

    /**
     * Claim a group for a runner key and wrap the result in the context a runner hands to the
     * persist, so tests start from the state a real runner reaches before it runs its tests.
     *
     * @param runId the run to claim from
     * @param runnerKey the identity to claim under
     * @return the claimed runner's context
     */
    private DistributedRunnerContext claimGroup(final String runId, final String runnerKey) {
        DistributedRunGroup claimed = dataStore.claimNextPendingGroup(runId, runnerKey, 5000L);
        assertNotNull(claimed, "test setup expects a group to be available to claim");
        return DistributedRunnerContext.forClaimedGroup(runId, runnerKey, claimed.getGroupNumber());
    }

    /**
     * Read one group of a run back from the store.
     *
     * @param runId the run the group belongs to
     * @param groupNumber the group's zero-based index within the run
     * @return the stored group
     */
    private DistributedRunGroup readGroup(final String runId, final int groupNumber) {
        for (DistributedRunGroup group : dataStore.readDistributedRunGroups(runId)) {
            if (group.getGroupNumber() == groupNumber) {
                return group;
            }
        }
        throw new IllegalStateException("no group " + groupNumber + " in run " + runId);
    }

    /**
     * Build a run result shaped like one group's worth of work: one mapped suite carrying coverage
     * (so the mapping write actually reaches the edge tables), one method tracker to stage, one
     * failed suite, and two suites the plan finished.
     *
     * @return a populated result for the distributed persist path
     */
    private TestRunResult makeResult() {
        Map<String, TestSuiteTracker> trackers = new HashMap<>();
        TestSuiteTracker tracker = new TestSuiteTracker("com.example.SomeTest");
        tracker.setClassesImpacted(Collections.singletonList(new ClassImpactTracker(
                "com/example/Some.java", new HashSet<>(Collections.singletonList(42)))));
        trackers.put("com.example.SomeTest", tracker);

        Map<Integer, MethodImpactTracker> methodTrackers = new HashMap<>();
        methodTrackers.put(42, new MethodImpactTracker("com/example/Some.someMethod.()V", 1, 10));

        Set<String> failed = new HashSet<>(Collections.singletonList("com.example.FailedTest"));
        Set<String> runnerSuites = new HashSet<>(Arrays.asList("com.example.SomeTest",
                "com.example.FailedTest"));
        Set<String> selected = new HashSet<>(Arrays.asList("com.example.SomeTest",
                "com.example.FailedTest"));

        return new TestRunResult(trackers, failed, runnerSuites, runnerSuites, selected,
                methodTrackers, new TestStats(), null, 3, TestRunResultFixture.planOutcome(runnerSuites, failed),
                TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * Build the result of a later test plan in the same JVM as {@code earlier}: same trackers, JVM
     * contribution and run identity, with this plan's own outcome.
     *
     * @param earlier the result of the JVM's earlier plan
     * @param plan what the later plan did
     * @return the later plan's result
     */
    private static TestRunResult nextPlanOf(final TestRunResult earlier, final TestPlanOutcome plan) {
        return new TestRunResult(earlier.getTestSuiteTrackers(), earlier.getTestSuitesFailed(),
                earlier.getRunnerTestSuites(), earlier.getSuitesObserved(), earlier.getSelectedTests(),
                earlier.getMethodTrackersFromTestRun(), earlier.getTestStats(), null,
                earlier.getIgnoredTestSuiteCount(), plan, TestRunSelectionDetails.empty(),
                earlier.getJvmContribution(), earlier.getRunIdentity());
    }

    /**
     * Build a run result carrying suites whose run times were measured, as a listener with
     * a mapping-owning listener leaves them: each tracker's {@code avgRunTime} holds that suite's own
     * measured duration by the time the test plan has finished.
     *
     * @param suiteRunTimesMs the measured run time of each suite, one suite per value
     * @return a result whose trackers carry those run times
     */
    private TestRunResult makeResultWithSuiteRunTimes(final long... suiteRunTimesMs) {
        Map<String, TestSuiteTracker> trackers = new HashMap<>();
        Set<String> suiteNames = new HashSet<>();
        for (int i = 0; i < suiteRunTimesMs.length; i++) {
            String suiteName = "com.example.Suite" + i + "Test";
            TestSuiteTracker tracker = new TestSuiteTracker(suiteName);
            tracker.getTestStats().setAvgRunTime(suiteRunTimesMs[i]);
            trackers.put(suiteName, tracker);
            suiteNames.add(suiteName);
        }

        return new TestRunResult(trackers, new HashSet<String>(), suiteNames, suiteNames, suiteNames,
                new HashMap<Integer, MethodImpactTracker>(), new TestStats(), null, 0,
                TestRunResultFixture.syntheticPlanOutcome(suiteRunTimesMs.length, 0), TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * Build the result a runner that executed nothing produces - what a surplus runner reports.
     *
     * @return an empty result for the surplus-runner path
     */
    private TestRunResult makeEmptyResult() {
        return new TestRunResult(new HashMap<String, TestSuiteTracker>(), new HashSet<String>(),
                new HashSet<String>(), new HashSet<String>(), new HashSet<String>(),
                new HashMap<Integer, MethodImpactTracker>(), new TestStats(), null, 0, TestRunResultFixture.syntheticPlanOutcome(0, 0),
                TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * Build a run result demonstrating the fix this change makes: {@code runnerTestSuites} (the
     * deletion-detection set, which on Maven can be a project-wide {@code testClassesDir} scan)
     * reports all 3 of the group's assigned suites, while {@code suitesObserved} - what this JVM
     * actually saw finish or skip - reports only 2 of them, the shape a runner that has not yet
     * finished its group produces.
     *
     * @return a result whose {@code suitesObserved} is a strict subset of its {@code runnerTestSuites}
     */
    private TestRunResult makeResultWithPartialObservation() {
        Set<String> runnerSuites = new HashSet<>(Arrays.asList(
                "com.example.Suite0Test", "com.example.Suite1Test", "com.example.Suite2Test"));
        Set<String> observed = new HashSet<>(Arrays.asList(
                "com.example.Suite0Test", "com.example.Suite1Test"));

        return new TestRunResult(new HashMap<String, TestSuiteTracker>(), new HashSet<String>(),
                runnerSuites, observed, observed, new HashMap<Integer, MethodImpactTracker>(),
                new TestStats(), null, 0, TestRunResultFixture.syntheticPlanOutcome(2, 0), TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * An embedded-H2 {@link JdbcDataStore} that records the order of the write calls this test
     * asserts on. Subclassing rather than decorating keeps every other operation - including the
     * distributed plan, claim and staging reads these tests depend on - working against the real
     * store with no delegation boilerplate to drift out of date.
     */
    private static final class RecordingDataStore extends JdbcDataStore {

        private final List<String> callOrder = new ArrayList<>();
        private final List<Set<String>> observedSuitesReported = new ArrayList<>();

        /**
         * Open an embedded H2 store under a test-owned directory, in the same per-branch schema
         * the other persistence tests use.
         *
         * @param databaseDir the directory to hold the embedded database files
         */
        RecordingDataStore(final File databaseDir) {
            super(new H2Dialect(),
                    new H2ConnectionProvider(H2ConnectionSettings.embedded(databaseDir.getAbsolutePath())),
                    BranchSchema.schemaName("test", null), true);
        }

        /**
         * Record and delegate the core-row write.
         *
         * @param tiaData the core data to write
         */
        @Override
        public void persistCoreData(final TiaData tiaData) {
            callOrder.add("persistCoreData");
            super.persistCoreData(tiaData);
        }

        /**
         * Record and delegate the full suite mapping write.
         *
         * @param testSuites the suites whose rows and edges to write
         */
        @Override
        public void persistTestSuites(final Map<String, TestSuiteTracker> testSuites) {
            callOrder.add("persistTestSuites");
            super.persistTestSuites(testSuites);
        }

        /**
         * Record and delegate the failed-suite set write.
         *
         * @param testSuitesFailed the failed suite names to store
         */
        @Override
        public void persistTestSuitesFailed(final Set<String> suitesToClear, final Set<String> suitesFailed) {
            callOrder.add("persistTestSuitesFailed");
            super.persistTestSuitesFailed(suitesToClear, suitesFailed);
        }

        /**
         * Record and delegate the method catalogue write, which no distributed runner may make.
         *
         * @param methodsTracked the catalogue to write
         */
        @Override
        public void persistSourceMethods(final Map<Integer, MethodImpactTracker> methodsTracked) {
            callOrder.add("persistSourceMethods");
            super.persistSourceMethods(methodsTracked);
        }

        /**
         * Record and delegate the seal bundle, which only a single-host run or a run's elected
         * sealer may write.
         *
         * @param sealedRunData the bundle to write
         */
        @Override
        public void persistSealedRunData(final SealedRunData sealedRunData) {
            callOrder.add("persistSealedRunData");
            super.persistSealedRunData(sealedRunData);
        }

        /**
         * Record and delegate the history-row write.
         *
         * @param entry the history entry to write
         */
        @Override
        public void persistTestRunHistoryEntry(final TestRunHistoryEntry entry) {
            callOrder.add("persistTestRunHistoryEntry");
            super.persistTestRunHistoryEntry(entry);
        }

        /**
         * Record and delegate the staging write a distributed runner makes in place of the
         * catalogue.
         *
         * @param runId the run to stage under
         * @param methodsTracked the trackers this runner observed
         */
        @Override
        public void persistStagedMethodTrackers(final String runId,
                                                final Map<Integer, MethodImpactTracker> methodsTracked,
                                                Set<Integer> coveredMethodIds) {
            callOrder.add("persistStagedMethodTrackers");
            super.persistStagedMethodTrackers(runId, methodsTracked, coveredMethodIds);
        }

        /**
         * Record and delegate the progress report, which is not subject to the "last write"
         * ordering the group completion is.
         *
         * @param runId the run the group belongs to
         * @param groupNumber the group's zero-based index within the run
         * @param runnerKey the calling runner's identity
         * @param suitesObserved the group's suites observed so far, each flagged observed; recorded
         *                       so a test can assert exactly which names the persist reported
         * @param contributions the runner JVM's contribution rows
         * @return true when the guarded update applied, false when the claim is no longer live
         */
        @Override
        public boolean reportGroupProgress(final String runId, final int groupNumber,
                                           final String runnerKey, final Set<String> suitesObserved,
                                           final List<TestRunContribution> contributions) {
            callOrder.add("reportGroupProgress");
            observedSuitesReported.add(new HashSet<>(suitesObserved));
            return super.reportGroupProgress(runId, groupNumber, runnerKey, suitesObserved, contributions);
        }

        /**
         * Record and delegate the group completion, the write that must come last.
         *
         * @param runId the run the group belongs to
         * @param groupNumber the group's zero-based index within the run
         * @param runnerKey the calling runner's identity
         * @param completedAtMs UTC epoch millis of the completion
         * @param unrunnableSuites suites proven never runnable, flagged before the guarded update
         * @return the updated group, or null when the claim is no longer live
         */
        @Override
        public DistributedRunGroup completeGroup(final String runId, final int groupNumber,
                                                 final String runnerKey, final long completedAtMs,
                                                 final Set<String> unrunnableSuites) {
            callOrder.add("completeGroup");
            return super.completeGroup(runId, groupNumber, runnerKey, completedAtMs, unrunnableSuites);
        }

        /**
         * Record and delegate the deletion of suites the runner no longer discovers.
         *
         * @param testSuites the suite names to delete
         */
        @Override
        public void deleteTestSuites(final Set<String> testSuites) {
            callOrder.add("deleteTestSuites");
            super.deleteTestSuites(testSuites);
        }
    }
}
