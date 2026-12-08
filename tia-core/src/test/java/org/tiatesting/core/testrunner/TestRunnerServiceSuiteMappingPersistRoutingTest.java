package org.tiatesting.core.testrunner;

import java.util.Collections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.library.LibraryImpactDrainResult;
import org.tiatesting.core.model.ClassImpactTracker;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunPlan;
import org.tiatesting.core.model.LibraryPublish;
import org.tiatesting.core.model.MethodImpactTracker;
import org.tiatesting.core.model.PendingLibraryForcedSelection;
import org.tiatesting.core.model.PendingLibraryImpactedMethod;
import org.tiatesting.core.model.TestRunContribution;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TestRunTrigger;
import org.tiatesting.core.model.TestStats;
import org.tiatesting.core.model.TestSuiteTracker;
import org.tiatesting.core.model.TiaData;
import org.tiatesting.core.model.TrackedLibrary;
import org.tiatesting.core.persistence.DataStore;
import org.tiatesting.core.persistence.SealedRunData;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;

import java.io.File;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that {@link TestRunnerService#persistTestRunData} routes test-suite persistence on
 * {@code updateDBMapping} alone:
 *
 * <ul>
 *   <li><b>Non-mapping runs</b> (history-only / SE-developer runs):
 *       {@link DataStore#persistTestSuites(Map)} is not invoked. The test-suite mapping table is
 *       left completely untouched.</li>
 *   <li><b>Primary build</b> ({@code updateDBMapping=true}): {@code persistTestSuites} is
 *       invoked - the full path including the class/method-edge writes and the per-suite stats.</li>
 * </ul>
 *
 * <p>This prevents needless delete-then-reinsert churn on the mapping rows during non-mapping runs.
 */
class TestRunnerServiceSuiteMappingPersistRoutingTest {

    private JdbcDataStore underlying;
    private CountingDataStore spy;
    private TestRunnerService service;
    private File tempDir;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-runner-routing-", "");
        tempDir.delete();
        tempDir.mkdirs();
        underlying = new JdbcDataStore(new H2Dialect(), new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())), BranchSchema.schemaName("test", null), true);
        underlying.getTiaData();

        TiaData tiaData = underlying.getTiaData();
        tiaData.setCommitValue("prior");
        tiaData.setLastUpdated(Instant.now());
        underlying.persistCoreData(tiaData);

        spy = new CountingDataStore(underlying);
        service = new TestRunnerService(spy);
    }

    @AfterEach
    void tearDown() {
        if (tempDir != null && tempDir.exists()) {
            for (File f : tempDir.listFiles()) {
                f.delete();
            }
            tempDir.delete();
        }
    }

    /**
     * A run that does not own the mapping must not touch the test-suite mapping table at all.
     */
    @Test
    void nonMappingRun_doesNotPersistTestSuites() {
        // given - a run with updateDBMapping false, history on
        TestRunResult result = makeResultWithSuites("com.example.ATest", "com.example.BTest");

        // when
        service.persistTestRunData(false, true, "new-commit", "main",
                System.currentTimeMillis(), result, null);

        // then
        assertEquals(0, spy.persistTestSuitesCallCount,
                "a non-mapping run must not call persistTestSuites");
    }

    /**
     * Primary-build runs (updateDBMapping=true) must invoke the persist path so the
     * suite-to-source-class / method-edge tables get rewritten with this run's mapping.
     */
    @Test
    void primaryBuildRun_persistsTestSuites() {
        // given
        TestRunResult result = makeResultWithSuites("com.example.ATest", "com.example.BTest");

        // when
        service.persistTestRunData(true, false, "new-commit", "main",
                System.currentTimeMillis(), result, null);

        // then
        assertEquals(1, spy.persistTestSuitesCallCount,
                "primary-build run must call persistTestSuites exactly once");
    }

    /**
     * Build a minimal {@link TestRunResult} carrying the named suites, no failures, no drain.
     *
     * @param suiteNames the suite names to add as trackers
     * @return a TestRunResult ready to feed into persistTestRunData
     */
    private TestRunResult makeResultWithSuites(String... suiteNames) {
        Map<String, TestSuiteTracker> trackers = new HashMap<>();
        for (String name : suiteNames) {
            trackers.put(name, new TestSuiteTracker(name));
        }
        return new TestRunResult(
                trackers, new HashSet<>(), new HashSet<>(), new HashSet<>(),
                new HashSet<>(), new HashMap<>(), new TestStats(), null, 0, TestRunResultFixture.syntheticPlanOutcome(suiteNames.length, 0),
                TestRunSelectionDetails.empty(), new TestJvmContribution(), TestRunResultFixture.runIdentity());
    }

    /**
     * Delegating {@link DataStore} that counts invocations of the suite-persist method.
     * All other methods pass through to the underlying H2 store.
     */
    private static class CountingDataStore implements DataStore {
        private final DataStore delegate;
        int persistTestSuitesCallCount = 0;

        CountingDataStore(DataStore delegate) {
            this.delegate = delegate;
        }

        @Override public TiaData getTiaData() { return delegate.getTiaData(); }
        @Override public TiaData getTiaCore() { return delegate.getTiaCore(); }
        @Override public Map<String, TestSuiteTracker> getTestSuitesTracked() { return delegate.getTestSuitesTracked(); }
        @Override public Map<String, List<ClassImpactTracker>> readTestSuiteCoverage(Set<String> suiteNames) { return delegate.readTestSuiteCoverage(suiteNames); }
        @Override public Map<Integer, MethodImpactTracker> getMethodsTracked() { return delegate.getMethodsTracked(); }
        @Override public Set<Integer> getUniqueMethodIdsTracked() { return delegate.getUniqueMethodIdsTracked(); }
        @Override public boolean hasUnreferencedSourceMethods() { return delegate.hasUnreferencedSourceMethods(); }
        @Override public Map<String, Map<Integer, MethodImpactTracker>> getMethodsTrackedForFiles(Set<String> sourceFilenames) { return delegate.getMethodsTrackedForFiles(sourceFilenames); }
        @Override public Map<Integer, Set<String>> getTestSuitesForMethods(Set<Integer> methodIds) { return delegate.getTestSuitesForMethods(methodIds); }
        @Override public int getNumTestSuites() { return delegate.getNumTestSuites(); }
        @Override public int getNumSourceMethods() { return delegate.getNumSourceMethods(); }
        @Override public Set<String> getTestSuitesFailed() { return delegate.getTestSuitesFailed(); }
        @Override public void persistCoreData(TiaData tiaData) { delegate.persistCoreData(tiaData); }
        @Override public void persistTestSuitesFailed(Set<String> suitesToClear, Set<String> suitesFailed) { delegate.persistTestSuitesFailed(suitesToClear, suitesFailed); }
        @Override public void clearUnsealedTestSuites() { delegate.clearUnsealedTestSuites(); }
        @Override public void persistSourceMethods(Map<Integer, MethodImpactTracker> methodsTracked) { delegate.persistSourceMethods(methodsTracked); }
        @Override public void persistSealedRunData(SealedRunData sealedRunData) { delegate.persistSealedRunData(sealedRunData); }

        @Override
        public void persistTestSuites(Map<String, TestSuiteTracker> testSuites) {
            persistTestSuitesCallCount++;
            delegate.persistTestSuites(testSuites);
        }

        @Override public void deleteTestSuites(Set<String> testSuites) { delegate.deleteTestSuites(testSuites); }
        @Override public Map<String, TrackedLibrary> readTrackedLibraries() { return delegate.readTrackedLibraries(); }
        @Override public void persistTrackedLibrary(TrackedLibrary trackedLibrary) { delegate.persistTrackedLibrary(trackedLibrary); }
        @Override public void deleteTrackedLibrary(String groupArtifact) { delegate.deleteTrackedLibrary(groupArtifact); }
        @Override public List<LibraryPublish> readLibraryPublishes(String groupArtifact) { return delegate.readLibraryPublishes(groupArtifact); }
        @Override public List<LibraryPublish> readAllLibraryPublishes() { return delegate.readAllLibraryPublishes(); }
        @Override public Map<Integer, MethodImpactTracker> getMethodsTrackedForIds(Set<Integer> methodIds) { return delegate.getMethodsTrackedForIds(methodIds); }
        @Override public long persistLibraryPublish(LibraryPublish publish, Set<Integer> impactedMethodIds, List<PendingLibraryForcedSelection> forcedSelections) { return delegate.persistLibraryPublish(publish, impactedMethodIds, forcedSelections); }
        @Override public LibraryPublish lookupLibraryPublish(String groupArtifact, String jarHash, String version, String preferredLine) { return delegate.lookupLibraryPublish(groupArtifact, jarHash, version, preferredLine); }
        @Override public List<PendingLibraryImpactedMethod> readPendingLibraryImpactedMethods(String groupArtifact) { return delegate.readPendingLibraryImpactedMethods(groupArtifact); }
        @Override public List<PendingLibraryImpactedMethod> readAllPendingLibraryImpactedMethods() { return delegate.readAllPendingLibraryImpactedMethods(); }
        @Override public void persistPendingLibraryImpactedMethods(PendingLibraryImpactedMethod pending) { delegate.persistPendingLibraryImpactedMethods(pending); }
        @Override public void deletePendingLibraryImpactedMethods(String groupArtifact, long publishSeq) { delegate.deletePendingLibraryImpactedMethods(groupArtifact, publishSeq); }
        @Override public List<PendingLibraryForcedSelection> readAllPendingLibraryForcedSelections() { return delegate.readAllPendingLibraryForcedSelections(); }
        @Override public List<PendingLibraryForcedSelection> readPendingLibraryForcedSelections(String groupArtifact) { return delegate.readPendingLibraryForcedSelections(groupArtifact); }
        @Override public void deletePendingLibraryForcedSelections(String groupArtifact, long publishSeq) { delegate.deletePendingLibraryForcedSelections(groupArtifact, publishSeq); }
        @Override public void persistTestRunHistoryEntry(TestRunHistoryEntry entry) { delegate.persistTestRunHistoryEntry(entry); }
        /**
         * Delegate to the real store.
         *
         * @param runId the run
         * @param runStartMs the run start
         * @param contributions the contributions
         * @param historyEntries the history builder
         * @return the created history ids
         */
        @Override
        public Set<String> persistTestRunContribution(String runId, long runStartMs,
                List<TestRunContribution> contributions,
                java.util.function.Function<List<TestRunContribution>, List<TestRunHistoryEntry>> historyEntries) {
            return delegate.persistTestRunContribution(runId, runStartMs, contributions, historyEntries);
        }
        /**
         * Delegate to the real store.
         *
         * @param runId the run
         * @return the contributions
         */
        @Override
        public List<TestRunContribution> readTestRunContributions(String runId) {
            return delegate.readTestRunContributions(runId);
        }
        /**
         * Delegate to the real store.
         *
         * @param runId the run
         * @param groupNumber the asking JVM's group, or null
         * @param excludingJvmId the asking JVM
         * @return the failed suites
         */
        @Override
        public Set<String> readTestRunFailedSuites(String runId, Integer groupNumber, String excludingJvmId) {
            return delegate.readTestRunFailedSuites(runId, groupNumber, excludingJvmId);
        }
        @Override public void markTestRunCoverageFailed(String runId, long runStartMs, String failure) { delegate.markTestRunCoverageFailed(runId, runStartMs, failure); }
        @Override public String readTestRunCoverageFailure(String runId) { return delegate.readTestRunCoverageFailure(runId); }
        @Override public List<TestRunHistoryEntry> readTestRunHistory() { return delegate.readTestRunHistory(); }
        @Override public void persistTestRunTriggers(String historyId, List<TestRunTrigger> triggers) { delegate.persistTestRunTriggers(historyId, triggers); }
        @Override public List<TestRunTrigger> readTestRunTriggers(String historyId) { return delegate.readTestRunTriggers(historyId); }
        @Override public Map<String, List<TestRunTrigger>> readTestRunTriggersByHistoryId(Collection<String> historyIds) { return delegate.readTestRunTriggersByHistoryId(historyIds); }

        /**
         * Unsupported on this fake: this test suite never exercises distributed run plans, so a
         * silently-succeeding stub would let a future change start using distributed operations
         * from a non-distributed path without any test noticing.
         *
         * @param plan ignored
         * @throws UnsupportedOperationException always
         */
        @Override
        public void persistDistributedRunPlan(DistributedRunPlan plan) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public DistributedRun readDistributedRun(String runId) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Not used by this fake; distributed runs are not exercised here.
         *
         * @param runId ignored
         * @return always null
         */
        @Override
        public LibraryImpactDrainResult readDistributedRunDrainResult(String runId) { return null; }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public List<DistributedRunGroup> readDistributedRunGroups(String runId) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @param groupNumber ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public List<String> readDistributedRunGroupSuites(String runId, int groupNumber) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Not exercised by this test.
         *
         * @param runId ignored
         * @param groupNumber ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public List<String> readUnobservedGroupSuites(String runId, int groupNumber) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Not exercised by this test.
         *
         * @param runId ignored
         * @param groupNumber ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public List<String> readUnrunnableGroupSuites(String runId, int groupNumber) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public List<DistributedRun> readAllDistributedRuns() {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @param details ignored
         * @throws UnsupportedOperationException always
         */
        @Override
        public void persistDistributedRunSelectionDetails(String runId, TestRunSelectionDetails details) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public TestRunSelectionDetails readDistributedRunSelectionDetails(String runId) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @param runnerKey ignored
         * @param claimedAtMs ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public DistributedRunGroup claimNextPendingGroup(String runId, String runnerKey, long claimedAtMs) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @param groupNumber ignored
         * @param runnerKey ignored
         * @param suitesObserved ignored
         * @param contributions ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public boolean reportGroupProgress(String runId, int groupNumber, String runnerKey, Set<String> suitesObserved,
                                           final List<TestRunContribution> contributions) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @param groupNumber ignored
         * @param runnerKey ignored
         * @param completedAtMs ignored
         * @param unrunnableSuites ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public DistributedRunGroup completeGroup(String runId, int groupNumber, String runnerKey,
                                                 long completedAtMs, Set<String> unrunnableSuites) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @param runnerKey ignored
         * @param sealedAtMs ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public boolean electSealer(String runId, String runnerKey, long sealedAtMs) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @throws UnsupportedOperationException always
         */
        @Override
        public void markDistributedRunSealed(String runId) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @param methodsTracked ignored
         * @throws UnsupportedOperationException always
         */
        @Override
        public void persistStagedMethodTrackers(String runId, Map<Integer, MethodImpactTracker> methodsTracked,
                                                Set<Integer> coveredMethodIds) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @return never returns
         * @throws UnsupportedOperationException always
         */
        @Override
        public Map<Integer, MethodImpactTracker> readStagedMethodTrackers(String runId) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Not used by this test.
         *
         * @param runId ignored
         * @return never returns
         */
        @Override
        public Set<Integer> readStagedCoveredMethodIds(String runId) {
            throw new UnsupportedOperationException("not used by this test");
        }

        /**
         * Unsupported on this fake, for the same reason as {@link #persistDistributedRunPlan}.
         *
         * @param runId ignored
         * @throws UnsupportedOperationException always
         */
        @Override
        public void deleteStagedMethodTrackers(String runId) {
            throw new UnsupportedOperationException("not used by this test");
        }
    }
}
