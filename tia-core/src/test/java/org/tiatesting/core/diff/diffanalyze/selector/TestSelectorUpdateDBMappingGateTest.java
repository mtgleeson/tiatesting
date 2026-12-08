package org.tiatesting.core.diff.diffanalyze.selector;

import org.tiatesting.core.model.SelectionMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.diff.ChangeType;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.library.LibraryImpactAnalysisConfig;
import org.tiatesting.core.library.LibraryMetadataReader;
import org.tiatesting.core.library.ResolvedSourceProjectLibrary;
import org.tiatesting.core.model.ClassImpactTracker;
import org.tiatesting.core.library.LibraryImpactDrainResult;
import org.tiatesting.core.model.DistributedRun;
import org.tiatesting.core.model.DistributedRunGroup;
import org.tiatesting.core.model.DistributedRunPlan;
import org.tiatesting.core.model.LibraryBuildMetadata;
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
import org.tiatesting.core.testrunner.TestSuiteRunnabilityClassifier;
import org.tiatesting.core.vcs.FileContentPair;
import org.tiatesting.core.vcs.MappingDrift;
import org.tiatesting.core.vcs.VCSReader;

import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link TestSelector#selectTestsToIgnore} only writes to the mapping DB when
 * {@code updateDBMapping=true}. Non-primary builds (a developer's local workspace, a CI job not
 * designated as the primary mapping owner) must run test selection without mutating the shared
 * {@code tia_library} or {@code tia_pending_library_impacted_method} tables.
 *
 * <p>Two gates are covered:
 * <ul>
 *     <li><b>Reconcile gate</b> - {@code TrackedLibraryReconciler} must not insert/update/delete
 *         {@code tia_library} rows when the run isn't the mapping owner.</li>
 *     <li><b>No app-side stamping</b> - the app run must never persist pending stamp rows;
 *         stamping is owned by the library's publish task under publish-time stamping.</li>
 * </ul>
 */
class TestSelectorUpdateDBMappingGateTest {

