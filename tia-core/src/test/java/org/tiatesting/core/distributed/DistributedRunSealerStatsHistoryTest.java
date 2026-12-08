package org.tiatesting.core.distributed;

import org.tiatesting.core.model.TestRunContribution;
import org.tiatesting.core.testrunner.TestJvmContribution;
import org.tiatesting.core.testrunner.TestRunResultFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.model.ClassImpactTracker;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunPlan;
import org.tiatesting.core.model.MethodImpactTracker;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.SelectionMode;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TestRunTrigger;
import org.tiatesting.core.model.TestStats;
import org.tiatesting.core.model.TestSuiteTracker;
import org.tiatesting.core.model.TiaData;
import org.tiatesting.core.model.TrackedLibrary;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;
import org.tiatesting.core.testrunner.RunAttempt;
import org.tiatesting.core.testrunner.RunEnvironment;
import org.tiatesting.core.testrunner.TestRunResult;
import org.tiatesting.core.testrunner.TestRunnerService;
import org.tiatesting.core.testrunner.TestSuiteRunnabilityClassifier;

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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cover the build-level figures the sealer records once for a whole distributed build: its single
 * history row, the Tia-level stats no runner may write, and the all-tests-run baseline that savings
 * are measured against.
 *
 * <p>Two durations are recorded and they are not interchangeable. The <b>serial-equivalent</b>
 * duration - the sum of every group's test time - is the primary one, because it is what the same
 * selection would have cost on one host and therefore what keeps savings meaning "time saved by not
 * running unimpacted tests" whether or not the build was distributed. The <b>wall clock</b> - the
 * slowest group - is recorded alongside so the user can see what the build actually took, but never
 * as the primary figure: that would credit Tia with the parallelism the CI system provided and would
 * silently change what {@code avgRunTime} means the moment distributed mode was switched on.
 *
 * <p>The baseline repair matters just as much. A single-host run only advances the all-tests
 * baseline when it ignored zero suites, and no runner in a split build ever ignores zero suites - so
 * without the union check here, switching a project to distributed mode would freeze the baseline
 * and savings would decay into meaninglessness with nothing failing to say so.
 */
class DistributedRunSealerStatsHistoryTest {

    private static final String RUN_ID = "run-1";
    private static final String RUNNER_A = "runner-a";
    private static final String RUNNER_B = "runner-b";
    private static final String PLAN_COMMIT = "plan-commit";
    private static final String LIB = "com.example:lib";
    private static final long PLANNED_AT_MS = 1_700_000_000_000L;

    private JdbcDataStore dataStore;
    private File tempDir;

