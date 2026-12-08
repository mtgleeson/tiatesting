package org.tiatesting.core.distributed;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.diff.diffanalyze.selector.TestSelectorResult;
import org.tiatesting.core.library.LibraryImpactDrainResult;
import org.tiatesting.core.model.ClassImpactTracker;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunGroupStatus;
import org.tiatesting.core.model.DistributedRunStatus;
import org.tiatesting.core.model.DistributedRunRetention;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.SelectionMode;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TestRunTrigger;
import org.tiatesting.core.model.TestSuiteTracker;
import org.tiatesting.core.model.TiaData;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.DataStore;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;
import org.tiatesting.core.testrunner.RunEnvironment;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cover {@link DistributedRunPlanner}: the composition of {@link TestGroupBalancer} and
 * {@link org.tiatesting.core.persistence.DataStore#persistDistributedRunPlan} that turns a test
 * selection into a persisted, claimable plan. Uses a real embedded-H2
 * {@link JdbcDataStore} rather than a fake, since the planner's whole job is the interaction
 * between balancing and persistence and a fake would only test the mock.
 */
class DistributedRunPlannerTest {

    private JdbcDataStore dataStore;
    private H2ConnectionProvider connectionProvider;
    private File tempDir;

    /**
     * Create a fresh embedded H2 database in a new temp directory and bootstrap its schema, so
     * each test starts from an isolated store with no distributed runs planned. The connection
     * provider is kept alongside the data store, rather than reused from it, because {@code
     * JdbcDataStore.getConnection()} is package-private and this test lives outside the
     * persistence package; {@link H2ConnectionProvider#get()} is the public equivalent used only
     * by the one test that needs a raw connection to simulate a group completing via direct SQL.
     *
     * @throws Exception if the temp directory cannot be created or schema bootstrap fails
     */
    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-distributed-planner-", "");
        tempDir.delete();
        tempDir.mkdirs();
        connectionProvider = new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath()));
        dataStore = new JdbcDataStore(new H2Dialect(), connectionProvider, BranchSchema.schemaName("test", null), true);
        dataStore.getTiaData();
    }

    /**
     * Close the data store so its embedded H2 database releases its file lock.
     */
    @AfterEach
    void tearDown() {
        if (dataStore != null) {
            dataStore.close();
        }
    }

    /**
     * Build a selection of three suites with distinct, known run times, so tests can assert exact
     * estimates rather than tolerating whatever the balancer happened to produce.
     *
     * @return a selection with three suites in {@code testsToRun}, each with a recorded run time
     */
    private static TestSelectorResult threeSuiteSelection() {
        Map<String, Long> runTimes = new HashMap<>();
        runTimes.put("com.example.ATest", 30000L);
        runTimes.put("com.example.BTest", 20000L);
        runTimes.put("com.example.CTest", 10000L);
        Set<String> testsToRun = new HashSet<>(runTimes.keySet());
        return new TestSelectorResult(testsToRun, Collections.<String>emptySet(), null,
                60000L, Collections.<String>emptySet(), 0L, runTimes, 0L, 6000L, 0L, SelectionMode.SELECTIVE,
                TestRunSelectionDetails.empty());
    }

    /**
     * Build the same three-suite selection as {@link #threeSuiteSelection()} but carrying a
     * measured fixed per-JVM cost, so tests can assert it is charged once per group rather than
     * divided across them or folded into the per-suite weights. Carries no capture overhead, so
     * the suite weights are exactly the recorded run times and the arithmetic stays legible.
     *
     * @param fixedOverheadMs the per-JVM cost the selection reports, in ms
     * @return the selection
     */
    private static TestSelectorResult threeSuiteSelectionWithFixedOverhead(long fixedOverheadMs) {
        Map<String, Long> runTimes = new HashMap<>();
        runTimes.put("com.example.ATest", 30000L);
        runTimes.put("com.example.BTest", 20000L);
        runTimes.put("com.example.CTest", 10000L);
        Set<String> testsToRun = new HashSet<>(runTimes.keySet());
        return new TestSelectorResult(testsToRun, Collections.<String>emptySet(), null,
                60000L, Collections.<String>emptySet(), 0L, runTimes, 0L, 0L, fixedOverheadMs,
                SelectionMode.SELECTIVE, TestRunSelectionDetails.empty());
    }

    /**
     * Build the same three-suite selection as {@link #threeSuiteSelection()} but carrying a
     * library-impact drain result, so tests can assert what the planner does with the drain the
     * selection already performed.
     *
     * @param drainResult the drain outcome the selection performed before the planner was called
     * @return a selection with three suites and the supplied drain result attached
     */
    private static TestSelectorResult selectionWithDrainResult(LibraryImpactDrainResult drainResult) {
        Map<String, Long> runTimes = new HashMap<>();
        runTimes.put("com.example.ATest", 30000L);
        runTimes.put("com.example.BTest", 20000L);
        runTimes.put("com.example.CTest", 10000L);
        Set<String> testsToRun = new HashSet<>(runTimes.keySet());
        return new TestSelectorResult(testsToRun, Collections.<String>emptySet(), drainResult,
                60000L, Collections.<String>emptySet(), 0L, runTimes, 0L, 6000L, 0L, SelectionMode.SELECTIVE,
                TestRunSelectionDetails.empty());
    }

    /**
     * Build the same three-suite selection as {@link #threeSuiteSelection()} but carrying the
     * given selection breakdown, so tests can assert what {@link DistributedRunPlanner#plan}
     * stages under the run id rather than a call that always carries {@link
     * TestRunSelectionDetails#empty()}.
     *
     * @param details the breakdown the selection carries
     * @return a selection with three suites and the supplied breakdown attached
     */
    private static TestSelectorResult threeSuiteSelectionWithSelectionDetails(TestRunSelectionDetails details) {
        Map<String, Long> runTimes = new HashMap<>();
        runTimes.put("com.example.ATest", 30000L);
        runTimes.put("com.example.BTest", 20000L);
        runTimes.put("com.example.CTest", 10000L);
        Set<String> testsToRun = new HashSet<>(runTimes.keySet());
        return new TestSelectorResult(testsToRun, Collections.<String>emptySet(), null,
                60000L, Collections.<String>emptySet(), 0L, runTimes, 0L, 6000L, 0L, SelectionMode.SELECTIVE, details);
    }

    /**
     * Store a prior commit and a full-suite baseline on the core row, standing in for the builds
     * the project recorded before the one under test.
     *
     * @param commitValue the stored commit the next seal would advance from
     * @param allTestsRunTimeMs the full-suite baseline savings are measured against
     */
    private void seedCoreData(final String commitValue, final long allTestsRunTimeMs) {
        TiaData tiaData = dataStore.getTiaCore();
        tiaData.setCommitValue(commitValue);
        tiaData.setBranch("main");
        tiaData.setLastUpdated(Instant.now());
        tiaData.getTestStats().setAllTestsRunTime(allTestsRunTimeMs);
        dataStore.persistCoreData(tiaData);
    }

    /**
     * Store one tracked suite per name, each covering its own source method, so the seal has
     * tracked suites to count as ignored.
     *
     * @param suiteNames the names of the suites to track
     */
    private void seedTrackedSuites(final String... suiteNames) {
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

    /**
     * Build a forced full-run selection over three tracked suites with stored run times - one heavy
     * and two light - as {@code TestSelector} returns for a forced mode.
     *
     * @param mode the forced mode
     * @return the selection
     */
    private static TestSelectorResult forcedSelection(SelectionMode mode) {
        Map<String, Long> runTimes = new HashMap<>();
        runTimes.put("com.example.HeavyTest", 900L);
        runTimes.put("com.example.LightATest", 100L);
        runTimes.put("com.example.LightBTest", 100L);
        return new TestSelectorResult(new HashSet<>(runTimes.keySet()), Collections.<String>emptySet(),
                null, 1100L, Collections.<String>emptySet(), 0L, runTimes, 0L, 0L, 0L, mode,
                TestRunSelectionDetails.forFullRun(mode));
    }

    /**
     * Build a selection with no suites at all, so tests can verify the planner produces a valid
     * (if trivial) plan rather than failing on an empty build.
     *
     * @return a selection with an empty {@code testsToRun}
     */
    private static TestSelectorResult emptySelection() {
        return new TestSelectorResult(Collections.<String>emptySet(), Collections.<String>emptySet(),
                null, 0L, Collections.<String>emptySet(), 0L, new HashMap<String, Long>(), 0L, 0L, 0L, SelectionMode.SELECTIVE,
                TestRunSelectionDetails.empty());
    }

    /**
     * Build a selection that signals "no stored mapping yet" - both {@code testsToRun} and
     * {@code testsToIgnore} empty, mode SEED - the shape
     * {@link org.tiatesting.core.diff.diffanalyze.selector.TestSelector#selectTestsToIgnore}
     * returns on a fresh branch with nothing tracked yet.
     *
     * @return a seed selection
     */
    private static TestSelectorResult runAllTestsSelection() {
        return new TestSelectorResult(Collections.<String>emptySet(), Collections.<String>emptySet(),
                null, 0L, Collections.<String>emptySet(), 0L, new HashMap<String, Long>(), 0L, 0L, 0L, SelectionMode.SEED,
                TestRunSelectionDetails.empty());
    }

    /**
     * A seed-suite provider that finds nothing on disk, so the planner falls back to a single
     * group. Used by every existing test that calls {@code plan} or {@code balance} but does not
     * exercise the new seed fan-out.
     *
     * @return a supplier yielding an empty set
     */
    private static Supplier<Set<String>> noSeedSuites() {
        return () -> Collections.<String>emptySet();
    }

    /**
     * A seed-suite provider yielding a fixed set of suite names, standing in for the disk scan a
     * real seed run performs.
     *
     * @param names the suite names the scan should report
     * @return a supplier yielding those names as a set
     */
    private static Supplier<Set<String>> seedSuites(final String... names) {
        return () -> new LinkedHashSet<>(java.util.Arrays.asList(names));
    }

    /**
     * A forced full run has stored run times, so it is balanced by them rather than split by even
     * count like a seed: the heavy suite gets a group of its own. Every name the disk scan finds is
     * assigned exactly once - tracked suites by weight, untracked ones at zero weight.
     */
    @Test
    void aForcedPlanBalancesTheDiskScanByStoredRunTime() {
        // given
        TestSelectorResult selection = forcedSelection(SelectionMode.SELECT_ALL);
        Supplier<Set<String>> scan = seedSuites("com.example.HeavyTest", "com.example.LightATest",
                "com.example.LightBTest", "com.example.NewTest", "com.example.Helper");

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, false, 2, null, null, scan);

        // then
        Set<String> assigned = new HashSet<>();
        boolean heavyAlone = false;
        for (SuiteGroup group : result.getGroups()) {
            assigned.addAll(group.getSuiteNames());
            if (group.getSuiteNames().contains("com.example.HeavyTest")) {
                heavyAlone = !group.getSuiteNames().contains("com.example.LightATest")
                        && !group.getSuiteNames().contains("com.example.LightBTest");
            }
        }
        assertEquals(scan.get(), assigned);
        assertTrue(heavyAlone, "the heavy suite should be balanced into a group of its own");
        assertEquals(900L, result.getHeaviestGroupMs());
    }

    /**
     * With more groups configured than tracked suites, a forced plan must not create a group made
     * only of untracked disk-scan names: those are often non-test classes no runner observes, so
     * such a group could never complete. The untracked names are spread across the groups that
     * hold a tracked suite instead.
     */
    @Test
    void aForcedPlanNeverCreatesAGroupOfOnlyUntrackedNames() {
        // given - three tracked suites, five groups configured, two untracked names on disk
        TestSelectorResult selection = forcedSelection(SelectionMode.SELECT_ALL);
        Supplier<Set<String>> scan = seedSuites("com.example.HeavyTest", "com.example.LightATest",
                "com.example.LightBTest", "com.example.Helper", "com.example.Fixture");

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, false, 5, null, null, scan);

        // then
        Set<String> tracked = new HashSet<>(java.util.Arrays.asList("com.example.HeavyTest",
                "com.example.LightATest", "com.example.LightBTest"));
        Set<String> assigned = new HashSet<>();
        assertEquals(3, result.getGroupCount());
        for (SuiteGroup group : result.getGroups()) {
            assigned.addAll(group.getSuiteNames());
            Set<String> groupTracked = new HashSet<>(group.getSuiteNames());
            groupTracked.retainAll(tracked);
            assertFalse(groupTracked.isEmpty(), "every group needs a tracked suite: " + group);
        }
        assertEquals(scan.get(), assigned);
    }

    /**
     * A seed split counts top-level classes, not every name the disk scan finds: a class with many
     * nested, anonymous or helper inner classes weighs the same as a plain test class, so the split
     * stays even.
     */
    @Test
    void aSeedSplitCountsTopLevelClassesOnly() {
        // given - Busy has five inner classes; two plain test classes besides it
        Supplier<Set<String>> scan = seedSuites("com.example.Busy", "com.example.Busy$1", "com.example.Busy$2",
                "com.example.Busy$3", "com.example.Busy$4", "com.example.Busy$Helper",
                "com.example.PlainATest", "com.example.PlainBTest");

        // when
        GroupingResult result = DistributedRunPlanner.balance(runAllTestsSelection(), false, 3, null, null, scan);

        // then - one family per group
        assertEquals(3, result.getGroupCount());
        for (SuiteGroup group : result.getGroups()) {
            Set<String> topLevel = new HashSet<>();
            for (String suite : group.getSuiteNames()) {
                topLevel.add(suite.split("\\$")[0]);
            }
            assertEquals(1, topLevel.size(), group.toString());
        }
    }

    /**
     * An untracked nested suite the disk scan finds in a forced plan goes to the group holding its
     * top-level suite, never to the emptiest group: a nested class only runs inside its enclosing
     * class.
     */
    @Test
    void aForcedPlanPutsAnUntrackedNestedSuiteWithItsTopLevelSuite() {
        // given - HeavyTest has a nested class Tia has not tracked yet
        TestSelectorResult selection = forcedSelection(SelectionMode.SELECT_ALL);
        Supplier<Set<String>> scan = seedSuites("com.example.HeavyTest", "com.example.LightATest",
                "com.example.LightBTest", "com.example.HeavyTest$Inner");

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, false, 3, null, null, scan);

        // then
        for (SuiteGroup group : result.getGroups()) {
            if (group.getSuiteNames().contains("com.example.HeavyTest$Inner")) {
                assertTrue(group.getSuiteNames().contains("com.example.HeavyTest"), group.toString());
                return;
            }
        }
        throw new AssertionError("the nested suite is in no group: " + result.getGroups());
    }

    /**
     * A forced plan records its mode on the run row and summary, and the conservation check does
     * not reject it for carrying the untracked suites the disk scan added.
     */
    @Test
    void aForcedPlanIsRecordedWithItsMode() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-forced", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = forcedSelection(SelectionMode.RESEED);

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-1", true, true,
                111222L, seedSuites("com.example.HeavyTest", "com.example.NewTest"));

        // then
        assertEquals(SelectionMode.RESEED, dataStore.readDistributedRun("run-forced").getSelectionMode());
        assertEquals(SelectionMode.RESEED, summary.getSelectionMode());
        assertEquals(4, summary.getSelectedSuiteCount());
    }

    /**
     * Verify that a static-groups plan persists and reads back with the run id, branch, commit,
     * group count and creation time exactly as supplied, a null target run time (static groups
     * have no target), every group PENDING with the estimate the balancer computed, and the suite
     * assignment intact.
     */
    @Test
    void shouldPersistAndReadBackAStaticGroupsPlan() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-static", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = threeSuiteSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-1", false, true, 111222L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-static");
        assertEquals("run-static", readRun.getRunId());
        assertEquals("main", readRun.getBranch());
        assertEquals("commit-1", readRun.getCommitValue());
        assertEquals(2, readRun.getGroupCount());
        assertEquals(111222L, readRun.getCreatedAtMs());
        assertNull(readRun.getTargetRunTimeMs());

        List<DistributedRunGroup> groups = dataStore.readDistributedRunGroups("run-static");
        assertEquals(2, groups.size());
        for (DistributedRunGroup group : groups) {
            assertEquals(DistributedRunGroupStatus.PENDING, group.getStatus());
        }

        Set<String> allSuites = new HashSet<>();
        for (DistributedRunGroup group : groups) {
            allSuites.addAll(dataStore.readDistributedRunGroupSuites("run-static", group.getGroupNumber()));
        }
        assertEquals(selection.getTestsToRun(), allSuites);
        assertEquals(2, summary.getGroupCount());
        assertNull(summary.getTargetMs());
    }

    /**
     * Verify that the library-impact drain the selection already performed is persisted on the run
     * row. The selection handed to {@link DistributedRunPlanner#plan} has already deleted the
     * pending rows and advanced the sequences by the time the planner sees it, and that drain
     * cannot be repeated, so the plan row is the only place the cleanup can survive the plan
     * process exiting.
     */
    @Test
    void shouldPersistTheDrainResultTheSelectionAlreadyPerformed() {
        // given
        LibraryImpactDrainResult drainResult = new LibraryImpactDrainResult();
        drainResult.addDrainedBatch("com.example:lib", 4L);
        drainResult.setAppliedSeq("com.example:lib", 4L);
        DistributedRunConfig config = DistributedRunConfig.validated("run-drain", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(selectionWithDrainResult(drainResult), "main", "commit-1", false, true, 111222L, noSeedSuites());

        // then
        assertEquals(drainResult, dataStore.readDistributedRunDrainResult("run-drain"));
    }

    /**
     * Verify that a selection carrying no drain result - the normal case, since library impact
     * analysis is optional - leaves the run row's drain result null rather than an empty instance,
     * so the null check remains a usable "nothing was drained" signal for the stage that applies
     * the cleanup.
     */
    @Test
    void shouldPersistANullDrainResultWhenTheSelectionDrainedNothing() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-nodrain", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-1", false, true, 111222L, noSeedSuites());

        // then
        assertNull(dataStore.readDistributedRunDrainResult("run-nodrain"));
    }

    /**
     * Verify that {@link DistributedRunPlanner#plan} stages the selection's breakdown under the
     * run id via {@link DataStore#persistDistributedRunSelectionDetails}, so the sealer can later
     * copy it onto the build's single {@code tia_test_run_history} row. This is the design
     * deviation from the original plan brief: rather than threading the breakdown through the
     * {@link org.tiatesting.core.model.DistributedRun} / {@link
     * org.tiatesting.core.model.DistributedRunPlan} constructors (roughly 95 call sites across the
     * codebase), the breakdown is staged in a separate, run-id-keyed write.
     */
    @Test
    void shouldStageTheSelectionBreakdownUnderTheRunId() {
        // given
        TestRunSelectionDetails details = new TestRunSelectionDetails(
                Collections.singletonList(new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD,
                        "com.example.Foo.bar()V", null, 2)),
                1, 2, 6, 3, 4, 5, SelectionMode.SELECTIVE);
        DistributedRunConfig config = DistributedRunConfig.validated("run-selection-details", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelectionWithSelectionDetails(details), "main", "commit-1", false, true, 1L, noSeedSuites());

        // then
        TestRunSelectionDetails read = dataStore.readDistributedRunSelectionDetails("run-selection-details");
        assertEquals(1, read.getNumModifiedTestFiles());
        assertEquals(2, read.getNumNewTestFiles());
        assertEquals(3, read.getNumPreviouslyFailed());
        assertEquals(4, read.getNumUnsealedMapping());
        assertEquals(5, read.getNumPendingLibrary());
        assertEquals(6, read.getNumTestSupportDependants());
        assertEquals(1, read.getTriggers().size());
        assertEquals("com.example.Foo.bar()V", read.getTriggers().get(0).getName());
    }

    /**
     * Verify that a dynamic-groups plan uses the group count the balancer chose (not a caller
     * supplied one, since none was supplied) and persists the configured target run time on the
     * run row.
     */
    @Test
    void shouldUseBalancerChosenGroupCountAndStoreTargetForDynamicGroups() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-dynamic", null, 25000L, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = threeSuiteSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-2", false, true, 555L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-dynamic");
        assertEquals(25000L, readRun.getTargetRunTimeMs().longValue());
        assertEquals(readRun.getGroupCount(), summary.getGroupCount());
        assertTrue(readRun.getGroupCount() >= 1);
        assertEquals(Long.valueOf(25000L), summary.getTargetMs());
    }

    /**
     * Verify that a fixed-count plan records its configured group count as the groups available,
     * since a fixed count is the pool of runner machines the build has.
     */
    @Test
    void shouldRecordTheFixedGroupCountAsTheGroupsAvailable() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-avail-fixed", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-1", false, true, 1L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-avail-fixed");
        assertEquals(2, readRun.getGroupsAvailable());
    }

    /**
     * Verify that a target-run-time plan records its configured maximum as the groups available
     * even when the balancer needed fewer groups. The wall-clock savings are measured against the
     * full suite spread across every machine the build could have used, so the unused ones count.
     */
    @Test
    void shouldRecordTheMaxGroupsAsTheGroupsAvailableWhenTheBalancerUsesFewer() {
        // given - a target the whole 60s selection fits under in one group, with six available
        DistributedRunConfig config = DistributedRunConfig.validated("run-avail-max", null, 120000L, 6, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-1", false, true, 1L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-avail-max");
        assertEquals(1, readRun.getGroupCount(), "the balancer should need only one group");
        assertEquals(6, readRun.getGroupsAvailable());
    }

    /**
     * Verify that a target-run-time plan with no configured maximum records the groups it used as
     * the groups available, since with no ceiling there is no other pool to measure against.
     */
    @Test
    void shouldRecordTheGroupsUsedAsTheGroupsAvailableWhenThereIsNoMaximum() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-avail-nomax", null, 25000L, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-1", false, true, 1L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-avail-nomax");
        assertEquals(readRun.getGroupCount(), readRun.getGroupsAvailable());
    }

    /**
     * Verify that a declared run source is recorded on the run row as declared, so the sealer
     * stamps the label the build asked for on its history row whichever runner seals.
     */
    @Test
    void shouldRecordTheDeclaredRunSourceOnTheRunRow() {
        // given - a label neither detection outcome could produce
        DistributedRunConfig config =
                DistributedRunConfig.validated("run-source-declared", 2, null, null, null, "NIGHTLY");
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-1", false, true, 1L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-source-declared");
        assertEquals("NIGHTLY", readRun.getRunSource());
    }

    /**
     * Verify that with nothing declared the plan step records the source it detects from its own
     * environment, rather than leaving it null for the sealer to detect from a runner's - the plan
     * step runs on the CI agent, where the CI marker variables are visible.
     */
    @Test
    void shouldRecordTheDetectedRunSourceWhenNoneIsDeclared() {
        // given
        DistributedRunConfig config =
                DistributedRunConfig.validated("run-source-detected", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-1", false, true, 1L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-source-detected");
        assertEquals(RunEnvironment.runSource(), readRun.getRunSource());
    }

    /**
     * Verify that every selected suite appears exactly once in the persisted plan: the union of
     * suite names read back across every group equals {@code selection.getTestsToRun()} exactly.
     * This is the end-to-end assertion of the suite-conservation guard - it checks what actually
     * landed in the datastore, not merely that the planner declined to throw.
     */
    @Test
    void shouldConserveEverySelectedSuiteInThePersistedPlan() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-conserve", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = threeSuiteSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-3", false, true, 999L, noSeedSuites());

        // then
        List<DistributedRunGroup> groups = dataStore.readDistributedRunGroups("run-conserve");
        Set<String> persistedSuites = new HashSet<>();
        for (DistributedRunGroup group : groups) {
            persistedSuites.addAll(dataStore.readDistributedRunGroupSuites("run-conserve", group.getGroupNumber()));
        }
        assertEquals(selection.getTestsToRun(), persistedSuites);
        assertEquals(selection.getTestsToRun().size(), summary.getSelectedSuiteCount());
    }

    /**
     * Verify that a second primary (mapping-owning) plan clears the first primary run's rows
     * entirely, leaving only the new run behind - even when the first run had a group already marked COMPLETED directly via
     * SQL, simulating a build that finished some groups before the second plan superseded it.
     * The WARN naming the unfinished groups is not asserted here since no log-capture harness
     * exists elsewhere in this test tree; only the clearing behaviour is checked directly.
     *
     * @throws Exception if the direct SQL update fails
     */
    @Test
    void shouldClearThePreviousRunAndLeaveOnlyTheNewOnePresent() throws Exception {
        // given
        DistributedRunConfig firstConfig = DistributedRunConfig.validated("run-old", 2, null, null, null, null);
        DistributedRunPlanner firstPlanner = new DistributedRunPlanner(dataStore, firstConfig);
        firstPlanner.plan(threeSuiteSelection(), "main", "commit-old", true, true, 100L, noSeedSuites());
        try (Connection connection = connectionProvider.get();
             Statement statement = connection.createStatement()) {
            // A raw connection from the provider is not pinned to the per-branch schema the way
            // JdbcDataStore.getConnection() pins its own connections, so the schema must be
            // selected explicitly before the unqualified table name below resolves correctly.
            statement.execute("SET SCHEMA \"" + BranchSchema.schemaName("test", null) + "\"");
            statement.executeUpdate("UPDATE tia_distributed_run_group SET status = 'COMPLETED' "
                    + "WHERE run_id = 'run-old' AND group_number = 0");
        }

        DistributedRunConfig secondConfig = DistributedRunConfig.validated("run-new", 2, null, null, null, null);
        DistributedRunPlanner secondPlanner = new DistributedRunPlanner(dataStore, secondConfig);

        // when
        secondPlanner.plan(threeSuiteSelection(), "main", "commit-new", true, true, 200L, noSeedSuites());

        // then
        assertNull(dataStore.readDistributedRun("run-old"));
        assertTrue(dataStore.readDistributedRunGroups("run-old").isEmpty());
        List<DistributedRun> all = dataStore.readAllDistributedRuns();
        assertEquals(1, all.size());
        assertEquals("run-new", all.get(0).getRunId());
    }

    /**
     * Verify that the mapping overhead reaches the balancer's weights: planning the same selection
     * twice, once with coverage collection on and once off, produces a higher persisted
     * {@code estimatedTotalMs} when coverage is on. Without this check, a caller accidentally
     * passing {@code collectingCoverage=false} unconditionally would go unnoticed, since the
     * planner would still run without error.
     */
    @Test
    void shouldIncludeMappingOverheadInEstimatedTotalWhenCollectingCoverage() {
        // given
        DistributedRunConfig configWithCoverage = DistributedRunConfig.validated("run-coverage", 2, null, null, null, null);
        DistributedRunConfig configWithoutCoverage = DistributedRunConfig.validated("run-no-coverage", 2, null, null, null, null);
        TestSelectorResult selection = threeSuiteSelection();

        // when
        new DistributedRunPlanner(dataStore, configWithoutCoverage)
                .plan(selection, "main", "commit-a", false, true, 1L, noSeedSuites());
        DistributedRun withoutCoverage = dataStore.readDistributedRun("run-no-coverage");
        // planning a second run clears the first, so read it back before planning again
        long estimatedWithoutCoverage = withoutCoverage.getEstimatedTotalMs();

        new DistributedRunPlanner(dataStore, configWithCoverage)
                .plan(selection, "main", "commit-b", true, true, 2L, noSeedSuites());
        DistributedRun withCoverage = dataStore.readDistributedRun("run-coverage");

        // then
        assertTrue(withCoverage.getEstimatedTotalMs() > estimatedWithoutCoverage,
                "expected coverage-collecting run's estimated total (" + withCoverage.getEstimatedTotalMs()
                        + ") to exceed the non-coverage run's (" + estimatedWithoutCoverage + ")");
    }

    /**
     * Verify that an empty selection plans no groups in fixed group-count mode - not one empty
     * group per configured slot - so the pipeline starts no runner jobs for a build with nothing
     * to run, and that the plan step then seals the run itself, since no runner exists to.
     */
    @Test
    void plan_emptySelectionWithFixedGroupCount_plansNoGroupsAndSealsTheRun() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-empty", 3, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        DistributedRunPlanSummary summary = planner.plan(emptySelection(), "main", "commit-empty",
                true, true, 42L, noSeedSuites());

        // then
        assertEquals(0, summary.getGroupCount());
        assertEquals(0, summary.getSelectedSuiteCount());
        DistributedRun readRun = dataStore.readDistributedRun("run-empty");
        assertEquals(0, readRun.getGroupCount());
        assertEquals(3, readRun.getGroupsAvailable(),
                "the configured groups stay the pool the wall-clock savings are measured against");
        assertTrue(dataStore.readDistributedRunGroups("run-empty").isEmpty());
        assertEquals(DistributedRunStatus.SEALED, readRun.getStatus());
        assertEquals("run-empty-planner", readRun.getSealedBy());
    }

    /**
     * Verify that an empty selection plans no groups in target-run-time mode either, where it
     * used to fall back to a single empty group that a runner job then had to be started for.
     */
    @Test
    void plan_emptySelectionWithTargetRunTime_plansNoGroupsAndSealsTheRun() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-empty-target", null,
                1_800_000L, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        DistributedRunPlanSummary summary = planner.plan(emptySelection(), "main", "commit-empty",
                true, true, 42L, noSeedSuites());

        // then
        assertEquals(0, summary.getGroupCount());
        assertTrue(summary.isTargetMet());
        DistributedRun readRun = dataStore.readDistributedRun("run-empty-target");
        assertEquals(0, readRun.getGroupCount());
        assertEquals(1, readRun.getGroupsAvailable(),
                "with no maxGroups there is no pool, and the wall-clock baseline is divided by it");
        assertEquals(DistributedRunStatus.SEALED, readRun.getStatus());
    }

    /**
     * Verify the plan-time seal of an empty plan does what a runner's seal would have: advances
     * the stored commit past a build that changed nothing any test covers, and writes the build's
     * one history row - no groups, nothing run, every tracked suite ignored - credited the whole
     * full-suite baseline as savings, serial and wall clock alike.
     */
    @Test
    void plan_emptySelectionOwningTheMapping_advancesTheCommitAndRecordsAZeroGroupHistoryRow() {
        // given - a prior commit, a 60s full-suite baseline and 4 tracked suites
        seedCoreData("prior-commit", 60_000L);
        seedTrackedSuites("com.example.ATest", "com.example.BTest", "com.example.CTest",
                "com.example.DTest");
        DistributedRunConfig config = DistributedRunConfig.validated("run-empty-seal", 3, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(emptySelection(), "main", "commit-empty", true, true, 42L, noSeedSuites());

        // then
        assertEquals("commit-empty", dataStore.getTiaCore().getCommitValue());
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size());
        TestRunHistoryEntry entry = history.get(0);
        assertEquals("run-empty-seal", entry.getRunId());
        assertEquals(Integer.valueOf(0), entry.getGroupCount());
        assertEquals(Integer.valueOf(3), entry.getGroupsAvailable());
        assertEquals(0, entry.getNumSuitesRan());
        assertEquals(4, entry.getNumSuitesIgnored());
        assertEquals(0L, entry.getDurationMs());
        assertEquals(42L, entry.getRunTimestampMs());
        assertEquals(60_000L, entry.getTimeSavingsMs());
        assertEquals(20_000L, entry.getWallClockSavingsMs(),
                "the 60s baseline spread across the 3 groups available");
        assertTrue(entry.isUpdatedDbMapping());
    }

    /**
     * Verify that a build not owning the mapping still gets its history row from the plan-time
     * seal, but leaves the stored commit alone - that commit describes a mapping this build does
     * not own, the same rule a runner's seal follows.
     */
    @Test
    void plan_emptySelectionNotOwningTheMapping_recordsHistoryButLeavesTheCommit() {
        // given
        seedCoreData("prior-commit", 60_000L);
        DistributedRunConfig config = DistributedRunConfig.validated("run-empty-readonly", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(emptySelection(), "main", "commit-empty", false, true, 42L, noSeedSuites());

        // then
        assertEquals("prior-commit", dataStore.getTiaCore().getCommitValue());
        List<TestRunHistoryEntry> history = dataStore.readTestRunHistory();
        assertEquals(1, history.size());
        assertFalse(history.get(0).isUpdatedDbMapping());
        assertEquals(DistributedRunStatus.SEALED,
                dataStore.readDistributedRun("run-empty-readonly").getStatus());
    }

    /**
     * Verify that with history updates off the plan-time seal writes no history row, while still
     * advancing the commit and retiring the run.
     */
    @Test
    void plan_emptySelectionWithHistoryOff_writesNoHistoryRow() {
        // given
        seedCoreData("prior-commit", 60_000L);
        DistributedRunConfig config = DistributedRunConfig.validated("run-empty-nohistory", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(emptySelection(), "main", "commit-empty", true, false, 42L, noSeedSuites());

        // then
        assertTrue(dataStore.readTestRunHistory().isEmpty());
        assertEquals("commit-empty", dataStore.getTiaCore().getCommitValue());
        assertEquals(DistributedRunStatus.SEALED,
                dataStore.readDistributedRun("run-empty-nohistory").getStatus());
    }

    /**
     * Verify a plan with groups is left for its runners to seal: the plan step must never retire a
     * run whose groups have not run yet.
     */
    @Test
    void plan_selectionWithSuites_isNotSealedAtPlanTime() {
        // given
        seedCoreData("prior-commit", 60_000L);
        DistributedRunConfig config = DistributedRunConfig.validated("run-with-groups", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-1", true, true, 42L, noSeedSuites());

        // then
        DistributedRun readRun = dataStore.readDistributedRun("run-with-groups");
        assertEquals(DistributedRunStatus.OPEN, readRun.getStatus());
        assertNull(readRun.getSealedBy());
        assertEquals("prior-commit", dataStore.getTiaCore().getCommitValue());
        assertTrue(dataStore.readTestRunHistory().isEmpty());
    }

    /**
     * Verify a fixed group count larger than the selection plans one group per selected suite, so
     * the pipeline starts no runner job for a group with nothing in it, while the run row still
     * records the configured count as the groups available - the pool the wall-clock savings are
     * measured against is the one the build had, not the one it needed.
     */
    @Test
    void plan_fixedGroupCountAboveTheSuiteCount_plansOneGroupPerSuite() {
        // given - three selected suites and five configured groups
        DistributedRunConfig config = DistributedRunConfig.validated("run-capped", 5, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        DistributedRunPlanSummary summary = planner.plan(threeSuiteSelection(), "main", "commit-1",
                false, true, 1L, noSeedSuites());

        // then
        assertEquals(3, summary.getGroupCount());
        DistributedRun readRun = dataStore.readDistributedRun("run-capped");
        assertEquals(3, readRun.getGroupCount());
        assertEquals(5, readRun.getGroupsAvailable());
        for (DistributedRunGroup group : dataStore.readDistributedRunGroups("run-capped")) {
            assertEquals(1, dataStore.readDistributedRunGroupSuites("run-capped",
                    group.getGroupNumber()).size());
        }
    }

    /**
     * Verify a seed run that finds fewer suites on disk than the configured group count splits
     * them one per group rather than planning empty seed groups.
     */
    @Test
    void plan_seedSelectionWithFewerScannedSuitesThanGroups_plansOneGroupPerSuite() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-capped", 4, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        DistributedRunPlanSummary summary = planner.plan(runAllTestsSelection(), "main",
                "commit-seed", true, true, 1L, seedSuites("com.example.T1", "com.example.T2"));

        // then
        assertEquals(2, summary.getGroupCount());
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
        assertEquals(4, dataStore.readDistributedRun("run-seed-capped").getGroupsAvailable());
    }

    /**
     * Verify that a seed run with suites discovered on disk splits them across the configured
     * group count instead of collapsing to one group: every configured group is planned, the
     * suites are divided by even count, their union is exactly the scanned set (so each runs once),
     * and the run is still recorded as a seed run. Also pins that the 1ms-per-suite weight used only
     * to drive that even split never leaks out as a time estimate: the summary, the persisted run
     * row, and every persisted group all carry a zeroed estimate, not the suite count.
     */
    @Test
    void plan_seedSelectionWithScannedSuites_splitsAcrossConfiguredGroups() {
        // given a 4-group config, a seed selection, and 8 suites found on disk
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-split", 4, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = runAllTestsSelection();
        Supplier<Set<String>> scan = seedSuites(
                "com.example.T1", "com.example.T2", "com.example.T3", "com.example.T4",
                "com.example.T5", "com.example.T6", "com.example.T7", "com.example.T8");

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-seed-split", true, true, 1L, scan);

        // then the summary and persisted plan report four groups and a seed run
        assertEquals(4, summary.getGroupCount());
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
        DistributedRun readRun = dataStore.readDistributedRun("run-seed-split");
        assertEquals(4, readRun.getGroupCount());
        assertEquals(SelectionMode.SEED, readRun.getSelectionMode());

        // and the eight suites are split evenly (two per group) with their union intact
        List<DistributedRunGroup> groups = dataStore.readDistributedRunGroups("run-seed-split");
        assertEquals(4, groups.size());
        Set<String> union = new HashSet<>();
        for (DistributedRunGroup group : groups) {
            List<String> groupSuites = dataStore.readDistributedRunGroupSuites("run-seed-split", group.getGroupNumber());
            assertEquals(2, groupSuites.size());
            union.addAll(groupSuites);
        }
        assertEquals(8, union.size());

        // and the even-count weight used to drive the split is not reported as a real time estimate
        // anywhere it is persisted or summarised - 8, the suite count, must never appear as ms
        assertEquals(0L, summary.getTotalEstimatedMs());
        assertEquals(0L, summary.getHeaviestGroupMs());
        assertEquals(0L, readRun.getEstimatedTotalMs());
        for (DistributedRunGroup group : groups) {
            assertEquals(0L, group.getEstimatedMs());
        }
    }

    /**
     * Verify that a seed run whose disk scan finds nothing falls back to a single empty group -
     * today's behaviour - rather than planning empty groups the pipeline would fan out to for no
     * reason.
     */
    @Test
    void plan_seedSelectionWithEmptyScan_fallsBackToSingleEmptyGroup() {
        // given an 8-group config but a seed scan that finds no suites
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-empty", 8, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);

        // when
        DistributedRunPlanSummary summary = planner.plan(runAllTestsSelection(), "main",
                "commit-seed-empty", true, true, 1L, noSeedSuites());

        // then
        assertEquals(1, summary.getGroupCount());
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
        assertTrue(dataStore.readDistributedRunGroupSuites("run-seed-empty", 0).isEmpty());
    }

    /**
     * Verify that a seed run with no suites discovered on disk plans exactly one empty group,
     * regardless of the configured group count: with nothing scanned there is nothing to split, so
     * the single runner runs every test and records the mapping the next build plans from.
     */
    @Test
    void plan_seedSelectionWithoutScannedSuites_plansOneEmptyGroup() {
        // given a config asking for 8 groups, but a seed selection and an empty disk scan
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed", 8, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = runAllTestsSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-seed", true, true, 1L, noSeedSuites());

        // then - the summary reports exactly one group and a seed run
        assertEquals(1, summary.getGroupCount());
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
        assertEquals(0, summary.getSelectedSuiteCount());

        // and - the persisted plan itself carries exactly one group with an empty suite list,
        // which is what a runner actually claims from
        DistributedRun readRun = dataStore.readDistributedRun("run-seed");
        assertEquals(1, readRun.getGroupCount());
        List<DistributedRunGroup> groups = dataStore.readDistributedRunGroups("run-seed");
        assertEquals(1, groups.size());
        assertEquals(DistributedRunGroupStatus.PENDING, groups.get(0).getStatus());
        assertTrue(dataStore.readDistributedRunGroupSuites("run-seed", 0).isEmpty());
    }

    /**
     * Verifies that a seed run ignores the configured target run time too, not only a fixed group
     * count: planning against a dynamic-groups config with a target small enough that it would
     * normally force several groups still plans exactly one, both in the summary and in the
     * persisted plan.
     */
    @Test
    void plan_seedSelection_plansExactlyOneGroupIgnoringConfiguredTargetRunTime() {
        // given a dynamic-groups config with a target so small it would normally force many groups
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-target", null, 1000L, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = runAllTestsSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-seed-target", true, true, 1L, noSeedSuites());

        // then
        assertEquals(1, summary.getGroupCount());
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
        DistributedRun readRun = dataStore.readDistributedRun("run-seed-target");
        assertEquals(1, readRun.getGroupCount());
        List<DistributedRunGroup> groups = dataStore.readDistributedRunGroups("run-seed-target");
        assertEquals(1, groups.size());
    }

    /**
     * Verify that a seed run in target-run-time mode with a max-groups ceiling splits the scanned
     * suites across that ceiling: with no run times a real target cannot be honoured, so the
     * ceiling is what the seed fans out to.
     */
    @Test
    void plan_seedSelectionTargetModeWithMaxGroups_splitsAcrossMaxGroups() {
        // given a target-run-time config with a max of 3 groups, a seed selection, and 6 scanned suites
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-target-max", null, 1000L, 3, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        Supplier<Set<String>> scan = seedSuites("a.T1", "a.T2", "a.T3", "a.T4", "a.T5", "a.T6");

        // when
        DistributedRunPlanSummary summary = planner.plan(runAllTestsSelection(), "main",
                "commit-seed-target-max", true, true, 1L, scan);

        // then the seed fans out to the three-group ceiling with the suites split evenly
        assertEquals(3, summary.getGroupCount());
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
        List<DistributedRunGroup> groups = dataStore.readDistributedRunGroups("run-seed-target-max");
        assertEquals(3, groups.size());
        Set<String> union = new HashSet<>();
        for (DistributedRunGroup group : groups) {
            union.addAll(dataStore.readDistributedRunGroupSuites("run-seed-target-max", group.getGroupNumber()));
        }
        assertEquals(6, union.size());
    }

    /**
     * Verify that a seed run in target-run-time mode with no max-groups ceiling keeps the
     * single-group seed even when suites are found on disk: with no ceiling and no run times there
     * is no defensible group count to fan out to, so the seed stays one group.
     */
    @Test
    void plan_seedSelectionTargetModeNoMaxGroups_staysSingleGroupEvenWithScannedSuites() {
        // given a target-run-time config with no ceiling, a seed selection, and scanned suites
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-target-nomax", null, 1000L, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        Supplier<Set<String>> scan = seedSuites("a.T1", "a.T2", "a.T3");

        // when
        DistributedRunPlanSummary summary = planner.plan(runAllTestsSelection(), "main",
                "commit-seed-target-nomax", true, true, 1L, scan);

        // then it stays a single group
        assertEquals(1, summary.getGroupCount());
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
    }

    /**
     * Verifies that {@link DistributedRunPlanSummary#isSeedRun()} is false for an ordinary,
     * non-seed plan, so a pipeline reading the summary or {@code tia-run-plan.json} can rely on
     * the flag to distinguish the two cases.
     */
    @Test
    void plan_nonSeedSelection_reportsSeedRunFalse() {
        // given an ordinary selection with a stored mapping
        DistributedRunConfig config = DistributedRunConfig.validated("run-not-seed", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = threeSuiteSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-not-seed", false, true, 1L, noSeedSuites());

        // then
        assertEquals(SelectionMode.SELECTIVE, summary.getSelectionMode());
    }

    /**
     * The seed-suite provider must never be invoked on a non-seed plan: the disk scan is a
     * seed-only cost and must stay off the ordinary, mapping-backed plan path. Passes a provider
     * that throws if it is ever called and asserts a normal non-seed plan completes without touching
     * it, so a future change that eagerly scanned on every plan would fail here.
     */
    @Test
    void plan_nonSeedSelection_neverInvokesTheSeedSuiteProvider() {
        // given a non-seed selection and a provider that fails the test if it is ever called
        DistributedRunConfig config = DistributedRunConfig.validated("run-no-scan", 2, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        Supplier<Set<String>> throwingProvider = () -> {
            throw new AssertionError("the seed-suite provider must not be invoked on a non-seed plan");
        };

        // when
        DistributedRunPlanSummary summary = planner.plan(threeSuiteSelection(), "main",
                "commit-no-scan", false, true, 1L, throwingProvider);

        // then
        assertEquals(SelectionMode.SELECTIVE, summary.getSelectionMode());
    }

    /**
     * Verifies that {@code selectionMode} reaches {@code tia-run-plan.json}: a seed run's summary
     * renders the field as JSON {@code true}, the signal a pipeline needs to explain why it only
     * received one job despite the configured group count.
     */
    @Test
    void plan_seedSelection_jsonReportsSeedRunTrue() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-json", 5, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = runAllTestsSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main", "commit-seed-json", true, true, 1L, noSeedSuites());

        // then
        assertTrue(summary.toJson().contains("\"selectionMode\": \"SEED\","));
    }

    /**
     * Verifies that a seed run still succeeds - does not throw, and still persists a valid
     * one-group plan - when {@code collectingCoverage} is false, the condition under which {@link
     * DistributedRunPlanner} logs a WARN naming {@code tiaUpdateDBMapping} because that run will
     * not actually write the mapping the seed run exists to seed. The WARN text itself is not
     * asserted here since no log-capture harness exists in this test tree, matching this class's
     * existing convention of checking only the resulting behaviour for its other WARN condition
     * ({@link #shouldClearThePreviousRunAndLeaveOnlyTheNewOnePresent}); only the behaviour that
     * the seed plan still persists correctly is checked.
     */
    @Test
    void plan_seedSelectionWithoutCollectingCoverage_stillPersistsAValidSeedPlan() {
        // given a seed selection and collectingCoverage=false, the condition that triggers the
        // WARN naming tiaUpdateDBMapping
        DistributedRunConfig config = DistributedRunConfig.validated("run-seed-no-coverage", 3, null, null, null, null);
        DistributedRunPlanner planner = new DistributedRunPlanner(dataStore, config);
        TestSelectorResult selection = runAllTestsSelection();

        // when
        DistributedRunPlanSummary summary = planner.plan(selection, "main",
                "commit-seed-no-coverage", false, true, 1L, noSeedSuites());

        // then - the plan still succeeds and is still a one-group seed run
        assertEquals(SelectionMode.SEED, summary.getSelectionMode());
        assertEquals(1, summary.getGroupCount());
        DistributedRun readRun = dataStore.readDistributedRun("run-seed-no-coverage");
        assertEquals(1, readRun.getGroupCount());
    }

    /**
     * Verifies that {@link DistributedRunPlanner#balance} - the {@code select-tests} preview's
     * entry point - collapses a seed selection to the same single empty group {@link
     * DistributedRunPlanner#plan} would persist, so the preview and the real plan can never
     * disagree about what a seed run looks like.
     */
    @Test
    void balance_seedSelection_producesOneEmptyGroup() {
        // given a selection with no stored mapping yet, and a group count that would otherwise
        // apply
        TestSelectorResult selection = runAllTestsSelection();

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, true, 8, null, null, noSeedSuites());

        // then
        assertEquals(1, result.getGroupCount());
        assertTrue(result.getGroups().get(0).getSuiteNames().isEmpty());
        assertTrue(result.isTargetMet());
        assertEquals(0L, result.getTotalEstimatedMs());
    }

    /**
     * Verifies that {@link DistributedRunPlanner#balance} zeroes a split seed's per-group estimate
     * too, not only the fallback single-empty-group case: the 1ms-per-suite weight that drives the
     * even split is an internal balancing device, not a time measurement, so it must not surface as
     * {@code getTotalEstimatedMs()} / {@code getHeaviestGroupMs()} on the {@code select-tests}
     * preview's own entry point either - not only on the persisted {@link
     * DistributedRunPlanner#plan}.
     */
    @Test
    void balance_seedSelectionWithScannedSuites_zeroesTheSplitsEstimate() {
        // given a selection with no stored mapping yet and suites the disk scan finds
        TestSelectorResult selection = runAllTestsSelection();
        Supplier<Set<String>> scan = seedSuites("com.example.T1", "com.example.T2", "com.example.T3",
                "com.example.T4");

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, true, 2, null, null, scan);

        // then the suites are split across two groups, but no group and no total carries the
        // suite-count-as-ms figure the uniform balancing weight would otherwise leak
        assertEquals(2, result.getGroupCount());
        assertEquals(0L, result.getTotalEstimatedMs());
        assertEquals(0L, result.getHeaviestGroupMs());
        for (SuiteGroup group : result.getGroups()) {
            assertEquals(0L, group.getEstimatedMs());
        }
    }

    /**
     * The fixed per-JVM cost the selection carries reaches every group, once each. This is the
     * whole point of carrying it apart from the capture overhead: a split build duplicates it, so
     * three groups cost three copies where one host would have paid one.
     */
    @Test
    void balance_chargesTheSelectionsFixedOverheadOncePerGroup() {
        // given - three suites totalling 60s, and a 5s per-JVM cost
        TestSelectorResult selection = threeSuiteSelectionWithFixedOverhead(5000L);

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, true, 3, null, null, noSeedSuites());

        // then - each of the three groups carries one suite and one copy of the cost
        assertEquals(3, result.getGroupCount());
        assertEquals(75000L, result.getTotalEstimatedMs(),
                "60s of suites plus three copies of the 5s start-up: splitting the build "
                        + "duplicates that cost rather than dividing it");
        assertEquals(35000L, result.getHeaviestGroupMs(),
                "the heaviest group is its 30s suite plus its own 5s start-up");
    }

    /**
     * A run that does not collect coverage pays no fixed cost, matching how the capture overhead is
     * gated: the measured value includes the final coverage dump, which such a run never performs.
     */
    @Test
    void balance_withoutCoverageChargesNoFixedOverhead() {
        // given
        TestSelectorResult selection = threeSuiteSelectionWithFixedOverhead(5000L);

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, false, 3, null, null, noSeedSuites());

        // then
        assertEquals(60000L, result.getTotalEstimatedMs(),
                "with no coverage collected there is no per-JVM coverage cost to charge");
    }

    /**
     * Verifies that {@link DistributedRunPlanner#balance} weights and balances a selection exactly
     * as {@link DistributedRunPlanner#plan} would, without needing a distributed run id - the
     * select-tests grouping preview's entry point - and, critically, persists nothing: the
     * datastore has no runs before or after the call.
     */
    @Test
    void balance_producesGroupingWithoutPersistingAnything() {
        // given
        TestSelectorResult selection = threeSuiteSelection();

        // when
        GroupingResult result = DistributedRunPlanner.balance(selection, false, 2, null, null, noSeedSuites());

        // then - a valid grouping was produced ...
        assertEquals(2, result.getGroupCount());
        assertEquals(selection.getSelectedTestRunTimesMs().values().stream().mapToLong(Long::longValue).sum(),
                result.getTotalEstimatedMs());
        // ... and nothing was persisted
        assertTrue(dataStore.readAllDistributedRuns().isEmpty());
    }

    /**
     * Verifies that {@link DistributedRunPlanner#balance} rejects a call that supplies neither or
     * both of {@code groupCount} and {@code targetRunTimeMs}, the same mutually-exclusive-mode
     * rule {@link DistributedRunConfig#validated} enforces, since this method validates that shape
     * itself rather than requiring a validated config.
     */
    @Test
    void balance_neitherGroupCountNorTargetRunTime_throws() {
        // given
        TestSelectorResult selection = threeSuiteSelection();

        // when / then
        assertThrows(IllegalArgumentException.class,
                () -> DistributedRunPlanner.balance(selection, false, null, null, null, noSeedSuites()));
    }

    /**
     * Verifies directly that {@link DistributedRunPlanner#balance} rejects
     * {@code maxGroups} combined with a fixed {@code groupCount} - a shape {@link
     * org.tiatesting.core.distributed.TestGroupBalancer} alone never checked - because it shares
     * {@link DistributedRunConfig#validateGroupingShape} with {@link DistributedRunConfig#validated}.
     * Before the fix, a {@code select-tests} preview with this exact misconfiguration would render
     * happily while the real {@code dist-plan} goal failed on the same input.
     */
    @Test
    void balance_maxGroupsWithFixedGroupCount_throwsNamingBothProperties() {
        // given
        TestSelectorResult selection = threeSuiteSelection();

        // when
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DistributedRunPlanner.balance(selection, false, 4, null, 8, noSeedSuites()));

        // then
        assertTrue(ex.getMessage().contains("tiaDistributedMaxGroups"),
                "message should name tiaDistributedMaxGroups, was: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("tiaDistributedGroupCount"),
                "message should name tiaDistributedGroupCount, was: " + ex.getMessage());
    }

    /**
     * Verifies that a {@code groupCount} below 1 is rejected by {@link DistributedRunPlanner#balance}
     * with a message naming the user-facing property {@code tiaDistributedGroupCount}, not the
     * generic internal message {@link org.tiatesting.core.distributed.TestGroupBalancer} would have
     * produced, since the shared shape check now runs before the balancer is ever reached.
     */
    @Test
    void balance_groupCountBelowOne_throwsNamingTiaDistributedGroupCount() {
        // given
        TestSelectorResult selection = threeSuiteSelection();

        // when
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DistributedRunPlanner.balance(selection, false, 0, null, null, noSeedSuites()));

        // then
        assertTrue(ex.getMessage().contains("tiaDistributedGroupCount"),
                "message should name tiaDistributedGroupCount, was: " + ex.getMessage());
    }

    /**
     * Verifies that {@link DistributedRunPlanner#balance} (the preview's entry
     * point) and {@link DistributedRunConfig#validated} (the real plan's entry point) reject the
     * exact same invalid shape - both groupCount and targetRunTimeMs set - with the exact same
     * message, so a preview can never say a configuration is fine when the real plan would then
     * reject it.
     */
    @Test
    void balance_and_validated_agreeOnBothSetErrorMessage() {
        // given - both groupCount and targetRunTimeMs set, the exact preview-vs-plan mismatch
        // this guards against
        TestSelectorResult selection = threeSuiteSelection();

        // when
        IllegalArgumentException fromBalance = assertThrows(IllegalArgumentException.class,
                () -> DistributedRunPlanner.balance(selection, false, 4, 60000L, null, noSeedSuites()));
        IllegalArgumentException fromValidated = assertThrows(IllegalArgumentException.class,
                () -> DistributedRunConfig.validated("run-1", 4, 60000L, null, null, null));

        // then - both entry points produce the exact same message
        assertEquals(fromValidated.getMessage(), fromBalance.getMessage());
    }

    /**
     * Verify the plan records whether the build owns mapping updates on its run row, for both
     * values, since that flag decides which later plans may delete the run.
     */
    @Test
    void plan_recordsWhetherTheBuildUpdatesTheMapping() {
        // given
        DistributedRunPlanner primary = new DistributedRunPlanner(dataStore,
                DistributedRunConfig.validated("run-primary", 2, null, null, null, null));
        DistributedRunPlanner preflight = new DistributedRunPlanner(dataStore,
                DistributedRunConfig.validated("run-preflight", 2, null, null, null, null));

        // when
        primary.plan(threeSuiteSelection(), "main", "commit-1", true, true, 1000L, noSeedSuites());
        preflight.plan(threeSuiteSelection(), "main", "commit-1", false, true, 2000L, noSeedSuites());

        // then
        assertTrue(dataStore.readDistributedRun("run-primary").isUpdatesMapping());
        assertFalse(dataStore.readDistributedRun("run-preflight").isUpdatesMapping());
    }

    /**
     * Verifies the ordering {@link DistributedRunPlanner#plan} depends on: {@link
     * DataStore#readAllDistributedRuns()} must be called before {@link
     * DataStore#persistDistributedRunPlan} in the same {@code plan()} call, because the persist
     * deletes the runs it replaces in the same transaction - once it runs, the evidence the read
     * exists to find is gone. Uses a dynamic-proxy {@link DataStore} wrapper that records the order
     * the two methods are invoked in, rather than a log-capture harness, since the ordering (not
     * the log text) is what {@code warnAboutRunsBeingDeleted} exists to get right.
     *
     * <p>Bite-checked by temporarily moving the {@code warnAboutRunsBeingDeleted(...)} call in
     * {@link DistributedRunPlanner#plan} to below {@code dataStore.persistDistributedRunPlan(...)}
     * and re-running this test: it failed, as expected, before the change was reverted.
     */
    @Test
    void plan_readsAllDistributedRunsBeforePersisting() {
        // given
        DistributedRunConfig config = DistributedRunConfig.validated("run-order", 2, null, null, null, null);
        List<String> callOrder = new ArrayList<>();
        DataStore recordingDataStore = recordingDataStore(dataStore, callOrder);
        DistributedRunPlanner planner = new DistributedRunPlanner(recordingDataStore, config);

        // when
        planner.plan(threeSuiteSelection(), "main", "commit-order", false, true, 1L, noSeedSuites());

        // then
        assertEquals(2, callOrder.size(), "expected exactly one read and one persist call: " + callOrder);
        assertEquals("readAllDistributedRuns", callOrder.get(0));
        assertEquals("persistDistributedRunPlan", callOrder.get(1));
    }

    /**
     * Wrap a {@link DataStore} in a JDK dynamic proxy that forwards every call to {@code delegate}
     * unchanged, but first appends the method name to {@code callOrder} for the two methods {@link
     * DistributedRunPlanner#plan}'s ordering guarantee is about - {@code readAllDistributedRuns}
     * and {@code persistDistributedRunPlan}.
     *
     * @param delegate the real data store to forward every call to
     * @param callOrder the list to append recorded method names to, in call order
     * @return a {@link DataStore} proxy that behaves exactly like {@code delegate} but records
     *         call order for the two methods named above
     */
    private static DataStore recordingDataStore(DataStore delegate, List<String> callOrder) {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if (name.equals("readAllDistributedRuns") || name.equals("persistDistributedRunPlan")) {
                callOrder.add(name);
            }
            try {
                return method.invoke(delegate, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return (DataStore) Proxy.newProxyInstance(DataStore.class.getClassLoader(),
                new Class<?>[] { DataStore.class }, handler);
    }

    /**
     * Wrap a {@link DataStore} so every {@code readDistributedRunGroups} call records the run id it
     * was asked for. The planner reads a previous run's groups only to warn about it, so this shows
     * which runs a plan warned about without a log-capture harness.
     *
     * @param delegate the real data store to forward every call to
     * @param groupReads the list to append each requested run id to
     * @return the recording proxy
     */
    private static DataStore groupReadRecordingDataStore(DataStore delegate, List<String> groupReads) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().equals("readDistributedRunGroups")) {
                groupReads.add((String) args[0]);
            }
            try {
                return method.invoke(delegate, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return (DataStore) Proxy.newProxyInstance(DataStore.class.getClassLoader(),
                new Class<?>[] { DataStore.class }, handler);
    }

    /**
     * Reproduces the reported failure end to end: a preflight build planning while another
     * preflight build is running must leave the first build's plan readable by its runners, and
     * must not name it in a supersession warning.
     */
    @Test
    void plan_concurrentPreflightRunSurvivesAndIsNotWarnedAbout() {
        // given
        new DistributedRunPlanner(dataStore, DistributedRunConfig.validated("pre-a", 2, null, null, null, null))
                .plan(threeSuiteSelection(), "main", "commit-1", false, true, 1000L, noSeedSuites());
        List<String> groupReads = new ArrayList<>();
        DistributedRunPlanner second = new DistributedRunPlanner(groupReadRecordingDataStore(dataStore, groupReads),
                DistributedRunConfig.validated("pre-b", 2, null, null, null, null));

        // when
        second.plan(threeSuiteSelection(), "main", "commit-1", false, true, 2000L, noSeedSuites());

        // then
        DistributedRun survivor = new DistributedRunCoordinator(dataStore,
                DistributedRunConfig.forRunner("pre-a", "runner-1")).readRun();
        assertEquals("pre-a", survivor.getRunId());
        assertFalse(groupReads.contains("pre-a"), "a kept concurrent run must not be read for a warning");
    }

    /**
     * Verify primary supersession still happens and is still warned about: the earlier unsealed
     * primary run's groups are read for the warning, its rows are gone, and its runner fails.
     */
    @Test
    void plan_primarySupersedesAnUnsealedPrimaryRunAndWarnsAboutIt() {
        // given
        new DistributedRunPlanner(dataStore, DistributedRunConfig.validated("primary-1", 2, null, null, null, null))
                .plan(threeSuiteSelection(), "main", "commit-1", true, true, 1000L, noSeedSuites());
        List<String> groupReads = new ArrayList<>();
        DistributedRunPlanner second = new DistributedRunPlanner(groupReadRecordingDataStore(dataStore, groupReads),
                DistributedRunConfig.validated("primary-2", 2, null, null, null, null));

        // when
        second.plan(threeSuiteSelection(), "main", "commit-2", true, true, 2000L, noSeedSuites());

        // then
        assertTrue(groupReads.contains("primary-1"));
        DistributedRunCoordinator staleRunner = new DistributedRunCoordinator(dataStore,
                DistributedRunConfig.forRunner("primary-1", "runner-1"));
        IllegalStateException failure = assertThrows(IllegalStateException.class, staleRunner::readRun);
        assertTrue(failure.getMessage().contains("No distributed run is planned under tiaRunId 'primary-1'"));
    }

    /**
     * Verify an unsealed preflight run past the age limit is read for the abandoned warning and
     * deleted.
     */
    @Test
    void plan_abandonedPreflightRunIsWarnedAboutAndDeleted() {
        // given
        new DistributedRunPlanner(dataStore, DistributedRunConfig.validated("pre-old", 2, null, null, null, null))
                .plan(threeSuiteSelection(), "main", "commit-1", false, true, 1000L, noSeedSuites());
        List<String> groupReads = new ArrayList<>();
        DistributedRunPlanner later = new DistributedRunPlanner(groupReadRecordingDataStore(dataStore, groupReads),
                DistributedRunConfig.validated("pre-new", 2, null, null, null, null));

        // when
        later.plan(threeSuiteSelection(), "main", "commit-1", false, true,
                1001L + DistributedRunRetention.ABANDONED_AGE_MS, noSeedSuites());

        // then
        assertTrue(groupReads.contains("pre-old"));
        assertNull(dataStore.readDistributedRun("pre-old"));
    }

    /**
     * Verifies that a previous run which reached {@code SEALED} needs no warning at all - {@link
     * DistributedRunPlanner#incompleteGroupsToWarnAbout} returns {@code null} - regardless of what
     * its groups' statuses are, since a sealed run completed cleanly and left no abandoned work
     * behind.
     */
    @Test
    void incompleteGroupsToWarnAbout_sealedRun_returnsNull() {
        // given - a SEALED run whose groups happen to still be PENDING (irrelevant once sealed)
        DistributedRun sealedRun = new DistributedRun("run-sealed", "main", "commit-1",
                DistributedRunStatus.SEALED, 1, 1, null, 1000L, 1L, "runner-1", 2L, SelectionMode.SELECTIVE, null, true);
        List<DistributedRunGroup> groups = Collections.singletonList(
                DistributedRunGroup.pending("run-sealed", 0, 1000L));

        // when
        List<String> result = DistributedRunPlanner.incompleteGroupsToWarnAbout(sealedRun, groups,
                Collections.<Integer, List<String>>emptyMap(), Collections.<Integer, Integer>emptyMap());

        // then
        assertNull(result, "a sealed run should need no warning at all");
    }

    /**
     * Verifies the finding this method exists to fix: a previous run whose every group reached
     * {@code COMPLETED} but whose own status is still {@code OPEN} - the sealer died after the
     * last group finished - must still be warned about, with an empty (non-null) incomplete-group
     * list, distinct from both the sealed case (no warning) and the incomplete-groups case (a
     * populated list).
     */
    @Test
    void incompleteGroupsToWarnAbout_allGroupsCompletedButRunNotSealed_returnsEmptyNonNullList() {
        // given - every group COMPLETED, but the run itself never reached SEALED
        DistributedRun unsealedRun = new DistributedRun("run-unsealed", "main", "commit-1",
                DistributedRunStatus.OPEN, 2, 2, null, 2000L, 1L, null, null, SelectionMode.SELECTIVE, null, true);
        List<DistributedRunGroup> groups = new ArrayList<>();
        groups.add(new DistributedRunGroup("run-unsealed", 0, DistributedRunGroupStatus.COMPLETED,
                "runner-1", 1L, 2L, 1000L, 900L, 900L, 5, 0, 5, 0L));
        groups.add(new DistributedRunGroup("run-unsealed", 1, DistributedRunGroupStatus.COMPLETED,
                "runner-2", 1L, 2L, 1000L, 950L, 950L, 4, 0, 4, 0L));

        // when
        List<String> result = DistributedRunPlanner.incompleteGroupsToWarnAbout(unsealedRun, groups,
                Collections.<Integer, List<String>>emptyMap(), Collections.<Integer, Integer>emptyMap());

        // then - warned about (non-null), but with nothing incomplete to name
        assertTrue(result != null && result.isEmpty(),
                "an unsealed run with every group completed should return an empty, non-null list");
    }

    /**
     * Verifies the pre-existing case is unaffected by the run-status check: a previous run with at
     * least one group that never reached {@code COMPLETED} still returns a populated list naming
     * it, regardless of the run's own status.
     */
    @Test
    void incompleteGroupsToWarnAbout_openRunWithIncompleteGroup_returnsPopulatedList() {
        // given - one COMPLETED group, one still PENDING
        DistributedRun openRun = new DistributedRun("run-incomplete", "main", "commit-1",
                DistributedRunStatus.OPEN, 2, 2, null, 2000L, 1L, null, null, SelectionMode.SELECTIVE, null, true);
        List<DistributedRunGroup> groups = new ArrayList<>();
        groups.add(new DistributedRunGroup("run-incomplete", 0, DistributedRunGroupStatus.COMPLETED,
                "runner-1", 1L, 2L, 1000L, 900L, 900L, 5, 0, 5, 0L));
        groups.add(DistributedRunGroup.pending("run-incomplete", 1, 1000L));

        // when
        List<String> result = DistributedRunPlanner.incompleteGroupsToWarnAbout(openRun, groups,
                Collections.<Integer, List<String>>emptyMap(), Collections.<Integer, Integer>emptyMap());

        // then
        assertEquals(1, result.size());
        assertTrue(result.get(0).contains("group 1"), "should name the incomplete group: " + result);
        assertTrue(result.get(0).contains("PENDING"), "should name its status: " + result);
    }

    /**
     * A CLAIMED group of a non-full run is described with its observed-of-assigned count and the
     * suites it never observed, so the plan step's WARN - the last trace of the run before its rows
     * are deleted - says what held the run up.
     */
    @Test
    void incompleteGroupsToWarnAbout_claimedGroupOfANonFullRun_namesItsUnobservedSuites() {
        // given - an open selective run whose group 0 observed 1 of 3 suites
        DistributedRun openRun = new DistributedRun("run-claimed", "main", "commit-1",
                DistributedRunStatus.OPEN, 1, 1, null, 1000L, 1L, null, null, SelectionMode.SELECTIVE, null, true);
        List<DistributedRunGroup> groups = Collections.singletonList(new DistributedRunGroup("run-claimed", 0,
                DistributedRunGroupStatus.CLAIMED, "runner-1", 1L, null, 1000L, 900L, 900L, 1, 0, 1, 0L));
        Map<Integer, List<String>> unobserved = Collections.singletonMap(0,
                Arrays.asList("com.example.BarTest", "com.example.FooTest"));
        Map<Integer, Integer> assigned = Collections.singletonMap(0, 3);

        // when
        List<String> result = DistributedRunPlanner.incompleteGroupsToWarnAbout(openRun, groups,
                unobserved, assigned);

        // then
        assertEquals(Collections.singletonList("group 0 (CLAIMED, observed 1 of 3, not observed: "
                + "[com.example.BarTest, com.example.FooTest])"), result);
    }

    /**
     * A PENDING group ran nothing, so it is still described by its status alone - listing every
     * assigned suite would be noise, not information.
     */
    @Test
    void incompleteGroupsToWarnAbout_pendingGroup_staysUnnamed() {
        // given - an open selective run with one PENDING group; the caller reads nothing for it
        DistributedRun openRun = new DistributedRun("run-pending", "main", "commit-1",
                DistributedRunStatus.OPEN, 2, 2, null, 2000L, 1L, null, null, SelectionMode.SELECTIVE, null, true);
        List<DistributedRunGroup> groups = new ArrayList<>();
        groups.add(new DistributedRunGroup("run-pending", 0, DistributedRunGroupStatus.COMPLETED,
                "runner-1", 1L, 2L, 1000L, 900L, 900L, 5, 0, 5, 0L));
        groups.add(DistributedRunGroup.pending("run-pending", 1, 1000L));

        // when
        List<String> result = DistributedRunPlanner.incompleteGroupsToWarnAbout(openRun, groups,
                Collections.<Integer, List<String>>emptyMap(), Collections.<Integer, Integer>emptyMap());

        // then
        assertEquals(Collections.singletonList("group 1 (PENDING)"), result);
    }

    /**
     * A full run's CLAIMED group is described by its status alone: its assignment is a disk-scan
     * superset that is never fully observed, so naming the unobserved suites would mislead.
     */
    @Test
    void incompleteGroupsToWarnAbout_claimedGroupOfAFullRun_staysUnnamed() {
        // given - an open seed run; the caller reads nothing for a full run
        DistributedRun seedRun = new DistributedRun("run-seed", "main", "commit-1",
                DistributedRunStatus.OPEN, 1, 1, null, 1000L, 1L, null, null, SelectionMode.SEED, null, true);
        List<DistributedRunGroup> groups = Collections.singletonList(new DistributedRunGroup("run-seed", 0,
                DistributedRunGroupStatus.CLAIMED, "runner-1", 1L, null, 1000L, 900L, 900L, 1, 0, 1, 0L));

        // when
        List<String> result = DistributedRunPlanner.incompleteGroupsToWarnAbout(seedRun, groups,
                Collections.<Integer, List<String>>emptyMap(), Collections.<Integer, Integer>emptyMap());

        // then
        assertEquals(Collections.singletonList("group 0 (CLAIMED)"), result);
    }

    /**
     * A group missing many suites names the first 20 and counts the rest, so the WARN stays
     * readable.
     */
    @Test
    void incompleteGroupsToWarnAbout_moreThanTwentyUnobserved_namesTwentyAndCountsTheRest() {
        // given - 25 unobserved suites, zero-padded so name order is numeric
        DistributedRun openRun = new DistributedRun("run-many", "main", "commit-1",
                DistributedRunStatus.OPEN, 1, 1, null, 1000L, 1L, null, null, SelectionMode.SELECTIVE, null, true);
        List<DistributedRunGroup> groups = Collections.singletonList(new DistributedRunGroup("run-many", 0,
                DistributedRunGroupStatus.CLAIMED, "runner-1", 1L, null, 1000L, 900L, 900L, 0, 0, 0, 0L));
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            names.add(String.format("com.example.Suite%02dTest", i));
        }

        // when
        List<String> result = DistributedRunPlanner.incompleteGroupsToWarnAbout(openRun, groups,
                Collections.singletonMap(0, names), Collections.singletonMap(0, 25));

        // then
        String description = result.get(0);
        assertTrue(description.startsWith("group 0 (CLAIMED, observed 0 of 25, not observed: [com.example.Suite00Test"),
                description);
        assertTrue(description.contains("com.example.Suite19Test"), description);
        assertFalse(description.contains("com.example.Suite20Test"), description);
        assertTrue(description.endsWith(" and 5 more)"), description);
    }

}