    private JdbcDataStore dataStore;
    private File tempDir;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-gate-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new JdbcDataStore(new H2Dialect(), new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())), BranchSchema.schemaName("test", null), true);
        dataStore.getTiaData();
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
     * Non-primary build with a never-seen library declared in {@code tiaSourceLibs}: the reconciler
     * would normally insert a new {@code tia_library} row. Must not happen when updateDBMapping=false.
     */
    @Test
    void reconcileSkippedWhenUpdateDBMappingFalse() {
        LibraryImpactAnalysisConfig libraryConfig = libraryConfigFor("com.example:lib", "/projects/lib");

        TestSelector testSelector = new TestSelector(dataStore, new File("."));
        testSelector.selectTestsToIgnore(emptyDiffsVcsReader(), Collections.emptyList(),
                Collections.emptyList(),
                TestSuiteRunnabilityClassifier.disabled(),
                false, libraryConfig, null, false, SelectionMode.SELECTIVE);

        assertTrue(dataStore.readTrackedLibraries().isEmpty(),
                "Non-primary build must not insert tia_library rows.");
    }

    /**
     * A mapping run refused for a head behind the stored commit must write nothing - the check
     * runs before the library reconcile.
     */
    @Test
    void refusedHeadBehindRunDoesNotReconcileLibraries() {
        // given
        seedStoredCommit("1010");
        LibraryImpactAnalysisConfig libraryConfig = libraryConfigFor("com.example:lib", "/projects/lib");
        TestSelector testSelector = new TestSelector(dataStore, new File("."));

        // when
        assertThrows(IllegalStateException.class, () -> testSelector.selectTestsToIgnore(
                new StubVCSReader(Collections.emptySet(), true), Collections.emptyList(),
                Collections.emptyList(), TestSuiteRunnabilityClassifier.disabled(),
                false, libraryConfig, null, true, SelectionMode.SELECTIVE));

        // then
        assertTrue(dataStore.readTrackedLibraries().isEmpty(),
                "A refused mapping run must not insert tia_library rows.");
    }

    /**
     * Positive control: primary build with the same setup must reconcile and insert the row.
     */
    @Test
    void reconcileRunsWhenUpdateDBMappingTrue() {
        LibraryImpactAnalysisConfig libraryConfig = libraryConfigFor("com.example:lib", "/projects/lib");

        TestSelector testSelector = new TestSelector(dataStore, new File("."));
        testSelector.selectTestsToIgnore(emptyDiffsVcsReader(), Collections.emptyList(),
                Collections.emptyList(),
                TestSuiteRunnabilityClassifier.disabled(),
                false, libraryConfig, null, true, SelectionMode.SELECTIVE);

        assertTrue(dataStore.readTrackedLibraries().containsKey("com.example:lib"),
                "Primary build must insert the declared library on reconcile.");
    }

    /**
     * Non-primary build with a removed library (declared in DB but not in current config): the
     * reconciler would normally delete the row. Must not happen when updateDBMapping=false.
     */
    @Test
    void reconcileSkipsRemovalWhenUpdateDBMappingFalse() {
        TrackedLibrary preExisting = new TrackedLibrary("com.example:gone", "/projects/gone", null);
        dataStore.persistTrackedLibrary(preExisting);

        LibraryImpactAnalysisConfig libraryConfig = libraryConfigFor("com.example:lib", "/projects/lib");

        TestSelector testSelector = new TestSelector(dataStore, new File("."));
        testSelector.selectTestsToIgnore(emptyDiffsVcsReader(), Collections.emptyList(),
                Collections.emptyList(),
                TestSuiteRunnabilityClassifier.disabled(),
                false, libraryConfig, null, false, SelectionMode.SELECTIVE);

        assertTrue(dataStore.readTrackedLibraries().containsKey("com.example:gone"),
                "Non-primary build must not delete tia_library rows even when config drops a library.");
    }

    /**
     * A library diff on the app run must never produce a stamp - stamping is owned by the
     * library's publish task under publish-time stamping. Verified for a non-primary run via a
     * {@link CountingDataStore}; the primary-run counterpart lives in
     * {@code TestSelectorLibraryPreviewTest}.
     */
    @Test
    void stampPersistSkippedWhenUpdateDBMappingFalse() {
        TrackedLibrary tracked = new TrackedLibrary("com.example:lib", "/projects/lib",
                "/projects/lib/src/main/java");
        dataStore.persistTrackedLibrary(tracked);
        seedStoredCommit("abc123");

        CountingDataStore counting = new CountingDataStore(dataStore);
        LibraryImpactAnalysisConfig libraryConfig = libraryConfigFor("com.example:lib", "/projects/lib");

        TestSelector testSelector = new TestSelector(counting, new File("."));
        testSelector.selectTestsToIgnore(libraryDiffVcsReader(), Collections.emptyList(),
                Collections.emptyList(),
                TestSuiteRunnabilityClassifier.disabled(),
                false, libraryConfig, null, false, SelectionMode.SELECTIVE);

        assertEquals(0, counting.persistPendingCalls.get(),
                "Non-primary build must not call persistPendingLibraryImpactedMethods.");
        assertEquals(0, counting.persistTrackedLibraryCalls.get(),
                "Non-primary build must not call persistTrackedLibrary (no reconcile).");
        assertEquals(0, counting.deleteTrackedLibraryCalls.get(),
                "Non-primary build must not call deleteTrackedLibrary.");
    }

    /**
     * Preview path (Maven {@code tia-select-tests} mojo / Gradle {@code tia-select-tests} task):
     * {@code selectTestsToIgnore} is called with a real {@link LibraryImpactAnalysisConfig} and
     * {@code updateDBMapping=false}. A pending stamp contained in the build the app resolves
     * (identified via the publish ledger) must be drained into {@code testsToRun}, but the drain
     * must not mutate the DB - post-test cleanup is the primary build's job.
     */
    @Test
    void previewDrainsPendingBatchIntoTestsToRunWithoutDbWrites() {
        TrackedLibrary tracked = new TrackedLibrary("com.example:lib", "/projects/lib",
                "/projects/lib/src/main/java");
        dataStore.persistTrackedLibrary(tracked);
        seedStoredCommitWithTestMapping("abc123", 42, "com.example.LibTest");
        // Publish-time stamp: ledger row at version 1.0.0 with method 42 stamped. The stub
        // metadata reader resolves the library at 1.0.0 with no jar, so the drain identifies the
        // build via the release-version fallback.
        dataStore.persistLibraryPublish(new LibraryPublish("com.example:lib", "1.0.0", null,
                "lib-commit", 1000L), new HashSet<>(Collections.singletonList(42)),
                Collections.<PendingLibraryForcedSelection>emptyList());

        CountingDataStore counting = new CountingDataStore(dataStore);
        LibraryImpactAnalysisConfig libraryConfig = libraryConfigFor("com.example:lib", "/projects/lib");

        TestSelector testSelector = new TestSelector(counting, new File("."));
        TestSelectorResult result = testSelector.selectTestsToIgnore(emptyDiffsVcsReader(),
                Collections.emptyList(), Collections.emptyList(),
                TestSuiteRunnabilityClassifier.disabled(),
                false, libraryConfig, null, false, SelectionMode.SELECTIVE);

        assertTrue(result.getTestsToRun().contains("com.example.LibTest"),
                "Preview must surface tests resolved from drained pending batches.");

        assertEquals(0, counting.persistPendingCalls.get(),
                "Preview must not write pending rows.");
        assertEquals(0, counting.persistTrackedLibraryCalls.get(),
                "Preview must not advance tracked-library state.");
        assertEquals(0, counting.deleteTrackedLibraryCalls.get(),
                "Preview must not delete tracked-library rows.");
        assertEquals(0, counting.deletePendingCalls.get(),
                "Preview must not delete drained pending rows - that's the primary build's job.");

        assertEquals(1, dataStore.readPendingLibraryImpactedMethods("com.example:lib").size(),
                "Pending row must remain in DB after preview.");
        assertNull(dataStore.readTrackedLibraries().get("com.example:lib").getLastAppliedSeq(),
                "Tracked library applied seq must remain unchanged after preview.");
    }

    private LibraryImpactAnalysisConfig libraryConfigFor(String coordinate, String projectDir) {
        Map<String, String> projectDirs = new HashMap<>();
        projectDirs.put(coordinate, projectDir);
        return new LibraryImpactAnalysisConfig(
                Collections.singletonList(coordinate),
                projectDirs,
                "/projects/source",
                new StubMetadataReader());
    }

    private void seedStoredCommit(String commit) {
        TiaData tiaData = dataStore.getTiaData();
        tiaData.setCommitValue(commit);
        tiaData.setLastUpdated(Instant.now());
        Map<String, TestSuiteTracker> testSuites = new HashMap<>();
        Map<Integer, MethodImpactTracker> methods = new HashMap<>();
        tiaData.setTestSuitesTracked(testSuites);
        tiaData.setMethodsTracked(methods);
        dataStore.persistCoreData(tiaData);
        dataStore.persistTestSuites(testSuites);
        dataStore.persistSourceMethods(methods);
    }

    /**
     * Seed the DB with a tracked suite with non-empty coverage, so the persisted mapping can be
     * drained into via a pending library stamp. Seeding the edges flags the suite unsealed (as a
     * side effect of {@link JdbcDataStore#persistTestSuites} writing its coverage), which is then
     * cleared immediately so this fixture models an already-sealed mapping - this class tests the
     * update-DB-mapping gate and the library preview drain, not unsealed-suite force-selection.
     * Left flagged, {@code com.example.LibTest} would be force-selected regardless of the drain,
     * making {@link #previewDrainsPendingBatchIntoTestsToRunWithoutDbWrites()}'s central assertion
     * pass even with the drain removed.
     *
     * @param commit the commit value to store as the tracked mapping's commit
     * @param methodId the impacted method id to attach to the suite, so it has non-empty coverage
     * @param testSuiteName the test suite name to register as tracked with that coverage
     */
    private void seedStoredCommitWithTestMapping(String commit, int methodId, String testSuiteName) {
        TiaData tiaData = dataStore.getTiaData();
        tiaData.setCommitValue(commit);
        tiaData.setLastUpdated(Instant.now());

        Map<Integer, MethodImpactTracker> methods = new HashMap<>();
        methods.put(methodId, new MethodImpactTracker("com.example.Method" + methodId, 1, 10));

        Map<String, TestSuiteTracker> testSuites = new HashMap<>();
        TestSuiteTracker tracker = new TestSuiteTracker(testSuiteName);
        tracker.setClassesImpacted(Collections.singletonList(
                new ClassImpactTracker("com/example/Lib.java",
                        new HashSet<>(Collections.singletonList(methodId)))));
        testSuites.put(testSuiteName, tracker);

        tiaData.setTestSuitesTracked(testSuites);
        tiaData.setMethodsTracked(methods);
        dataStore.persistCoreData(tiaData);
        dataStore.persistTestSuites(testSuites);
        dataStore.persistSourceMethods(methods);
        dataStore.clearUnsealedTestSuites();
    }

    private VCSReader emptyDiffsVcsReader() {
        return new StubVCSReader(Collections.emptySet());
    }

    private VCSReader libraryDiffVcsReader() {
        SourceFileDiffContext diff = new SourceFileDiffContext(
                "/projects/lib/src/main/java/com/example/Lib.java",
                "/projects/lib/src/main/java/com/example/Lib.java",
                ChangeType.MODIFY);
        Set<SourceFileDiffContext> diffs = new HashSet<>();
        diffs.add(diff);
        return new StubVCSReader(diffs);
    }

    private static class StubVCSReader implements VCSReader {
        private final Set<SourceFileDiffContext> diffs;
        private final boolean headBehind;

        StubVCSReader(Set<SourceFileDiffContext> diffs) {
            this(diffs, false);
        }

        /**
         * @param diffs the diff set {@link #getDiffFiles} returns
         * @param headBehind what {@link #isHeadBehind} answers
         */
        StubVCSReader(Set<SourceFileDiffContext> diffs, boolean headBehind) {
            this.diffs = diffs;
            this.headBehind = headBehind;
        }

        @Override
        public String getBranchName() {
            return "test";
        }

        @Override
        public String getHeadCommit() {
            return "head";
        }

        @Override
        public boolean isHeadBehind(String commit) {
            return headBehind;
        }

        @Override
        public Set<SourceFileDiffContext> getDiffFiles(String baseChangeNum, List<String> sourceFilesDirs,
                                                       List<String> testFilesDirs, boolean checkLocalChanges) {
            return diffs;
        }

        @Override
        public void loadContentForDiffs(java.util.Collection<SourceFileDiffContext> diffsToLoad, String baseChangeNum,
                                        boolean checkLocalChanges) {
            // no-op: this stub's diffs carry whatever content the test needs already
        }

        @Override
        public Set<String> getChangedFilePaths(String baseChangeNum, boolean checkLocalChanges) {
            return new HashSet<>();
        }

        /**
         * Content-by-path loading is not exercised by these tests.
         *
         * @param paths unused.
         * @param baseChangeNum unused.
         * @param checkLocalChanges unused.
         * @return never returns.
         */
        @Override
        public Map<String, FileContentPair> loadFileContents(final Set<String> paths, final String baseChangeNum,
                                                             final boolean checkLocalChanges) {
            throw new UnsupportedOperationException("loadFileContents is not used by this test");
        }

        /**
         * No locally changed file differs from its mapped version.
         *
         * @param baseChangeNum ignored
         * @param localDiffs ignored
         * @return {@link MappingDrift#none()}
         */
        @Override
        public MappingDrift findMappingDrift(String baseChangeNum,
                Collection<SourceFileDiffContext> localDiffs) {
            return MappingDrift.none();
        }

        @Override
        public void close() {
        }
    }

    /**
     * Stub reader: returns "1.0.0" as both declared and resolved version, no JAR path. Sufficient
     * for reconcile (insert path reads declared version under BUMP_AFTER_RELEASE only - no-op there)
     * and for the stamp recorder's declared-version read.
     */
    private static class StubMetadataReader implements LibraryMetadataReader {
        @Override
        public List<LibraryBuildMetadata> readLibraryBuildMetadata(String libraryProjectDir, List<String> coordinates) {
            List<LibraryBuildMetadata> result = new ArrayList<>();
            for (String coord : coordinates) {
                result.add(new LibraryBuildMetadata(coord, "1.0.0"));
            }
            return result;
        }

        @Override
        public List<ResolvedSourceProjectLibrary> resolveLibrariesInSourceProject(String sourceProjectDir,
                                                                                  List<String> coordinates) {
            List<ResolvedSourceProjectLibrary> result = new ArrayList<>();
            for (String coord : coordinates) {
                result.add(new ResolvedSourceProjectLibrary(coord, "1.0.0", null));
            }
            return result;
        }

        @Override
        public List<String> readSourceDirectories(String libraryProjectDir) {
            return Collections.emptyList();
        }
    }

    /**
     * Delegating {@link DataStore} that counts mutating calls relevant to the gate. All other
     * calls pass straight through to the wrapped store so {@link TestSelector} sees realistic data.
     */
    private static class CountingDataStore implements DataStore {
        private final DataStore delegate;
        final AtomicInteger persistTrackedLibraryCalls = new AtomicInteger();
        final AtomicInteger deleteTrackedLibraryCalls = new AtomicInteger();
        final AtomicInteger persistPendingCalls = new AtomicInteger();
        final AtomicInteger deletePendingCalls = new AtomicInteger();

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
        @Override public void persistTestSuites(Map<String, TestSuiteTracker> testSuites) { delegate.persistTestSuites(testSuites); }
        @Override public void deleteTestSuites(Set<String> testSuites) { delegate.deleteTestSuites(testSuites); }
        @Override public Map<String, TrackedLibrary> readTrackedLibraries() { return delegate.readTrackedLibraries(); }
        @Override public List<LibraryPublish> readLibraryPublishes(String groupArtifact) { return delegate.readLibraryPublishes(groupArtifact); }
        @Override public List<LibraryPublish> readAllLibraryPublishes() { return delegate.readAllLibraryPublishes(); }
        @Override public Map<Integer, MethodImpactTracker> getMethodsTrackedForIds(Set<Integer> methodIds) { return delegate.getMethodsTrackedForIds(methodIds); }
        @Override public long persistLibraryPublish(LibraryPublish publish, Set<Integer> impactedMethodIds, List<PendingLibraryForcedSelection> forcedSelections) { return delegate.persistLibraryPublish(publish, impactedMethodIds, forcedSelections); }
        @Override public LibraryPublish lookupLibraryPublish(String groupArtifact, String jarHash, String version, String preferredLine) { return delegate.lookupLibraryPublish(groupArtifact, jarHash, version, preferredLine); }
        @Override public List<PendingLibraryImpactedMethod> readPendingLibraryImpactedMethods(String groupArtifact) { return delegate.readPendingLibraryImpactedMethods(groupArtifact); }
        @Override public List<PendingLibraryImpactedMethod> readAllPendingLibraryImpactedMethods() { return delegate.readAllPendingLibraryImpactedMethods(); }
        @Override
        public void deletePendingLibraryImpactedMethods(String groupArtifact, long publishSeq) {
            deletePendingCalls.incrementAndGet();
            delegate.deletePendingLibraryImpactedMethods(groupArtifact, publishSeq);
        }

        @Override
        public void persistTrackedLibrary(TrackedLibrary trackedLibrary) {
            persistTrackedLibraryCalls.incrementAndGet();
            delegate.persistTrackedLibrary(trackedLibrary);
        }

        @Override
        public void deleteTrackedLibrary(String groupArtifact) {
            deleteTrackedLibraryCalls.incrementAndGet();
            delegate.deleteTrackedLibrary(groupArtifact);
        }

        @Override
        public void persistPendingLibraryImpactedMethods(PendingLibraryImpactedMethod pending) {
            persistPendingCalls.incrementAndGet();
            delegate.persistPendingLibraryImpactedMethods(pending);
        }

        @Override
        public List<PendingLibraryForcedSelection> readAllPendingLibraryForcedSelections() {
            return delegate.readAllPendingLibraryForcedSelections();
        }

        @Override
        public List<PendingLibraryForcedSelection> readPendingLibraryForcedSelections(String groupArtifact) {
            return delegate.readPendingLibraryForcedSelections(groupArtifact);
        }

        @Override
        public void deletePendingLibraryForcedSelections(String groupArtifact, long publishSeq) {
            delegate.deletePendingLibraryForcedSelections(groupArtifact, publishSeq);
        }

        @Override
        public void persistTestRunHistoryEntry(TestRunHistoryEntry entry) {
            delegate.persistTestRunHistoryEntry(entry);
        }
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
        @Override
        public void markTestRunCoverageFailed(String runId, long runStartMs, String failure) {
            delegate.markTestRunCoverageFailed(runId, runStartMs, failure);
        }
        @Override
        public String readTestRunCoverageFailure(String runId) {
            return delegate.readTestRunCoverageFailure(runId);
        }

        @Override
        public void persistTestRunTriggers(String historyId, List<TestRunTrigger> triggers) {
            delegate.persistTestRunTriggers(historyId, triggers);
        }

        @Override
        public List<TestRunTrigger> readTestRunTriggers(String historyId) {
            return delegate.readTestRunTriggers(historyId);
        }

        @Override
        public Map<String, List<TestRunTrigger>> readTestRunTriggersByHistoryId(Collection<String> historyIds) {
            return delegate.readTestRunTriggersByHistoryId(historyIds);
        }

        @Override
        public List<TestRunHistoryEntry> readTestRunHistory() {
            return delegate.readTestRunHistory();
        }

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
