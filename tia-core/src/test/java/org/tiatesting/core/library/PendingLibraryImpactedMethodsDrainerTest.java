package org.tiatesting.core.library;

import org.junit.jupiter.api.*;
import org.tiatesting.core.model.*;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.staticselection.StaticTestSelectionRuleMode;

import java.io.File;
import java.io.FileOutputStream;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Seq-drain coverage for {@link PendingLibraryImpactedMethodsDrainer} - the design's scenarios:
 * leapfrog (drain everything at or below the resolved build), release-version fallback lookup,
 * stale-resolve hold, unknown-build hold, downgrade guard, snapshot version strings never
 * identifying a build, and the no-pending fast path that skips library resolution entirely.
 * See the drain-rule section of the library publish-time stamping chapter in {@code WIKI.md}.
 */
class PendingLibraryImpactedMethodsDrainerTest {

    private static final String LIB = "com.example:lib";

    private JdbcDataStore dataStore;
    private File tempDir;
    private PendingLibraryImpactedMethodsDrainer drainer;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-drainer-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new JdbcDataStore(new H2Dialect(), new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())), BranchSchema.schemaName("test", null), true);
        dataStore.getTiaData();
        drainer = new PendingLibraryImpactedMethodsDrainer();
    }

    @AfterEach
    void tearDown() {
        dataStore.close();
        if (tempDir != null && tempDir.exists()) {
            for (File f : tempDir.listFiles()) {
                f.delete();
            }
            tempDir.delete();
        }
    }

    /**
     * Leapfrog: the app skips a snapshot build and resolves a later one. Looking the resolved
     * jar up by hash gives its seq, and every pending batch at or below it drains - including
     * the skipped build's batch, whose changes are physically inside the resolved jar.
     */
    @Test
    void drainsAllBatchesAtOrBelowResolvedBuildSeq() throws Exception {
        // given publishes at seq 1..3 (seq 2 and 3 stamped) and the app resolving seq 3's jar
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10, 20);
        publish("1.0-SNAPSHOT", "H1", Collections.emptySet());
        publish("1.0-SNAPSHOT", "H2", new HashSet<>(Arrays.asList(10)));
        File jar3 = jarFile("jar3-content");
        publish("1.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jar3), new HashSet<>(Arrays.asList(20)));

        // when the drain runs with the app resolving seq 3's jar
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0-SNAPSHOT", jar3.getAbsolutePath()), Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then both pending batches (seq 2 and 3) drain and both covering tests are selected
        assertEquals(2, outcome.getDrainResult().getDrainedBatchKeys().size());
        assertTrue(outcome.getTestsToAdd().contains("com.example.TestA"));
        assertTrue(outcome.getTestsToAdd().contains("com.example.TestB"));
        assertEquals(Long.valueOf(3L), outcome.getDrainResult().getAppliedSeqByLibrary().get(LIB));
    }

    /**
     * Release upgrade with the version fallback: the resolved release jar's hash is not in the
     * ledger (e.g. repackaged by the repository), but the exact release version identifies the
     * publish row, and everything at or below it drains.
     */
    @Test
    void drainsViaExactReleaseVersionWhenHashUnknown() throws Exception {
        // given a stamped snapshot publish (seq 1) and its release publish (seq 2, version 1.0.0)
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        publish("1.0.0-SNAPSHOT", "H1", new HashSet<>(Arrays.asList(10)));
        publish("1.0.0", "H2", Collections.emptySet());

        // when the app resolves release 1.0.0 with a jar hash the ledger has never seen
        File unknownJar = jarFile("repackaged-content");
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0.0", unknownJar.getAbsolutePath()), Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then the version fallback identifies seq 2 and the seq-1 stamp drains
        assertEquals(1, outcome.getDrainResult().getDrainedBatchKeys().size());
        assertEquals(1L, outcome.getDrainResult().getDrainedBatchKeys().get(0).getPublishSeq());
        assertTrue(outcome.getTestsToAdd().contains("com.example.TestA"));
        assertEquals(Long.valueOf(2L), outcome.getDrainResult().getAppliedSeqByLibrary().get(LIB));
    }

    /**
     * Stale resolve: the app resolves an older build (seq 2) while a newer stamped publish
     * (seq 3) is pending. The pending batch is above the resolved seq, so it is held - draining
     * it would test a change against a jar that does not contain it (a false green).
     */
    @Test
    void holdsBatchStampedAboveResolvedBuild() throws Exception {
        // given publishes at seq 1..3 with the seq-3 publish stamped, and the app resolving seq 2's jar
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        publish("1.0-SNAPSHOT", "H1", Collections.emptySet());
        File jar2 = jarFile("jar2-content");
        publish("1.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jar2), Collections.emptySet());
        publish("1.0-SNAPSHOT", "H3", new HashSet<>(Arrays.asList(10)));

        // when the drain runs against the older resolved jar
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0-SNAPSHOT", jar2.getAbsolutePath()), Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then nothing drains - the seq-3 stamp is held until a build >= seq 3 is resolved
        assertFalse(outcome.getDrainResult().hasDrainedBatches());
        assertTrue(outcome.getTestsToAdd().isEmpty());
    }

    /**
     * Unknown build: the resolved snapshot jar matches no ledger row (published before the
     * ledger existed, or its publish skipped stamping). All pending stamps are held with a
     * warning - holding cannot produce a false green; draining blindly could.
     */
    @Test
    void holdsAllBatchesWhenResolvedBuildUnknownToLedger() throws Exception {
        // given a stamped publish and the app resolving a jar the ledger has never seen
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        publish("1.0-SNAPSHOT", "H1", new HashSet<>(Arrays.asList(10)));

        File unknownJar = jarFile("never-published-content");
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0-SNAPSHOT", unknownJar.getAbsolutePath()), Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then everything is held
        assertFalse(outcome.getDrainResult().hasDrainedBatches());
        assertTrue(outcome.getTestsToAdd().isEmpty());
        assertEquals(1, dataStore.readPendingLibraryImpactedMethods(LIB).size());
    }

    /**
     * A snapshot version string is shared by every snapshot build, so it must never be used to
     * identify a build: with an unknown hash and a SNAPSHOT resolved version, the lookup must
     * not fall back to version matching even when a ledger row carries that version string.
     */
    @Test
    void snapshotResolvedVersionNeverIdentifiesABuild() throws Exception {
        // given a stamped snapshot publish whose version string matches the resolved version
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        publish("1.0-SNAPSHOT", "H1", new HashSet<>(Arrays.asList(10)));

        // when the app resolves an unknown jar under the same SNAPSHOT version string
        File unknownJar = jarFile("some-other-snapshot-build");
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0-SNAPSHOT", unknownJar.getAbsolutePath()), Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then the version string is not used as identity and the batch is held
        assertFalse(outcome.getDrainResult().hasDrainedBatches());
    }

    /**
     * Downgrade guard: the resolved build's seq is below the library's lastAppliedSeq (the
     * dependency was rolled back). Nothing drains and the warning path fires - those tests
     * already ran against newer code.
     */
    @Test
    void holdsEverythingWhenResolvedBuildBelowLastApplied() throws Exception {
        // given lastAppliedSeq=3 and a leftover pending batch at seq 2, resolving seq 2's jar
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", null);
        lib.setLastAppliedSeq(3L);
        dataStore.persistTrackedLibrary(lib);
        setupTestMappingWithMethods(10);
        publish("1.0-SNAPSHOT", "H1", Collections.emptySet());
        File jar2 = jarFile("jar2-content");
        publish("1.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jar2), new HashSet<>(Arrays.asList(10)));
        publish("1.0-SNAPSHOT", "H3", Collections.emptySet());

        // when the drain runs against the downgraded resolve
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0-SNAPSHOT", jar2.getAbsolutePath()), Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then the downgrade guard holds everything, even batches at or below the resolved seq
        assertFalse(outcome.getDrainResult().hasDrainedBatches());
        assertTrue(outcome.getTestsToAdd().isEmpty());
    }

    /**
     * A library with pending stamps that cannot be resolved on the source project classpath is
     * held - there is no jar to test against.
     */
    @Test
    void holdsBatchesWhenLibraryNotResolvable() {
        // given a stamped publish but a metadata reader that resolves nothing
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        publish("1.0-SNAPSHOT", "H1", new HashSet<>(Arrays.asList(10)));

        LibraryImpactAnalysisConfig config = new LibraryImpactAnalysisConfig(
                Collections.singletonList(LIB), null, "/projects/source",
                new StubMetadataReader(null, null));

        // when the drain runs
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, config, Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then everything is held
        assertFalse(outcome.getDrainResult().hasDrainedBatches());
        assertTrue(outcome.getTestsToAdd().isEmpty());
    }

    /**
     * The no-pending fast path: with nothing pending, the drain returns before resolving any
     * library on the source project - resolution is expensive (POM/Gradle model loads) and the
     * common case must not pay it.
     */
    @Test
    void skipsLibraryResolutionWhenNothingPending() {
        // given a tracked library with no pending stamps and a reader that fails on resolution
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));

        LibraryImpactAnalysisConfig config = new LibraryImpactAnalysisConfig(
                Collections.singletonList(LIB), null, "/projects/source",
                new StubMetadataReader(null, null) {
                    @Override
                    public List<ResolvedSourceProjectLibrary> resolveLibrariesInSourceProject(
                            String sourceProjectDir, List<String> coordinates) {
                        throw new AssertionError("resolution must not run when nothing is pending");
                    }
                });

        // when the drain runs
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, config, Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then it returns empty without touching resolution
        assertFalse(outcome.getDrainResult().hasDrainedBatches());
        assertTrue(outcome.getTestsToAdd().isEmpty());
    }

    /**
     * A drain reports the commit the resolved build was published at, so the seal can move the
     * mapping baseline to the source the consumer's jar was built from.
     */
    @Test
    void drainReportsTheHeldBuildsPublishCommit() throws Exception {
        // given a stamped publish at commit c7 that the app resolves
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        File jar = jarFile("build-c7");
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0-SNAPSHOT",
                LibraryJarHasher.computeSha256Hash(jar), "c7", 1L), new HashSet<>(Arrays.asList(10)),
                Collections.<PendingLibraryForcedSelection>emptyList());

        // when the drain runs
        LibraryImpactDrainResult result = drainer.drainPendingMethods(dataStore,
                configResolving("1.0-SNAPSHOT", jar.getAbsolutePath()),
                Collections.<String, TestSuiteTracker>emptyMap(), false).getDrainResult();

        // then the held build's publish commit is reported
        assertEquals("c7", result.getHeldBuildCommitByLibrary().get(LIB));
    }

    /**
     * With nothing pending the drain resolves no library - unless the run is known to select all
     * tests, where every suite is re-covered and the baseline must follow the held build.
     */
    @Test
    void heldBuildIsResolvedWithNothingPendingOnlyWhenAllTestsAreSelected() throws Exception {
        // given a stampless publish at commit c7 that the app resolves, and nothing pending
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        File jar = jarFile("build-c7");
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0-SNAPSHOT",
                LibraryJarHasher.computeSha256Hash(jar), "c7", 1L), Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());
        LibraryImpactAnalysisConfig config = configResolving("1.0-SNAPSHOT", jar.getAbsolutePath());

        // when a selective drain and an all-tests drain run
        LibraryImpactDrainResult selective = drainer.drainPendingMethods(dataStore, config,
                Collections.<String, TestSuiteTracker>emptyMap(), false).getDrainResult();
        LibraryImpactDrainResult allTests = drainer.drainPendingMethods(dataStore, config,
                Collections.<String, TestSuiteTracker>emptyMap(), true).getDrainResult();

        // then only the all-tests drain resolved the held build, and it has work for the seal
        assertTrue(selective.getHeldBuildCommitByLibrary().isEmpty());
        assertFalse(selective.hasSealWork());
        assertEquals("c7", allTests.getHeldBuildCommitByLibrary().get(LIB));
        assertTrue(allTests.hasSealWork());
        assertFalse(allTests.hasDrainedBatches());
    }

    /**
     * A build the ledger does not know is never reported as held, so the seal leaves that
     * library's baseline where it is.
     */
    @Test
    void unknownBuildReportsNoHeldBuildCommit() throws Exception {
        // given a publish at c7 and the app resolving a jar the ledger has never seen
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        publish("1.0-SNAPSHOT", "H1", Collections.<Integer>emptySet());
        File unknownJar = jarFile("never-published");

        // when an all-tests drain runs
        LibraryImpactDrainResult result = drainer.drainPendingMethods(dataStore,
                configResolving("1.0-SNAPSHOT", unknownJar.getAbsolutePath()),
                Collections.<String, TestSuiteTracker>emptyMap(), true).getDrainResult();

        // then no held build is reported
        assertTrue(result.getHeldBuildCommitByLibrary().isEmpty());
        assertFalse(result.hasSealWork());
    }

    /**
     * Establishing the line: a schema that follows no line holds stamps from two lines. The app
     * resolves a line A build, so line A's stamp drains, line B's is discarded without running,
     * and line A is reported as the line to follow.
     */
    @Test
    void firstResolveDrainsOwnLineAndDiscardsOtherLines() throws Exception {
        // given a library with no followed line and stamps from line A (seq 1) and line B (seq 2)
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10, 20);
        File jarA = jarFile("line-a-content");
        publishOnLine("1.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jarA), "lineA",
                new HashSet<>(Arrays.asList(10)));
        publishOnLine("1.0-SNAPSHOT", "HB", "lineB", new HashSet<>(Arrays.asList(20)));

        // when the drain runs with the app resolving line A's jar
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0-SNAPSHOT", jarA.getAbsolutePath()),
                Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then line A's batch drains, line B's is discarded and line A is to be followed
        LibraryImpactDrainResult result = outcome.getDrainResult();
        assertEquals(1, result.getDrainedBatchKeys().size());
        assertEquals(1L, result.getDrainedBatchKeys().get(0).getPublishSeq());
        assertEquals(1, result.getDiscardedBatchKeys().size());
        assertEquals(2L, result.getDiscardedBatchKeys().get(0).getPublishSeq());
        assertEquals("lineA", result.getLineToFollowByLibrary().get(LIB));
        assertTrue(outcome.getTestsToAdd().contains("com.example.TestA"));
        assertFalse(outcome.getTestsToAdd().contains("com.example.TestB"));
    }

    /**
     * The line is established even when nothing on it is at or below the resolved build: the
     * other line's stamp is still discarded and the line still reported.
     */
    @Test
    void lineIsEstablishedWhenNothingOnItDrains() throws Exception {
        // given line A's stampless publish and a stamp from line B
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        File jarA = jarFile("line-a-content");
        publishOnLine("1.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jarA), "lineA",
                Collections.<Integer>emptySet());
        publishOnLine("1.0-SNAPSHOT", "HB", "lineB", new HashSet<>(Arrays.asList(10)));

        // when the app resolves line A's jar
        LibraryImpactDrainResult result = drainer.drainPendingMethods(dataStore,
                configResolving("1.0-SNAPSHOT", jarA.getAbsolutePath()),
                Collections.<String, TestSuiteTracker>emptyMap(), false).getDrainResult();

        // then nothing drains, line B's batch is discarded and there is seal work to do
        assertTrue(result.getDrainedBatchKeys().isEmpty());
        assertEquals(1, result.getDiscardedBatchKeys().size());
        assertEquals("lineA", result.getLineToFollowByLibrary().get(LIB));
        assertTrue(result.hasSealWork());
        assertNull(result.getAppliedSeqByLibrary().get(LIB));
    }

    /**
     * Line switch: the app moves to a build from a line other than the one it follows. No diff
     * across lines can be matched to the mapping, so every tracked suite is selected, every
     * pending batch for the library is discarded and the new line is followed. The downgrade guard
     * does not apply: sequences on different lines do not order each other.
     */
    @Test
    void resolvingAnotherLineSelectsEverySuiteAndFollowsTheNewLine() throws Exception {
        // given a library following line A at seq 5, pending stamps on both lines, and the app
        // now resolving a line B build at seq 2 (below the applied seq)
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", null);
        lib.setFollowedLine("lineA");
        lib.setLastAppliedSeq(5L);
        dataStore.persistTrackedLibrary(lib);
        setupTestMappingWithMethods(10, 20);
        publishOnLine("1.0-SNAPSHOT", "HA", "lineA", new HashSet<>(Arrays.asList(10)));
        File jarB = jarFile("line-b-content");
        publishOnLine("2.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jarB), "lineB",
                new HashSet<>(Arrays.asList(20)));
        Map<String, TestSuiteTracker> tracked = dataStore.getTiaData().getTestSuitesTracked();

        // when the drain runs
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("2.0-SNAPSHOT", jarB.getAbsolutePath()), tracked, false);

        // then every tracked suite is selected, both batches are discarded and line B is followed
        LibraryImpactDrainResult result = outcome.getDrainResult();
        assertEquals(2, tracked.size());
        assertEquals(tracked.keySet(), outcome.getTestsToAdd());
        assertEquals(2, result.getDiscardedBatchKeys().size());
        assertTrue(result.getDrainedBatchKeys().isEmpty());
        assertEquals("lineB", result.getLineToFollowByLibrary().get(LIB));
        assertEquals(Long.valueOf(2L), result.getAppliedSeqByLibrary().get(LIB));
        assertEquals("c", result.getHeldBuildCommitByLibrary().get(LIB));
        assertTrue(result.getLineSwitchedLibraries().contains(LIB));
    }

    /**
     * A forced all-tests run resolves every tracked library with nothing pending, so it also
     * notices a line switch and moves the library onto the new line.
     */
    @Test
    void aForcedAllTestsRunFollowsTheNewLineWithNothingPending() throws Exception {
        // given a library following line A whose app now holds a line B build, with no pending
        // stamp in this schema (a line B publish writes only its ledger row here)
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", null);
        lib.setFollowedLine("lineA");
        lib.setLastAppliedSeq(5L);
        dataStore.persistTrackedLibrary(lib);
        setupTestMappingWithMethods(10);
        File jarB = jarFile("line-b-content");
        publishOnLine("2.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jarB), "lineB",
                Collections.<Integer>emptySet());

        // when a run known to select all tests drains
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("2.0-SNAPSHOT", jarB.getAbsolutePath()),
                dataStore.getTiaData().getTestSuitesTracked(), true);

        // then the switch is reported for the seal
        LibraryImpactDrainResult result = outcome.getDrainResult();
        assertEquals("lineB", result.getLineToFollowByLibrary().get(LIB));
        assertEquals(Long.valueOf(1L), result.getAppliedSeqByLibrary().get(LIB));
        assertTrue(result.getLineSwitchedLibraries().contains(LIB));
    }

    /**
     * A library that already follows a line discards a stray batch from another line - one a
     * publish wrote just before the line was established - and reports no line to follow.
     */
    @Test
    void followedLineDiscardsAStrayBatchFromAnotherLine() throws Exception {
        // given a library following line A, holding a line B stamp below its resolved line A build
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", null);
        lib.setFollowedLine("lineA");
        dataStore.persistTrackedLibrary(lib);
        setupTestMappingWithMethods(10, 20);
        publishOnLine("9.0-SNAPSHOT", "HB", "lineB", new HashSet<>(Arrays.asList(20)));
        File jarA = jarFile("line-a-content");
        publishOnLine("1.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jarA), "lineA",
                new HashSet<>(Arrays.asList(10)));

        // when the app resolves line A's jar
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(
                dataStore, configResolving("1.0-SNAPSHOT", jarA.getAbsolutePath()),
                Collections.<String, TestSuiteTracker>emptyMap(), false);

        // then line A's batch drains, line B's is discarded unrun, and the line is unchanged
        LibraryImpactDrainResult result = outcome.getDrainResult();
        assertEquals(2L, result.getDrainedBatchKeys().get(0).getPublishSeq());
        assertEquals(1L, result.getDiscardedBatchKeys().get(0).getPublishSeq());
        assertFalse(outcome.getTestsToAdd().contains("com.example.TestB"));
        assertTrue(result.getLineToFollowByLibrary().isEmpty());
    }

    /**
     * Rows written before lines were recorded have no line and drain as they always did.
     */
    @Test
    void batchesWithNoRecordedLineStillDrain() throws Exception {
        // given a pre-line publish (null line) with a stamp, resolved by the app
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        setupTestMappingWithMethods(10);
        File jar = jarFile("old-content");
        publish("1.0-SNAPSHOT", LibraryJarHasher.computeSha256Hash(jar), new HashSet<>(Arrays.asList(10)));

        // when the drain runs
        LibraryImpactDrainResult result = drainer.drainPendingMethods(dataStore,
                configResolving("1.0-SNAPSHOT", jar.getAbsolutePath()),
                Collections.<String, TestSuiteTracker>emptyMap(), false).getDrainResult();

        // then the batch drains and there is no line to follow
        assertEquals(1, result.getDrainedBatchKeys().size());
        assertTrue(result.getDiscardedBatchKeys().isEmpty());
        assertTrue(result.getLineToFollowByLibrary().isEmpty());
    }

    /**
     * A consumer still on release 1.4.0 holds the 1.4.1 release's batch rather than discarding it:
     * that stamp was measured from this schema's baseline, so a later move to 1.4.1 can use it.
     *
     * @throws Exception if the resolved jar cannot be written
     */
    @Test
    void consumerOnThePreviousReleaseHoldsTheNextReleasesUsableStamp() throws Exception {
        // given
        File jar140 = followingRelease140();
        publishMeasuredFrom("1.4.1", "H141", "//libA/releases/1.4.1/src", "c141", "c140",
                new HashSet<>(Arrays.asList(10)));

        // when
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(dataStore,
                configResolving("1.4.0", jar140.getAbsolutePath()), dataStore.getTiaData().getTestSuitesTracked(),
                false);

        // then
        LibraryImpactDrainResult result = outcome.getDrainResult();
        assertTrue(outcome.getTestsToAdd().isEmpty());
        assertTrue(result.getDiscardedBatchKeys().isEmpty());
        assertTrue(result.getDrainedBatchKeys().isEmpty());
        assertTrue(result.getLineSwitchedLibraries().isEmpty());
    }

    /**
     * Moving to the next release is a line switch, and its stamp was measured from this schema's
     * baseline, so only that stamp's suites are selected; other pending batches are discarded and
     * the new line is followed.
     *
     * @throws Exception if the resolved jar cannot be written
     */
    @Test
    void movingToTheNextReleaseSelectsOnlyItsStamp() throws Exception {
        // given
        followingRelease140();
        File jar141 = jarFile("release-1.4.1");
        publishMeasuredFrom("1.4.1", LibraryJarHasher.computeSha256Hash(jar141), "//libA/releases/1.4.1/src",
                "c141", "c140", new HashSet<>(Arrays.asList(10)));
        publishMeasuredFrom("1.4.2", "H142", "//libA/releases/1.4.2/src", "c142", "c140",
                new HashSet<>(Arrays.asList(20)));
        Map<String, TestSuiteTracker> tracked = dataStore.getTiaData().getTestSuitesTracked();

        // when
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(dataStore,
                configResolving("1.4.1", jar141.getAbsolutePath()), tracked, false);

        // then
        LibraryImpactDrainResult result = outcome.getDrainResult();
        assertEquals(2, tracked.size());
        assertEquals(Collections.singleton("com.example.TestA"), outcome.getTestsToAdd());
        assertEquals(2L, result.getDrainedBatchKeys().get(0).getPublishSeq());
        assertEquals(1, result.getDiscardedBatchKeys().size());
        assertEquals(3L, result.getDiscardedBatchKeys().get(0).getPublishSeq());
        assertEquals("//libA/releases/1.4.1/src", result.getLineToFollowByLibrary().get(LIB));
        assertEquals(Long.valueOf(2L), result.getAppliedSeqByLibrary().get(LIB));
        assertEquals("c141", result.getHeldBuildCommitByLibrary().get(LIB));
        assertTrue(result.getLineSwitchedLibraries().contains(LIB));
    }

    /**
     * A release whose source matched the baseline build's has a complete but empty stamp, so
     * moving to it selects nothing.
     *
     * @throws Exception if the resolved jar cannot be written
     */
    @Test
    void movingToAReleaseWithACompleteEmptyStampSelectsNothing() throws Exception {
        // given
        followingRelease140();
        File jar141 = jarFile("release-1.4.1");
        publishMeasuredFrom("1.4.1", LibraryJarHasher.computeSha256Hash(jar141), "//libA/releases/1.4.1/src",
                "c141", "c140", Collections.<Integer>emptySet());

        // when
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(dataStore,
                configResolving("1.4.1", jar141.getAbsolutePath()), dataStore.getTiaData().getTestSuitesTracked(),
                true);

        // then
        assertTrue(outcome.getTestsToAdd().isEmpty());
        assertTrue(outcome.getDrainResult().getLineSwitchedLibraries().contains(LIB));
    }

    /**
     * A stamp measured from another baseline than this schema's describes a different starting
     * point, so the switch selects every suite and the batch is discarded.
     *
     * @throws Exception if the resolved jar cannot be written
     */
    @Test
    void stampMeasuredFromAnotherBaselineSelectsEverySuite() throws Exception {
        // given
        followingRelease140();
        File jar141 = jarFile("release-1.4.1");
        publishMeasuredFrom("1.4.1", LibraryJarHasher.computeSha256Hash(jar141), "//libA/releases/1.4.1/src",
                "c141", "c139", new HashSet<>(Arrays.asList(10)));
        Map<String, TestSuiteTracker> tracked = dataStore.getTiaData().getTestSuitesTracked();

        // when
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(dataStore,
                configResolving("1.4.1", jar141.getAbsolutePath()), tracked, false);

        // then
        assertEquals(tracked.keySet(), outcome.getTestsToAdd());
        assertEquals(1, outcome.getDrainResult().getDiscardedBatchKeys().size());
        assertTrue(outcome.getDrainResult().getDrainedBatchKeys().isEmpty());
    }

    /**
     * A consumer still on 1.4.0 discards another line's batch whose stamp was measured from an
     * older baseline: it can never be used here.
     *
     * @throws Exception if the resolved jar cannot be written
     */
    @Test
    void otherLineBatchMeasuredFromAnOlderBaselineIsDiscarded() throws Exception {
        // given
        File jar140 = followingRelease140();
        publishMeasuredFrom("1.4.1", "H141", "//libA/releases/1.4.1/src", "c141", "c139",
                new HashSet<>(Arrays.asList(10)));

        // when
        LibraryImpactDrainResult result = drainer.drainPendingMethods(dataStore,
                configResolving("1.4.0", jar140.getAbsolutePath()), dataStore.getTiaData().getTestSuitesTracked(),
                false).getDrainResult();

        // then
        assertEquals(1, result.getDiscardedBatchKeys().size());
        assertEquals(2L, result.getDiscardedBatchKeys().get(0).getPublishSeq());
    }

    /**
     * On a precise switch the resolved build's own forced selections are applied too, and other
     * builds' are discarded.
     *
     * @throws Exception if the resolved jar cannot be written
     */
    @Test
    void preciseSwitchAppliesTheResolvedBuildsForcedSelections() throws Exception {
        // given
        followingRelease140();
        File jar141 = jarFile("release-1.4.1");
        LibraryPublish release141 = new LibraryPublish(LIB, "1.4.1", LibraryJarHasher.computeSha256Hash(jar141),
                "c141", System.currentTimeMillis());
        release141.setSourceLine("//libA/releases/1.4.1/src");
        release141.setStampBaselineCommit("c140");
        dataStore.persistLibraryPublish(release141, Collections.<Integer>emptySet(), Collections.singletonList(
                new PendingLibraryForcedSelection(LIB, "1.4.1", 0L, "it-suites",
                        StaticTestSelectionRuleMode.SUITE_NAMES, Collections.singletonList(".*TestB"))));
        Map<String, TestSuiteTracker> tracked = dataStore.getTiaData().getTestSuitesTracked();

        // when
        PendingLibraryImpactedMethodsDrainer.DrainOutcome outcome = drainer.drainPendingMethods(dataStore,
                configResolving("1.4.1", jar141.getAbsolutePath()), tracked, false);

        // then
        assertEquals(Collections.singleton("com.example.TestB"), outcome.getTestsToAdd());
        assertEquals(2L, outcome.getDrainResult().getDrainedForcedBatchKeys().get(0).getPublishSeq());
    }

    /**
     * Track the library on release 1.4.0 (seq 1): following its release branch, baseline at its
     * publish commit, applied at its sequence; TestA covers method 10 and TestB method 20.
     *
     * @return the 1.4.0 jar, to resolve as the held build
     * @throws Exception if the jar cannot be written
     */
    private File followingRelease140() throws Exception {
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", null);
        lib.setFollowedLine("//libA/releases/1.4.0/src");
        lib.setMappingBaselineCommit("c140");
        lib.setLastAppliedSeq(1L);
        dataStore.persistTrackedLibrary(lib);
        setupTestMappingWithMethods(10, 20);
        File jar140 = jarFile("release-1.4.0");
        LibraryPublish release140 = new LibraryPublish(LIB, "1.4.0", LibraryJarHasher.computeSha256Hash(jar140),
                "c140", System.currentTimeMillis());
        release140.setSourceLine("//libA/releases/1.4.0/src");
        dataStore.persistLibraryPublish(release140, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());
        return jar140;
    }

    /**
     * Persist a release on its own line whose stamp is complete against a baseline.
     *
     * @param version the published version
     * @param jarHash the jar hash
     * @param line the release branch line
     * @param commit the publish commit
     * @param stampBaseline the baseline the stamp was measured from
     * @param methodIds the stamped method ids
     */
    private void publishMeasuredFrom(String version, String jarHash, String line, String commit,
                                     String stampBaseline, Set<Integer> methodIds) {
        LibraryPublish publish = new LibraryPublish(LIB, version, jarHash, commit, System.currentTimeMillis());
        publish.setSourceLine(line);
        publish.setStampBaselineCommit(stampBaseline);
        dataStore.persistLibraryPublish(publish, methodIds, Collections.<PendingLibraryForcedSelection>emptyList());
    }

    /**
     * Persist a publish on a source line with the given stamp.
     *
     * @param version the published version
     * @param jarHash the jar hash, or null
     * @param line the source line
     * @param methodIds the method ids to stamp
     */
    private void publishOnLine(String version, String jarHash, String line, Set<Integer> methodIds) {
        LibraryPublish publish = new LibraryPublish(LIB, version, jarHash, "c", System.currentTimeMillis());
        publish.setSourceLine(line);
        dataStore.persistLibraryPublish(publish, methodIds, Collections.<PendingLibraryForcedSelection>emptyList());
    }

    /**
     * Persist a publish (ledger row + stamp) for the tracked library, mirroring the publish task.
     *
     * @param version the published version
     * @param jarHash the published jar's hash
     * @param methodIds the stamped method ids (empty for an unstamped publish)
     * @return the assigned publish sequence
     */
    private long publish(String version, String jarHash, Set<Integer> methodIds) {
        return dataStore.persistLibraryPublish(
                new LibraryPublish(LIB, version, jarHash, "commit", System.currentTimeMillis()), methodIds,
                Collections.<PendingLibraryForcedSelection>emptyList());
    }

    /**
     * Build a config whose metadata reader resolves the library at the given version and jar path.
     *
     * @param resolvedVersion the version resolved on the app classpath
     * @param jarFilePath the resolved jar path (hashed by the drain for the ledger lookup)
     * @return the library config for the drain
     */
    private LibraryImpactAnalysisConfig configResolving(String resolvedVersion, String jarFilePath) {
        return new LibraryImpactAnalysisConfig(Collections.singletonList(LIB), null, "/projects/source",
                new StubMetadataReader(resolvedVersion, jarFilePath));
    }

    /**
     * Create a file with the given content to act as a resolved jar.
     *
     * @param content the file content (drives the hash)
     * @return the created file
     */
    private File jarFile(String content) throws Exception {
        File jar = new File(tempDir, "jar-" + content.hashCode() + ".jar");
        try (FileOutputStream fos = new FileOutputStream(jar)) {
            fos.write(content.getBytes());
        }
        return jar;
    }

    /**
     * Set up TiaData with test suite mappings where TestA covers method 10 and TestB covers method 20.
     */
    private void setupTestMappingWithMethods(int... methodIds) {
        TiaData tiaData = dataStore.getTiaData();
        tiaData.setCommitValue("abc123");
        tiaData.setLastUpdated(Instant.now());

        Map<String, TestSuiteTracker> testSuites = new HashMap<>();

        TestSuiteTracker testA = new TestSuiteTracker("com.example.TestA");
        testA.setClassesImpacted(Collections.singletonList(
                new ClassImpactTracker("com/example/Service.java",
                        new HashSet<>(Arrays.asList(methodIds.length > 0 ? methodIds[0] : 10)))));
        testSuites.put("com.example.TestA", testA);

        if (methodIds.length > 1) {
            TestSuiteTracker testB = new TestSuiteTracker("com.example.TestB");
            testB.setClassesImpacted(Collections.singletonList(
                    new ClassImpactTracker("com/example/Other.java",
                            new HashSet<>(Arrays.asList(methodIds[1])))));
            testSuites.put("com.example.TestB", testB);
        }

        tiaData.setTestSuitesTracked(testSuites);
        dataStore.persistCoreData(tiaData);
        dataStore.persistTestSuites(testSuites);
    }

    /**
     * Stub reader resolving the library at a fixed version and jar path on the source project.
     * Declared-version reads are unused by the drain and return empty.
     */
    private static class StubMetadataReader implements LibraryMetadataReader {
        private final String resolvedVersion;
        private final String jarFilePath;

        StubMetadataReader(String resolvedVersion, String jarFilePath) {
            this.resolvedVersion = resolvedVersion;
            this.jarFilePath = jarFilePath;
        }

        @Override
        public List<LibraryBuildMetadata> readLibraryBuildMetadata(String libraryProjectDir, List<String> coordinates) {
            return Collections.emptyList();
        }

        @Override
        public List<ResolvedSourceProjectLibrary> resolveLibrariesInSourceProject(String sourceProjectDir, List<String> coordinates) {
            if (resolvedVersion == null) {
                return Collections.emptyList();
            }
            List<ResolvedSourceProjectLibrary> result = new ArrayList<>();
            for (String coord : coordinates) {
                result.add(new ResolvedSourceProjectLibrary(coord, resolvedVersion, jarFilePath));
            }
            return result;
        }

        @Override
        public List<String> readSourceDirectories(String libraryProjectDir) {
            return Collections.emptyList();
        }
    }
}