    /**
     * Create a fresh embedded H2 store in its own temp directory and seed a known prior commit, so
     * every test starts from a build that has already recorded something.
     *
     * @throws Exception if the temp directory cannot be created or the schema bootstrap fails
     */
    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-distributed-sealer-stats-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new JdbcDataStore(new H2Dialect(),
                new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())),
                BranchSchema.schemaName("test", null), true);
        dataStore.getTiaData();

        TiaData tiaData = dataStore.getTiaCore();
        tiaData.setCommitValue("prior-commit");
        tiaData.setBranch("prior-branch");
        tiaData.setLastUpdated(Instant.now());
        dataStore.persistCoreData(tiaData);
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
     * One distributed build produces one history row carrying the whole build's figures: the serial
     * duration as the primary one, the wall clock alongside it, and the group count and run id that
     * say the row describes a split build.
     */
    @Test
    void theSealWritesOneHistoryRowCarryingTheWholeBuildsFigures() {
        // given - two groups that between them ran 5 of the 8 tracked suites
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 2), trackedSuiteNames(2, 5)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 3, 1);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size(), "a distributed build writes exactly one history row");
        TestRunHistoryEntry entry = history.get(0);
        assertEquals(8_000L, entry.getDurationMs(),
                "the primary duration must be the serial-equivalent time - the sum of the groups");
        assertEquals(Long.valueOf(5_000L), entry.getWallClockMs(),
                "the wall clock must be the slowest group, recorded alongside rather than instead");
        assertEquals(Integer.valueOf(2), entry.getGroupCount(), "the row must record the group count");
        assertEquals(RUN_ID, entry.getRunId(), "the row must name the distributed run it summarises");
        assertEquals(5, entry.getNumSuitesRan(), "the suites ran must be summed across the groups");
        assertEquals(1, entry.getNumSuitesFailed(), "the failed suites must be summed across the groups");
        assertEquals(3, entry.getNumSuitesIgnored(),
                "the ignored count is the tracked suites the build did not run");
        assertEquals(PLAN_COMMIT, entry.getCommit(), "the row must carry the sealed commit");
        assertEquals("main", entry.getBranch(), "the row must carry the build's branch");
    }

    /**
     * The history row is stamped with the moment the build was planned, not the moment the last
     * runner happened to finish. Every runner shares that one timestamp, so the row describes the
     * build rather than whichever job was slowest.
     */
    @Test
    void theHistoryRowIsStampedWithTheTimeTheBuildWasPlanned() {
        // given
        seedTrackedSuites(2, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        assertEquals(PLANNED_AT_MS, dataStore.readTestRunHistory().get(0).getRunTimestampMs(),
                "the build's history row must be stamped with the time its plan was written");
    }

    /**
     * Two runners driven through the real persist flow produce one row between them, not one each.
     * A row per runner would multiply the history, and every savings total computed off it, by the
     * fan-out.
     */
    @Test
    void twoRunnersPersistingProduceOneRowBetweenThemRatherThanOneEach() {
        // given
        persistPlan(RUN_ID, Arrays.asList(Collections.singletonList("com.example.ATest"),
                Collections.singletonList("com.example.BTest")));
        TestRunnerService service = new TestRunnerService(dataStore);
        DistributedRunnerContext firstRunner = claim(RUN_ID, RUNNER_A);
        DistributedRunnerContext lastRunner = claim(RUN_ID, RUNNER_B);

        // when - each runner persists and then the build tool makes its explicit completion
        service.persistTestRunData(true, true, PLAN_COMMIT, "main",
                System.currentTimeMillis(), runResultFor("com.example.ATest", "com/example/A.java",
                        101, "com/example/A.a.()V"), firstRunner);
        DistributedRunCompleter.completeAndSeal(dataStore, firstRunner,
                TestSuiteRunnabilityClassifier.disabled(), true, true,
                System.currentTimeMillis());
        service.persistTestRunData(true, true, PLAN_COMMIT, "main",
                System.currentTimeMillis(), runResultFor("com.example.BTest", "com/example/B.java",
                        202, "com/example/B.b.()V"), lastRunner);
        DistributedRunCompleter.completeAndSeal(dataStore, lastRunner,
                TestSuiteRunnabilityClassifier.disabled(), true, true,
                System.currentTimeMillis());

        // then
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size(), "two runners must produce one build-level row: " + history);
        assertEquals(RUN_ID, history.get(0).getRunId(), "and it must be the build's row");
        assertEquals(Integer.valueOf(2), history.get(0).getGroupCount(),
                "the one row must describe both groups");
    }

    /**
     * Savings are measured against the serial-equivalent duration, so they stay comparable with the
     * single-host rows either side of them. Measuring them against the wall clock would report the
     * CI system's parallelism as time Tia saved.
     */
    @Test
    void savingsAreComputedFromTheSerialDurationNotTheWallClock() {
        // given - a 20s full-suite baseline and a build that ran 2 of 8 suites in 3s + 5s
        seedAllTestsBaseline(20_000L);
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 1), trackedSuiteNames(1, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(12_000L, entry.getTimeSavingsMs(),
                "savings must be the baseline minus the serial duration (20s - 8s), not minus the "
                        + "5s wall clock");
        assertEquals(60, entry.getSavingsPercent(), "the percentage must follow the same figure");
    }

    /**
     * Wall-clock savings spread the full-suite baseline across every group the build had available,
     * not just the ones it used, and subtract the build's wall clock. A 60s suite on a pool of six
     * machines would take roughly 10s end to end, so a build that needed one group for 2s saved 8s
     * of wall clock - while its serial savings are the full 58s of machine time.
     */
    @Test
    void wallClockSavingsSpreadTheBaselineAcrossEveryGroupAvailable() {
        // given - a 60s baseline, and a build that used 1 of 6 available groups for 2s
        seedAllTestsBaseline(60_000L);
        seedTrackedSuites(8, 0);
        persistPlanWithRunDetails(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 1)), 6,
                false, null);
        completeGroup(RUN_ID, 0, RUNNER_A, 2_000L, 1, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(Integer.valueOf(1), entry.getGroupCount());
        assertEquals(Integer.valueOf(6), entry.getGroupsAvailable());
        assertEquals(58_000L, entry.getTimeSavingsMs(), "serial savings: 60s - 2s");
        assertEquals(8_000L, entry.getWallClockSavingsMs(), "wall-clock savings: 60s / 6 - 2s");
        assertEquals(80, entry.getWallClockSavingsPercent(), "8s of the 10s spread baseline");
    }

    /**
     * The build's history row carries the run source the plan step recorded, not the one the
     * sealing runner's JVM would detect. The seal runs wherever the last group finished - often a
     * container that inherits none of the CI system's marker variables and would label a CI build
     * LOCAL - while the plan step runs on the CI agent itself.
     */
    @Test
    void theHistoryRowCarriesTheRunSourceThePlanRecorded() {
        // given - a label neither detection outcome could produce
        seedTrackedSuites(1, 0);
        persistPlanWithRunDetails(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 1)), 1,
                false, "NIGHTLY");
        completeGroup(RUN_ID, 0, RUNNER_A, 2_000L, 1, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals("NIGHTLY", entry.getRunOrigin().getRunSource(),
                "the planned run source must win over the sealing JVM's own detection");
        assertNull(entry.getRunOrigin().getHostName(),
                "a distributed build must not be attributed to the sealing host");
    }

    /**
     * A run planned before the source was recorded has none on its row, and its history row falls
     * back to the sealing JVM's own detection - the behaviour before the plan recorded it.
     */
    @Test
    void theHistoryRowFallsBackToDetectionWhenThePlanRecordedNoRunSource() {
        // given
        seedTrackedSuites(1, 0);
        persistPlanWithRunDetails(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 1)), 1,
                false, null);
        completeGroup(RUN_ID, 0, RUNNER_A, 2_000L, 1, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(RunEnvironment.runSource(), entry.getRunOrigin().getRunSource());
    }

    /**
     * The Tia-level stats are incremented once for the whole build, from the aggregated figures. No
     * runner writes them - the commit stamp and the stats share the core row and the stamp belongs
     * to the sealer - so if the sealer did not do this, a distributed build would silently record
     * no Tia-level stats at all.
     */
    @Test
    void theTiaLevelStatsAreIncrementedOnceForTheWholeBuild() {
        // given
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 1), trackedSuiteNames(1, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(1L, stats.getNumRuns(), "the build counts as one run, not one per runner");
        assertEquals(8_000L, stats.getAvgRunTime(),
                "the selected-run average must fold in the serial-equivalent duration");
        assertEquals(1L, stats.getNumSuccessRuns(), "a build with no failed suites is a success");
        assertEquals(0L, stats.getNumFailRuns(), "a build with no failed suites is not a failure");
    }

    /**
     * A build in which any group reported a failed suite counts once as a failed run, matching what
     * a single-host run records for the same outcome.
     */
    @Test
    void aBuildWithAFailedSuiteInAnyGroupCountsOnceAsAFailedRun() {
        // given
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 1), trackedSuiteNames(1, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 1);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(0L, stats.getNumSuccessRuns(), "a build with a failed suite is not a success");
        assertEquals(1L, stats.getNumFailRuns(), "and it counts once, not once per group");
    }

    /**
     * A build that does not own mapping updates writes nothing to the core row: not the commit, not
     * the branch, and - since the stats follow the mapping - not the stats either. That mirrors the
     * single-host path, where such a run returns from the seal without writing at all.
     */
    @Test
    void aNonMappingBuildWritesNothingToTheCoreRow() {
        // given
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 1)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(false, true, 9000L);

        // then
        TiaData reloaded = dataStore.getTiaCore();
        assertEquals(0L, reloaded.getTestStats().getNumRuns(),
                "a build that does not own the mapping must not contribute run stats");
        assertEquals(0L, reloaded.getTestStats().getAvgRunTime(),
                "and must not move the average");
        assertEquals("prior-commit", reloaded.getCommitValue(),
                "and must not advance the stored commit");
    }

    /**
     * A build that is not recording history writes no row, while still sealing and still recording
     * its stats.
     */
    @Test
    void aBuildThatIsNotRecordingHistoryWritesNoRow() {
        // given
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 1)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, false, 9000L);

        // then
        assertTrue(dataStore.readTestRunHistory().isEmpty(),
                "history logging was off, so the build must write no row");
        assertEquals(1L, dataStore.getTiaCore().getTestStats().getNumRuns(),
                "the stats are a separate concern and must still be recorded");
    }

    /**
     * The seal counts an executed run against each method a runner staged as covered, not against
     * every method it staged a tracker for: a runner stages the trackers of every method in each
     * covered class, including ones its suites loaded but didn't execute.
     */
    @Test
    void theSealCountsAnExecutedRunOnlyForStagedCoveredMethods() {
        // given - methods 100 and 101 catalogued; the runner staged trackers for both but only
        // executed method 100
        seedTrackedSuites(2, 0);
        Map<Integer, MethodImpactTracker> catalogue = new HashMap<>();
        catalogue.put(100, new MethodImpactTracker("com/example/Source0.method.()V", 1, 5));
        catalogue.put(101, new MethodImpactTracker("com/example/Source1.method.()V", 1, 5));
        dataStore.persistSourceMethods(catalogue);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 1)));
        dataStore.persistStagedMethodTrackers(RUN_ID, catalogue, Collections.singleton(100));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, false, 9000L);

        // then
        Map<Integer, MethodImpactTracker> sealed = dataStore.getMethodsTracked();
        assertEquals(1L, sealed.get(100).getExecutedRunCount(),
                "the method a runner executed must be counted once for the build");
        assertEquals(0L, sealed.get(101).getExecutedRunCount(),
                "a method a runner only loaded must not be counted");
    }

    /**
     * The seal counts a triggered run against each catalogued method whose change the plan's
     * selection staged as a trigger, and does so even when the build is not recording history -
     * the per-method run stats belong to the seal, not to the history row.
     */
    @Test
    void theSealCountsATriggeredRunForEachTriggeringMethodWithoutHistory() {
        // given - two tracked suites covering methods 100 and 101, and a plan whose selection was
        // triggered by a change to method 100
        seedTrackedSuites(2, 0);
        Map<Integer, MethodImpactTracker> catalogue = new HashMap<>();
        catalogue.put(100, new MethodImpactTracker("com/example/Source0.method.()V", 1, 5));
        catalogue.put(101, new MethodImpactTracker("com/example/Source1.method.()V", 1, 5));
        dataStore.persistSourceMethods(catalogue);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 1)));
        dataStore.persistDistributedRunSelectionDetails(RUN_ID, new TestRunSelectionDetails(
                Collections.singletonList(new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD,
                        "com/example/Source0.method.()V", 100, 1)),
                0, 0, 0, 0, 0, 0, SelectionMode.SELECTIVE));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, false, 9000L);

        // then
        Map<Integer, MethodImpactTracker> sealed = dataStore.getMethodsTracked();
        assertEquals(1L, sealed.get(100).getTriggeredRunCount(),
                "the triggering method must be counted once for the build");
        assertEquals(0L, sealed.get(101).getTriggeredRunCount(),
                "a method that did not trigger the build must not be counted");
    }

    /**
     * <b>The overhead model.</b> Only a distributed build can separate the per-JVM cost a run pays
     * once from the per-suite cost every suite pays, because separating them needs two runs of the
     * same suites at different suite counts - and the sealer is where the second one is available.
     * The pair is solved and stored with the rest of the seal, so it survives to the next build's
     * estimate.
     *
     * <p>Three tracked suites at 100ms each against a 900ms baseline leave 600ms of whole-run
     * overhead. Two groups of one suite that took 500ms and 300ms for 100ms of suite time each leave
     * 400ms and 200ms of per-group overhead, averaging 300ms. That is a capture of
     * (600 - 300) / (3 - 1) = 150ms per suite and a fixed cost of 300 - 150 = 150ms.
     */
    @Test
    void theSolvedOverheadModelIsStoredWithTheSeal() {
        // given
        seedTrackedSuitesWithAverages(3, 100L);
        seedAllTestsBaseline(900L);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 1), trackedSuiteNames(1, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 500L, 100L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 300L, 100L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(150L, stats.getFixedOverheadMs(),
                "the per-JVM cost must be solved from the build's groups and read back from the DB");
        assertEquals(150L, stats.getCaptureOverheadPerSuiteMs(),
                "the per-suite capture cost must be solved from the build's groups and read back "
                        + "from the DB");
        assertEquals(1L, stats.getNumOverheadMeasurements(),
                "the build contributes exactly one measurement to the rolling averages");
    }

    /**
     * A seed run contributes no measurement. Its single group is assigned no suite names because it
     * runs everything, so reading that assignment as a group that ran nothing would attribute the
     * whole of a full-suite run's overhead to the per-JVM term - and it is degenerate anyway, since
     * one group covering every suite restates the whole-run equation rather than adding to it.
     *
     * <p>The persisted seed-run flag is what decides, not the empty assignment: a nothing-impacted
     * build plans the same empty shape and means the opposite thing.
     */
    @Test
    void aSeedRunContributesNoOverheadMeasurement() {
        // given
        seedTrackedSuitesWithAverages(3, 100L);
        seedAllTestsBaseline(900L);
        persistSeedRunPlan(RUN_ID);
        completeGroup(RUN_ID, 0, RUNNER_A, 500L, 100L, 3, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(0L, stats.getNumOverheadMeasurements(),
                "a seed run supplies no second equation, so it must not be folded in");
        assertEquals(0L, stats.getFixedOverheadMs(), "and no constant may be stored from it");
    }

    /**
     * A build whose measurements cannot be decomposed leaves the stored constants exactly as they
     * were. Writing a zero instead would drag both towards nothing and quietly undo every earlier
     * measurement, which matters more here than for a trend because they are consumed as constants.
     *
     * <p>The disqualification is the same one the serial-equivalent correction applies: a group that
     * ran suites but timed none of them has a duration that would read entirely as overhead. Suite
     * times are only recorded by a build that updates the mapping DB.
     */
    @Test
    void aBuildThatCannotBeDecomposedLeavesTheStoredOverheadModelAlone() {
        // given - an existing measurement, and a build whose first group timed no suites
        seedTrackedSuitesWithAverages(3, 100L);
        seedAllTestsBaseline(900L);
        seedOverheadModel(500L, 70L);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 1), trackedSuiteNames(1, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 500L, 0L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 300L, 100L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(500L, stats.getFixedOverheadMs(),
                "an unsolvable build must leave the previously measured fixed cost untouched");
        assertEquals(70L, stats.getCaptureOverheadPerSuiteMs(),
                "an unsolvable build must leave the previously measured capture cost untouched");
        assertEquals(1L, stats.getNumOverheadMeasurements(),
                "and must not count itself as a measurement");
    }

    /**
     * <b>The baseline repair.</b> When the groups between them ran every tracked suite, the build is
     * an all-tests run and its serial-equivalent duration becomes the full-suite baseline every
     * later run's savings are measured against. Without this, no distributed build could ever
     * advance the baseline, because no single runner in a split build ignores zero suites.
     */
    @Test
    void theBaselineAdvancesWhenTheGroupsBetweenThemRanEveryTrackedSuite() {
        // given - 4 tracked suites and two groups that between them ran all 4
        seedTrackedSuites(4, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 2), trackedSuiteNames(2, 4)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 2, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(8_000L, stats.getAllTestsRunTime(),
                "the union of the groups covered every tracked suite, so the baseline must advance "
                        + "to the serial-equivalent duration");
        assertEquals(1L, stats.getNumAllTestsRuns(), "and the build counts as one all-tests run");
        assertEquals(0L, stats.getAvgRunTime(),
                "an all-tests run must not pollute the selected-run average");
        assertEquals(0, dataStore.readTestRunHistory().get(0).getNumSuitesIgnored(),
                "an all-tests build ignored nothing");
        assertEquals(0L, dataStore.readTestRunHistory().get(0).getTimeSavingsMs(),
                "an all-tests build saved nothing, so its savings are zero");
        assertEquals(0L, dataStore.readTestRunHistory().get(0).getWallClockSavingsMs(),
                "and it saved no wall clock either");
    }

    /**
     * The baseline an all-tests distributed build sets charges each runner's fixed per-JVM overhead
     * <b>once</b>, not once per group. Every runner pays that cost - engine start-up, class loading,
     * the coverage dump - inside its measured window, and a single-host run of the same suites would
     * pay it once, so summing the groups whole inflates the baseline by one copy per extra runner.
     *
     * <p>This is the direction that does lasting damage: the baseline is what <em>every later</em>
     * savings figure is measured against, so an inflated one over-reports savings on every
     * subsequent build, not just this one.
     */
    @Test
    void theBaselineChargesTheRunnersFixedOverheadOnceNotOncePerGroup() {
        // given - two groups that between them ran all 4 tracked suites, each paying 3s of fixed
        // per-JVM overhead on top of its suite time
        seedTrackedSuites(4, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 2), trackedSuiteNames(2, 4)));
        completeGroup(RUN_ID, 0, RUNNER_A, 13_000L, 10_000L, 2, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 8_000L, 5_000L, 2, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(18_000L, stats.getAllTestsRunTime(),
                "the baseline must be the 15s of suite time plus one 3s overhead, not the 21s a "
                        + "plain sum of the two groups would charge");
        assertEquals(18_000L, dataStore.readTestRunHistory().get(0).getDurationMs(),
                "and the history row's duration must agree with the baseline it just set");
    }

    /**
     * The same correction on a partial build, seen through the figure the user actually reads. With
     * the overhead charged once per group the build's duration exceeds the full-suite baseline, and
     * since savings clamp at zero the build reports saving nothing at all - a build that really did
     * skip most of the suite. Charging the overhead once restores the real figure.
     */
    @Test
    void aPartialBuildsSavingsSurviveTheFixedOverheadBeingChargedOnce() {
        // given - a 20s baseline, 8 tracked suites, and a build that ran 2 of them across two
        // runners, each paying 3s of fixed overhead
        seedAllTestsBaseline(20_000L);
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 1), trackedSuiteNames(1, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 13_000L, 10_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 8_000L, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(18_000L, entry.getDurationMs(),
                "the build's duration must charge the 3s overhead once, not once per runner");
        assertEquals(2_000L, entry.getTimeSavingsMs(),
                "a plain sum would put the build at 21s against a 20s baseline and report zero "
                        + "savings for a build that skipped 6 of the 8 tracked suites");
    }

    /**
     * A build that ran only some of the tracked suites leaves the baseline where it was. The
     * baseline is the full-suite time, so folding a partial build's time into it would understate
     * the full-suite cost and quietly shrink every future savings figure.
     */
    @Test
    void theBaselineDoesNotAdvanceWhenTheBuildRanOnlySomeTrackedSuites() {
        // given - a 20s baseline, 8 tracked suites, and a build that ran 2 of them
        seedAllTestsBaseline(20_000L);
        seedTrackedSuites(8, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 1), trackedSuiteNames(1, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(20_000L, stats.getAllTestsRunTime(),
                "a partial build must leave the full-suite baseline alone");
        assertEquals(1L, stats.getNumAllTestsRuns(), "and must not count as an all-tests run");
        assertEquals(8_000L, stats.getAvgRunTime(),
                "its time belongs in the selected-run average instead");
    }

    /**
     * <b>A retry must not turn a partial build into an all-tests build.</b> A group's suites ran
     * count only its first-attempt contributions, so a retry - a rerun contribution - adds no suite
     * to them. It once accumulated
     * executions instead, and deriving the ignored count by subtracting it from the tracked suite
     * count let a partial build with enough reruns reach zero ignored suites and claim to have run
     * everything - folding its duration into the full-suite baseline permanently and advancing every
     * tracked library's mapping baseline as though every suite had been re-covered, an
     * under-selection path. This test pins both halves: the retry does not inflate the counter, and
     * the ignored count still comes from what the plan assigned, which no retry can move.
     */
    @Test
    void aRetriedGroupDoesNotInflateTheBuildIntoAnAllTestsRun() {
        // given - a tracked library, 4 tracked suites, and one group assigned only 2 of them
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        seedTrackedSuites(4, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 2)));
        assertNotNull(dataStore.claimNextPendingGroup(RUN_ID, RUNNER_A, 5000L),
                "test setup expects a group to be available to claim");

        // when - the runner reports its first attempt, which ran 2 suites and failed one, then its
        // retry of the failed suite, which passed
        Set<String> failed = Collections.singleton(trackedSuiteNames(0, 1).get(0));
        assertTrue(dataStore.reportGroupProgress(RUN_ID, 0, RUNNER_A, ObservedSuites.firstAssigned(dataStore, RUN_ID, 0, 2),
                Collections.singletonList(new TestRunContribution(RUN_ID, "jvm-a", false, 0, 2, failed,
                        Collections.<String>emptySet(), 3_000L, 0L, 1000L, 4000L))),
                "test setup expects the first attempt's report to be accepted");
        assertTrue(dataStore.reportGroupProgress(RUN_ID, 0, RUNNER_A, ObservedSuites.firstAssigned(dataStore, RUN_ID, 0, 2),
                Collections.singletonList(new TestRunContribution(RUN_ID, "jvm-a", true, 0, 1,
                        Collections.<String>emptySet(), failed, 1_000L, 0L, 4000L, 5000L))),
                "test setup expects the retry's report to be accepted");
        assertNotNull(dataStore.completeGroup(RUN_ID, 0, RUNNER_A, 6000L, Collections.<String>emptySet()),
                "test setup expects the completion to be accepted");
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        assertEquals(2, dataStore.readDistributedRunGroups(RUN_ID).get(0).getSuitesRan(),
                "the retry must not count the group's suites a second time");
        assertEquals(2, dataStore.readTestRunHistory().get(0).getNumSuitesIgnored(),
                "the ignored count must come from the plan's assignment, which the retry cannot move");
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(0L, stats.getNumAllTestsRuns(),
                "a partial build must not count as an all-tests run however often it retried");
        assertEquals(0L, stats.getAllTestsRunTime(),
                "and must not drag the full-suite baseline down to its own partial duration");
        assertEquals(4_000L, stats.getAvgRunTime(),
                "its time belongs in the selected-run average instead");
        assertNull(dataStore.readTrackedLibraries().get(LIB).getMappingBaselineCommit(),
                "a partial build did not re-cover the library, so its mapping baseline must not "
                        + "advance - doing so would silently under-select on the library's next build");
    }

    /**
     * A build whose runner retried a failed test writes two rows, as a single-host run does: the
     * first-attempt row describes the first attempt only, and the retry gets a rerun row credited no
     * savings and stamped when the retry started, so reports list it second.
     */
    @Test
    void aBuildWithARetryWritesAFirstAttemptRowAndARerunRow() {
        // given a one-group build whose runner failed A, then passed it in a Gradle retry JVM
        seedTrackedSuites(4, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 2)));
        assertNotNull(dataStore.claimNextPendingGroup(RUN_ID, RUNNER_A, 5000L),
                "test setup expects a group to be available to claim");
        Set<String> failed = Collections.singleton(trackedSuiteNames(0, 1).get(0));
        assertTrue(dataStore.reportGroupProgress(RUN_ID, 0, RUNNER_A, ObservedSuites.firstAssigned(dataStore, RUN_ID, 0, 2),
                Collections.singletonList(new TestRunContribution(RUN_ID, "jvm-a", false, 0, 2, failed,
                        Collections.<String>emptySet(), 3_000L, 0L, PLANNED_AT_MS + 1000L, PLANNED_AT_MS + 4000L))),
                "test setup expects the first attempt's report to be accepted");
        assertTrue(dataStore.reportGroupProgress(RUN_ID, 0, RUNNER_A, ObservedSuites.firstAssigned(dataStore, RUN_ID, 0, 2),
                Collections.singletonList(new TestRunContribution(RUN_ID, "jvm-r", true, 0, 1,
                        Collections.<String>emptySet(), failed, 1_000L, 0L, PLANNED_AT_MS + 4500L,
                        PLANNED_AT_MS + 5500L))),
                "test setup expects the retry's report to be accepted");
        assertNotNull(dataStore.completeGroup(RUN_ID, 0, RUNNER_A, 6000L, Collections.<String>emptySet()),
                "test setup expects the completion to be accepted");

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();

        // then
        assertEquals(2, history.size(), "one first-attempt row and one rerun row: " + history);
        TestRunHistoryEntry first = history.stream().filter(e -> !e.isRerun()).findFirst().get();
        TestRunHistoryEntry rerun = history.stream().filter(TestRunHistoryEntry::isRerun).findFirst().get();
        assertEquals(2, first.getNumSuitesRan());
        assertEquals(1, first.getNumSuitesFailed(), "the first attempt's failure stays on its own row");
        assertEquals(3_000L, first.getDurationMs(), "the retry's time is not in the first attempt");
        assertEquals(1, rerun.getNumSuitesRan());
        assertEquals(0, rerun.getNumSuitesFailed());
        assertEquals(1_000L, rerun.getDurationMs());
        assertEquals(0L, rerun.getTimeSavingsMs());
        assertEquals(PLANNED_AT_MS + 4500L, rerun.getRunTimestampMs());
        assertTrue(rerun.getRunTimestampMs() > first.getRunTimestampMs());
    }

    /**
     * <b>A nothing-impacted build ignored every tracked suite, and a stray suite must not turn it
     * into an all-tests build.</b> A selection that chose nothing still persists the configured
     * number of groups, every one of them with an empty suite list - the same empty assignment a
     * seed run's single group carries, and the reason the seed-run flag is read from the run row
     * rather than guessed from the plan's shape.
     *
     * <p>Read the wrong way round, the ignored count is reported as zero, which is a straight
     * regression in the history row on a routine build. Worse, it leaves {@code allTestsRun} resting
     * entirely on {@code suitesRan > 0}, and one test class in the workspace that is in neither the
     * tracked map nor the plan is on nobody's ignore list and runs anyway - which is exactly what
     * this test's stray suite stands for. The consequences are asserted rather than the count alone:
     * the full-suite baseline must not be overwritten with this build's duration, and the tracked
     * library's mapping baseline must not advance, since that would silently under-select on the
     * library's next build.
     */
    @Test
    void aNothingImpactedBuildIgnoresEveryTrackedSuiteEvenWhenAStraySuiteRan() {
        // given - a tracked library, 4 tracked suites, and the three-group plan a selection that
        // chose nothing produces: every group present, every one of them assigned no suites
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        seedTrackedSuites(4, 0);
        persistPlan(RUN_ID, Arrays.asList(Collections.<String>emptyList(),
                Collections.<String>emptyList(), Collections.<String>emptyList()));

        // when - the third group runs one suite nobody put on an ignore list, so suitesRan > 0
        completeGroup(RUN_ID, 0, RUNNER_A, 40L, 0, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 40L, 0, 0);
        completeGroup(RUN_ID, 2, "runner-c", 500L, 1, 0);
        sealerFor("runner-c", 2).sealIfElected(true, true, 9000L);

        // then
        assertEquals(4, dataStore.readTestRunHistory().get(0).getNumSuitesIgnored(),
                "a build assigned no suites at all ignored every tracked suite, not none");
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(0L, stats.getNumAllTestsRuns(),
                "one stray suite must not make a build that ran nothing an all-tests run");
        assertEquals(0L, stats.getAllTestsRunTime(),
                "and must not overwrite the full-suite baseline with this build's duration");
        assertNull(dataStore.readTrackedLibraries().get(LIB).getMappingBaselineCommit(),
                "nor may it advance the library's mapping baseline off a build that re-covered "
                        + "nothing - that is under-selection on the library's next build");
    }

    /**
     * <b>A seed run still ignores nothing and is still an all-tests run.</b> Its single group is
     * assigned no suite names because there was no stored mapping to name any from, but its runner
     * runs the lot - so it must set the baseline the whole savings report is measured against and
     * advance every tracked library's mapping baseline.
     *
     * <p>The tracked suites are seeded here deliberately: the seed run's own runners populate the
     * tracked map before the sealer reads it, so by seal time a seed run looks exactly like the
     * nothing-impacted build above. Only the flag the planner persisted tells them apart.
     */
    @Test
    void aSeedRunIgnoresNothingAndSetsTheFullSuiteBaseline() {
        // given - a tracked library and the map the seed run's own runner has just written
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        seedTrackedSuites(4, 0);
        persistSeedRunPlan(RUN_ID);

        // when - the seed run's one group runs every suite in the project
        completeGroup(RUN_ID, 0, RUNNER_A, 8_000L, 4, 0);
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        assertEquals(0, dataStore.readTestRunHistory().get(0).getNumSuitesIgnored(),
                "a seed run runs everything, so it ignored nothing");
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(1L, stats.getNumAllTestsRuns(), "and it counts as an all-tests run");
        assertEquals(8_000L, stats.getAllTestsRunTime(),
                "so its duration becomes the full-suite baseline later savings are measured against");
        assertEquals(PLAN_COMMIT, dataStore.readTrackedLibraries().get(LIB).getMappingBaselineCommit(),
                "and every tracked library was re-covered, so its mapping baseline advances");
    }

    /**
     * <b>A split seed run whose assigned suites exactly match what its runners tracked still ignores
     * nothing.</b> Before the seed run was split across groups, a seed plan's single group carried
     * no suite names at all, and {@link DistributedRunSealer#ignoredSuiteCount} answered zero via
     * the seed special case for an empty assignment. A split seed plan carries real suite names per
     * group instead, so {@code ignoredSuiteCount} takes its general, non-empty-assignment path: it
     * counts tracked suites absent from the assigned set. This pins that path at zero when the
     * assigned suites are exactly the suites the seed run's own runners tracked by seal time, so
     * {@code allTestsRun} still holds and the full-suite savings baseline is still recorded.
     */
    @Test
    void aSplitSeedRunWhoseAssignedSuitesExactlyMatchTrackedSuitesIgnoresNothing() {
        // given - a seed plan split across two groups, one suite per group, and the seed run's own
        // runners having tracked exactly those two suites by seal time
        seedTrackedSuitesNamed("a.T1", "a.T2");
        persistPlanOfKind(RUN_ID, Arrays.asList(Collections.singletonList("a.T1"),
                Collections.singletonList("a.T2")), true);
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(0, entry.getNumSuitesIgnored(),
                "the assigned suites exactly cover what was tracked, so nothing was ignored");
        assertEquals(1L, dataStore.getTiaCore().getTestStats().getNumAllTestsRuns(),
                "the split seed run must still count as an all-tests run");
    }

    /**
     * <b>The superset direction is safe.</b> A split seed plan whose assigned suites are a strict
     * superset of what its runners tracked by seal time - one group's suite never made it into the
     * tracked map - must still resolve to zero ignored suites, because {@link
     * DistributedRunSealer#ignoredSuiteCount}'s general path only counts tracked suites that are
     * absent from the assigned set; an assigned suite the tracked map does not (yet) know about
     * cannot count against it either way. This pins that direction: over-assigning relative to what
     * got tracked must never be read as ignoring a suite, and {@code allTestsRun} must still hold.
     */
    @Test
    void aSplitSeedRunWhoseAssignedSuitesAreASupersetOfTrackedSuitesStillIgnoresNothing() {
        // given - a seed plan split across three groups, but only two of the three assigned suites
        // made it into the tracked map by seal time
        seedTrackedSuitesNamed("a.T1", "a.T2");
        persistPlanOfKind(RUN_ID, Arrays.asList(Collections.singletonList("a.T1"),
                Collections.singletonList("a.T2"), Collections.singletonList("a.T3")), true);
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);
        completeGroup(RUN_ID, 2, "runner-c", 4_000L, 1, 0);

        // when
        sealerFor("runner-c", 2).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(0, entry.getNumSuitesIgnored(),
                "the assigned suites are a superset of what was tracked, so nothing must be "
                        + "counted as ignored");
        assertEquals(1L, dataStore.getTiaCore().getTestStats().getNumAllTestsRuns(),
                "the superset direction is safe: the build must still count as an all-tests run");
    }

    /**
     * <b>A nested test class's binary name is a tracked suite the seed scan must keep.</b> Tia
     * tracks a JUnit5 {@code @Nested} suite by its binary name ({@code Outer$Nested}), and the
     * seed-run disk scan keeps such {@code $} names rather than dropping them. This pins that a
     * split seed run whose assignment and tracked map both carry a {@code $}-containing name still
     * seals with nothing ignored and the full-suite baseline recorded - the case that would regress
     * if the scan dropped inner and nested classes, leaving the tracked {@code Outer$Nested} absent
     * from every group's assignment.
     */
    @Test
    void aSplitSeedRunWithANestedBinaryNameSuiteIgnoresNothing() {
        // given - a seed plan split across two groups, one carrying a plain suite and the other a
        // @Nested-style binary name, both tracked by the seed run's own runners by seal time
        seedTrackedSuitesNamed("com.example.ATest", "com.example.Outer$Nested");
        persistPlanOfKind(RUN_ID, Arrays.asList(
                Collections.singletonList("com.example.ATest"),
                Collections.singletonList("com.example.Outer$Nested")), true);
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(0, entry.getNumSuitesIgnored(),
                "a tracked @Nested binary-name suite present in the assignment must not be counted "
                        + "as ignored");
        assertEquals(1L, dataStore.getTiaCore().getTestStats().getNumAllTestsRuns(),
                "the split seed run must still count as an all-tests run with a $-name suite");
    }

    /**
     * <b>A seed run ignores nothing even when a tracked suite is absent from its assigned set.</b> A
     * seed run's assigned suite names come from a disk scan, and a suite a runner tracked by seal
     * time can be absent from it - a {@code @Nested} binary name the scan enumerated differently, for
     * one. The old tracked-vs-assigned path counted such a suite as ignored, which would drop {@code
     * allTestsRun} on a run that genuinely ran everything. A seed run must resolve to zero ignored
     * regardless of the disk scan's shape.
     */
    @Test
    void aSeedRunIgnoresNothingEvenWhenATrackedSuiteIsAbsentFromTheAssignedSet() {
        // given - a seed plan whose assigned set (a.T1, a.T2) is missing a suite the runners tracked
        seedTrackedSuitesNamed("a.T1", "a.Outer$Nested");
        persistPlanOfKind(RUN_ID, Arrays.asList(Collections.singletonList("a.T1"),
                Collections.singletonList("a.T2")), true);
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 1, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(0, entry.getNumSuitesIgnored(),
                "a seed run runs everything, so a tracked suite absent from the disk-scan assigned "
                        + "set must not be counted as ignored");
        assertEquals(1L, dataStore.getTiaCore().getTestStats().getNumAllTestsRuns(),
                "the seed run must still count as an all-tests run");
    }

    /**
     * Suites the developer disabled in source do not hold the baseline back. They would not run
     * without Tia either, so a build that ran everything else still ran everything Tia could have
     * selected - the same rule the single-host ignored-count applies.
     */
    @Test
    void developerDisabledSuitesDoNotHoldTheBaselineBack() {
        // given - 4 tracked suites, one of them disabled in source, and a build that ran the other 3
        seedTrackedSuites(4, 1);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(1, 3), trackedSuiteNames(3, 4)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);
        completeGroup(RUN_ID, 1, RUNNER_B, 5_000L, 1, 0);

        // when
        sealerFor(RUNNER_B, 1).sealIfElected(true, true, 9000L);

        // then
        assertEquals(8_000L, dataStore.getTiaCore().getTestStats().getAllTestsRunTime(),
                "a suite the developer disabled cannot keep a build from being an all-tests run");
        assertEquals(0, dataStore.readTestRunHistory().get(0).getNumSuitesIgnored(),
                "and it is not counted as a suite Tia ignored");
    }

    /**
     * A build in which no group ran anything is not an all-tests run, however few suites are
     * tracked. Folding a build that ran nothing into the full-suite baseline would drive the
     * baseline - and therefore every later savings figure - to nothing.
     */
    @Test
    void aBuildWhereNoGroupRanAnythingIsNotAnAllTestsRun() {
        // given - nothing tracked yet, and a group assigned no suites at all, so it can complete on
        // 0 >= 0 without reporting any progress
        persistPlanWithNoAssignedSuites(RUN_ID);
        completeGroup(RUN_ID, 0, RUNNER_A, 40L, 0, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        TestStats stats = dataStore.getTiaCore().getTestStats();
        assertEquals(0L, stats.getAllTestsRunTime(), "a build that ran nothing sets no baseline");
        assertEquals(0L, stats.getNumAllTestsRuns(), "and counts as no all-tests run");
    }

    /**
     * An all-tests distributed build advances every tracked library's mapping baseline, because
     * every suite was just re-covered against the sealed commit. The single-host path does this from
     * its own all-tests flag; the sealer's union check is what supplies the same answer for a build
     * split across runners.
     */
    @Test
    void anAllTestsDistributedBuildAdvancesTheTrackedLibraryMappingBaselines() {
        // given - a tracked library whose mapping baseline predates this build
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        seedTrackedSuites(2, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        assertEquals(PLAN_COMMIT, dataStore.readTrackedLibraries().get(LIB).getMappingBaselineCommit(),
                "an all-tests build re-covered every library, so their baselines advance");
    }

    /**
     * A runner that loses the election writes no history row and no stats. Only the winner records
     * the build, so a build cannot end up with a row per runner.
     */
    @Test
    void aRunnerThatLosesTheElectionRecordsNothing() {
        // given - two groups, only one of them complete
        seedTrackedSuites(4, 0);
        persistPlan(RUN_ID, Arrays.asList(trackedSuiteNames(0, 2), trackedSuiteNames(2, 4)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        assertTrue(dataStore.readTestRunHistory().isEmpty(),
                "a runner that lost the election must not write the build's history row");
        assertEquals(0L, dataStore.getTiaCore().getTestStats().getNumRuns(),
                "nor may it record the build's stats");
    }

    /**
     * Build the sealer a given runner would use.
     *
     * @param runnerKey the identity the runner claimed under
     * @param groupNumber the group that runner holds
     * @return the sealer bound to the test's store
     */
    private DistributedRunSealer sealerFor(final String runnerKey, final int groupNumber) {
        return new DistributedRunSealer(dataStore,
                DistributedRunnerContext.forClaimedGroup(RUN_ID, runnerKey, groupNumber));
    }

    /**
     * Build and persist a distributed run plan whose groups are assigned the given suite names.
     *
     * <p>The assignment is spelled out per test rather than generated, because it is what the
     * sealer's ignored-suite count - and therefore the all-tests-run decision every baseline
     * assertion here turns on - is derived from. Deriving it from the execution counter instead
     * would let a retry inflate it, which is the bug {@link
     * #aRetriedGroupDoesNotInflateTheBuildIntoAnAllTestsRun} covers.
     *
     * @param runId the run identifier to plan under
     * @param suitesByGroup the suite names to assign, one list per group, in group-number order
     */
    private void persistPlan(final String runId, final List<List<String>> suitesByGroup) {
        persistPlanOfKind(runId, suitesByGroup, false);
    }

    /**
     * Build and persist the plan a seed run produces: the single group carrying no suite names that
     * {@code DistributedRunPlanner.balance} collapses to when the branch has no stored mapping yet,
     * with the run row's seed-run flag set as the planner sets it.
     *
     * <p>Only the flag separates this from {@link #persistPlanWithNoAssignedSuites}'s
     * nothing-impacted plan, which is the whole reason the flag is persisted rather than worked out
     * from the plan's shape at seal time.
     *
     * @param runId the run identifier to plan under
     */
    private void persistSeedRunPlan(final String runId) {
        persistPlanOfKind(runId, Collections.singletonList(Collections.<String>emptyList()), true);
    }

    /**
     * Build and persist a distributed run plan whose groups are assigned the given suite names,
     * recording whether the planner produced it as a seed run. The run row records exactly the
     * groups planned as available.
     *
     * @param runId the run identifier to plan under
     * @param suitesByGroup the suite names to assign, one list per group, in group-number order
     * @param seedRun whether the run row records this plan as a seed run
     */
    private void persistPlanOfKind(final String runId, final List<List<String>> suitesByGroup,
                                   final boolean seedRun) {
        persistPlanWithRunDetails(runId, suitesByGroup, suitesByGroup.size(), seedRun, null);
    }

    /**
     * Build and persist a distributed run plan whose groups are assigned the given suite names,
     * recording how many groups the build had available - which the wall-clock savings spread the
     * baseline across - whether the planner produced it as a seed run, and the run source the plan
     * step recorded.
     *
     * @param runId the run identifier to plan under
     * @param suitesByGroup the suite names to assign, one list per group, in group-number order
     * @param groupsAvailable the groups the run row records as available, at least the number of
     *                        groups in {@code suitesByGroup}
     * @param seedRun whether the run row records this plan as a seed run
     * @param runSource the run source the run row records, or null for none
     */
    private void persistPlanWithRunDetails(final String runId,
                                           final List<List<String>> suitesByGroup,
                                           final int groupsAvailable, final boolean seedRun,
                                           final String runSource) {
        int groupCount = suitesByGroup.size();
        List<DistributedRunGroup> groups = new ArrayList<>();
        Map<Integer, List<String>> suites = new HashMap<>();
        for (int i = 0; i < groupCount; i++) {
            groups.add(DistributedRunGroup.pending(runId, i, 1000L));
            suites.put(i, suitesByGroup.get(i));
        }
        dataStore.persistDistributedRunPlan(new DistributedRunPlan(
                DistributedRun.open(runId, "main", PLAN_COMMIT, groupCount, groupsAvailable, null,
                        1000L * groupCount, PLANNED_AT_MS, seedRun ? SelectionMode.SEED : SelectionMode.SELECTIVE, runSource, true), groups, suites,
                null));
    }

    /**
     * The names {@link #seedTrackedSuites} tracks, over a half-open index range, so a test can hand
     * {@link #persistPlan} exactly the tracked suites it means the build to have been assigned.
     *
     * @param fromIndex the first suite index to name, inclusive
     * @param toIndex the last suite index to name, exclusive
     * @return the tracked suite names in that range
     */
    private static List<String> trackedSuiteNames(final int fromIndex, final int toIndex) {
        List<String> names = new ArrayList<>();
        for (int i = fromIndex; i < toIndex; i++) {
            names.add("com.example.Suite" + i + "Test");
        }
        return names;
    }

    /**
     * Build and persist a single-group plan with no suites assigned to it at all, standing in for a
     * runner whose group genuinely ran nothing - the completeness guard's degenerate {@code 0 >= 0}
     * case, which must not be confused with a group that was assigned suites but never reported
     * running any of them.
     *
     * @param runId the run identifier to plan under
     */
    private void persistPlanWithNoAssignedSuites(final String runId) {
        persistPlan(runId, Collections.singletonList(Collections.<String>emptyList()));
    }

    /**
     * Claim a group, report the measurements a real runner would report, and complete it. Reports
     * {@code suitesRan} as the observed count too, standing in for the ordinary case where a
     * runner observes exactly the suites it executes.
     *
     * @param runId the run the group belongs to
     * @param groupNumber the group to claim and complete
     * @param runnerKey the identity to claim under
     * @param actualDurationMs the group's measured test-execution time
     * @param suitesRan the number of suites the runner executed
     * @param suitesFailed the number of the runner's suites with at least one failed test
     */
    private void completeGroup(final String runId, final int groupNumber, final String runnerKey,
                               final long actualDurationMs, final int suitesRan,
                               final int suitesFailed) {
        completeGroup(runId, groupNumber, runnerKey, actualDurationMs, 0L, suitesRan, suitesFailed);
    }

    /**
     * Claim a group, report the measurements a real runner would report - including how much of its
     * duration went on named suites - and complete it. Reports {@code suitesRan} as the observed
     * count too, standing in for the ordinary case where a runner observes exactly the suites it
     * executes.
     *
     * @param runId the run the group belongs to
     * @param groupNumber the group to claim and complete
     * @param runnerKey the identity to claim under
     * @param actualDurationMs the group's measured test-execution time
     * @param suitesDurationMs the part of that time attributable to named suites; the remainder is
     *                         the runner's fixed per-JVM overhead
     * @param suitesRan the number of suites the runner executed
     * @param suitesFailed the number of the runner's suites with at least one failed test
     */
    private void completeGroup(final String runId, final int groupNumber, final String runnerKey,
                               final long actualDurationMs, final long suitesDurationMs,
                               final int suitesRan, final int suitesFailed) {
        DistributedRunGroup claimed = dataStore.claimNextPendingGroup(runId, runnerKey, 5000L);
        assertNotNull(claimed, "test setup expects a group to be available to claim");
        assertEquals(groupNumber, claimed.getGroupNumber(),
                "test setup expects the groups to be claimed in order");
        assertTrue(dataStore.reportGroupProgress(runId, groupNumber, runnerKey, ObservedSuites.firstAssigned(dataStore, runId, groupNumber, suitesRan),
                GroupProgressFixture.contribution(runId, groupNumber, actualDurationMs, suitesRan, suitesFailed, suitesDurationMs)),
                "test setup expects the progress report to be accepted");
        assertNotNull(dataStore.completeGroup(runId, groupNumber, runnerKey, 6000L,
                Collections.<String>emptySet()),
                "test setup expects the completion to be accepted");
    }

    /**
     * Claim a group for a runner key and wrap it in the context that runner carries to its persist.
     *
     * @param runId the run to claim from
     * @param runnerKey the identity to claim under
     * @return the claimed runner's context
     */
    private DistributedRunnerContext claim(final String runId, final String runnerKey) {
        DistributedRunGroup claimed = dataStore.claimNextPendingGroup(runId, runnerKey, 5000L);
        assertNotNull(claimed, "test setup expects a group to be available to claim");
        return DistributedRunnerContext.forClaimedGroup(runId, runnerKey, claimed.getGroupNumber());
    }

    /**
     * Store an existing full-suite baseline, standing in for the all-tests runs a project has
     * already recorded before the build under test.
     *
     * @param allTestsRunTimeMs the baseline to store, in ms
     */
    private void seedAllTestsBaseline(final long allTestsRunTimeMs) {
        TiaData tiaData = dataStore.getTiaCore();
        tiaData.getTestStats().setAllTestsRunTime(allTestsRunTimeMs);
        tiaData.getTestStats().setNumAllTestsRuns(1);
        tiaData.getTestStats().setNumRuns(1);
        dataStore.persistCoreData(tiaData);
    }

    /**
     * Store a number of tracked suites, some of which the developer disabled in source. These are
     * what the sealer measures the groups' coverage against when deciding whether the build was an
     * all-tests run.
     *
     * @param suiteCount how many suites to track
     * @param developerDisabledCount how many of them to flag as disabled by the developer
     */
    /**
     * Store a number of tracked suites that all record the same average run time. The overhead
     * model's whole-run equation is the full-suite baseline minus the sum of these averages, so a
     * test measuring it needs suites that have a recorded time rather than the zeroes
     * {@link #seedTrackedSuites} leaves.
     *
     * @param suiteCount how many suites to track
     * @param avgRunTimeMs the average run time to record against each of them, in ms
     */
    private void seedTrackedSuitesWithAverages(final int suiteCount, final long avgRunTimeMs) {
        Map<String, TestSuiteTracker> tracked = new HashMap<>();
        for (int i = 0; i < suiteCount; i++) {
            TestSuiteTracker tracker = new TestSuiteTracker("com.example.Suite" + i + "Test");
            tracker.setClassesImpacted(Collections.singletonList(
                    new ClassImpactTracker("com/example/Source" + i + ".java",
                            new HashSet<>(Collections.singletonList(Integer.valueOf(100 + i))))));
            tracker.getTestStats().setNumRuns(1);
            tracker.getTestStats().setAvgRunTime(avgRunTimeMs);
            tracked.put(tracker.getName(), tracker);
        }
        dataStore.persistTestSuites(tracked);
    }

    /**
     * Store an already-measured overhead model, standing in for the distributed builds a project has
     * recorded before the one under test. Used to prove that a build which cannot be decomposed
     * leaves what is already there alone.
     *
     * @param fixedOverheadMs the stored per-JVM cost, in ms
     * @param captureOverheadPerSuiteMs the stored per-suite capture cost, in ms
     */
    private void seedOverheadModel(final long fixedOverheadMs,
                                   final long captureOverheadPerSuiteMs) {
        TiaData tiaData = dataStore.getTiaCore();
        tiaData.getTestStats().setFixedOverheadMs(fixedOverheadMs);
        tiaData.getTestStats().setCaptureOverheadPerSuiteMs(captureOverheadPerSuiteMs);
        tiaData.getTestStats().setNumOverheadMeasurements(1);
        dataStore.persistCoreData(tiaData);
    }

    /**
     * Store tracked suites under caller-chosen names, standing in for the mapping a split seed
     * run's own runners write before the sealer reads the tracked map. {@link #seedTrackedSuites}
     * names its suites generically after their index; this variant lets a split-seed test track the
     * exact suite names its plan assigns, so the ignored-suite count can be pinned against a known
     * assigned-versus-tracked relationship.
     *
     * @param suiteNames the suite names to track
     */
    private void seedTrackedSuitesNamed(final String... suiteNames) {
        Map<String, TestSuiteTracker> tracked = new HashMap<>();
        int index = 0;
        for (String suiteName : suiteNames) {
            TestSuiteTracker tracker = new TestSuiteTracker(suiteName);
            tracker.setClassesImpacted(Collections.singletonList(
                    new ClassImpactTracker("com/example/Source" + index + ".java",
                            new HashSet<>(Collections.singletonList(Integer.valueOf(100 + index))))));
            tracked.put(tracker.getName(), tracker);
            index++;
        }
        dataStore.persistTestSuites(tracked);
    }

    private void seedTrackedSuites(final int suiteCount, final int developerDisabledCount) {
        Map<String, TestSuiteTracker> tracked = new HashMap<>();
        for (int i = 0; i < suiteCount; i++) {
            TestSuiteTracker tracker = new TestSuiteTracker("com.example.Suite" + i + "Test");
            tracker.setClassesImpacted(Collections.singletonList(
                    new ClassImpactTracker("com/example/Source" + i + ".java",
                            new HashSet<>(Collections.singletonList(Integer.valueOf(100 + i))))));
            tracker.setDeveloperDisabled(i < developerDisabledCount);
            tracked.put(tracker.getName(), tracker);
        }
        dataStore.persistTestSuites(tracked);
    }

    /**
     * Build the result one runner of a two-group build reports: its own suite's coverage of one
     * method, and the full discovered suite set both runners see.
     *
     * @param suiteName the suite this runner executed
     * @param sourceFile the source file that suite covered
     * @param methodId the covered method's id
     * @param methodName the covered method's name
     * @return the result to hand to the persist
     */
    private TestRunResult runResultFor(final String suiteName, final String sourceFile,
                                       final int methodId, final String methodName) {
        Map<String, TestSuiteTracker> trackers = new HashMap<>();
        TestSuiteTracker tracker = new TestSuiteTracker(suiteName);
        tracker.setClassesImpacted(Collections.singletonList(new ClassImpactTracker(sourceFile,
                new HashSet<>(Collections.singletonList(Integer.valueOf(methodId))))));
        trackers.put(suiteName, tracker);

        Map<Integer, MethodImpactTracker> methodTrackers = new HashMap<>();
        methodTrackers.put(Integer.valueOf(methodId), new MethodImpactTracker(methodName, 1, 10));

        Set<String> runnerSuites = new HashSet<>(Arrays.asList("com.example.ATest", "com.example.BTest"));
        TestStats stats = new TestStats();
        stats.setNumRuns(1);
        return new TestRunResult(trackers, new HashSet<String>(), runnerSuites, runnerSuites,
                new HashSet<>(Collections.singletonList(suiteName)), methodTrackers, stats,
                null, 1, TestRunResultFixture.syntheticPlanOutcome(1, 0), TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * A single-host history row keeps every distributed column null except its wall clock - the
     * real elapsed time of the run's test plans, which a multi-fork run needs - so the two modes
     * remain distinguishable in the report by their group count.
     */
    @Test
    void aSingleHostRunsRowKeepsEveryDistributedColumnNull() {
        // given
        TestRunnerService service = new TestRunnerService(dataStore);

        // when
        service.persistTestRunData(true, true, "new-commit", "main",
                System.currentTimeMillis(), runResultFor("com.example.ATest", "com/example/A.java",
                        101, "com/example/A.a.()V"), null);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertNull(entry.getRunId(), "a single-host row names no distributed run");
        assertNotNull(entry.getWallClockMs(), "a single-host row records its real elapsed time");
        assertNull(entry.getGroupCount(), "a single-host row has no groups");
        assertNull(entry.getGroupsAvailable(), "a single-host row has no groups available");
    }

    /**
     * The sealer must copy the breakdown the plan staged for this run id onto the single history
     * row it writes: the five scalar counters folded into the entry, and the per-method/per-rule
     * triggers persisted separately and keyed on the entry's derived id - the distributed build's
     * counterpart of what {@code TestRunnerService} does for a single-host run's own row.
     */
    @Test
    void theSealCopiesTheStagedSelectionBreakdownOntoTheHistoryRow() {
        // given - a plan staged with a breakdown carrying two triggers and all five counters
        seedTrackedSuites(2, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 2)));
        List<TestRunTrigger> triggers = Arrays.asList(
                new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD,
                        "com.example.Source0.method()V", null, 2),
                new TestRunTrigger(TestRunTrigger.Type.STATIC_RULE, "force-rule", null, 1));
        dataStore.persistDistributedRunSelectionDetails(RUN_ID,
                new TestRunSelectionDetails(triggers, 3, 1, 0, 2, 0, 1, SelectionMode.SELECTIVE));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then - the row carries the staged counters
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(Integer.valueOf(3), entry.getNumModifiedTestFiles(),
                "the modified-test-files counter must be copied from the staged breakdown");
        assertEquals(Integer.valueOf(1), entry.getNumNewTestFiles(),
                "the new-test-files counter must be copied from the staged breakdown");
        assertEquals(Integer.valueOf(2), entry.getNumPreviouslyFailed(),
                "the previously-failed counter must be copied from the staged breakdown");
        assertEquals(Integer.valueOf(0), entry.getNumUnsealedMapping(),
                "the unsealed-mapping counter must be copied from the staged breakdown");
        assertEquals(Integer.valueOf(1), entry.getNumPendingLibrary(),
                "the pending-library counter must be copied from the staged breakdown");

        // and the trigger rows are written keyed on the history row's derived id
        List<TestRunTrigger> readBack = dataStore.readTestRunTriggers(entry.getId());
        assertEquals(2, readBack.size(), "both staged triggers must be written for the history row");
        assertTrue(readBack.contains(triggers.get(0)), "the source-method trigger must be present");
        assertTrue(readBack.contains(triggers.get(1)), "the static-rule trigger must be present");
    }

    /**
     * A build whose plan staged no selection breakdown - a seed run, or any run predating this
     * feature - still gets its history row, with zero counters and no trigger rows rather than an
     * error or a null propagating through: {@code readDistributedRunSelectionDetails} reads back
     * {@link TestRunSelectionDetails#empty()} for an unstaged run id, never null.
     */
    @Test
    void aSealWithNoStagedBreakdownStillWritesTheRowWithZeroCountersAndNoTriggers() {
        // given - a plan with nothing staged for its run id
        seedTrackedSuites(2, 0);
        persistPlan(RUN_ID, Collections.singletonList(trackedSuiteNames(0, 2)));
        completeGroup(RUN_ID, 0, RUNNER_A, 3_000L, 2, 0);

        // when
        sealerFor(RUNNER_A, 0).sealIfElected(true, true, 9000L);

        // then
        TestRunHistoryEntry entry = dataStore.readTestRunHistory().get(0);
        assertEquals(Integer.valueOf(0), entry.getNumModifiedTestFiles(),
                "an unstaged breakdown must read back as empty(), so the counter is zero rather "
                        + "than null");
        assertEquals(Integer.valueOf(0), entry.getNumNewTestFiles(), "and every other counter too");
        assertEquals(Integer.valueOf(0), entry.getNumPreviouslyFailed(), "and every other counter too");
        assertEquals(Integer.valueOf(0), entry.getNumUnsealedMapping(), "and every other counter too");
        assertEquals(Integer.valueOf(0), entry.getNumPendingLibrary(), "and every other counter too");
        assertTrue(dataStore.readTestRunTriggers(entry.getId()).isEmpty(),
                "no triggers were staged, so none must be written for the row");
    }
}
