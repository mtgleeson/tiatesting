package org.tiatesting.core.library;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.diff.ChangeType;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.library.LibraryPublishStamper.PublishStampResult;
import org.tiatesting.core.model.ClassImpactTracker;
import org.tiatesting.core.model.LibraryPublish;
import org.tiatesting.core.model.MethodImpactTracker;
import org.tiatesting.core.model.PendingLibraryForcedSelection;
import org.tiatesting.core.model.PendingLibraryImpactedMethod;
import org.tiatesting.core.model.TestSuiteTracker;
import org.tiatesting.core.model.TiaData;
import org.tiatesting.core.model.TrackedLibrary;
import org.tiatesting.core.persistence.h2.H2ConnectionSettings;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.staticselection.StaticTestSelectionConfig;
import org.tiatesting.core.staticselection.StaticTestSelectionRule;
import org.tiatesting.core.staticselection.StaticTestSelectionRuleMode;
import org.tiatesting.core.staticselection.pom.PomChangeCategory;
import org.tiatesting.core.vcs.FileContentPair;
import org.tiatesting.core.vcs.MappingDrift;
import org.tiatesting.core.vcs.VCSReader;

import java.io.File;
import java.io.FileOutputStream;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Coverage for {@link LibraryPublishStamper}: first-publish baseline seeding, stamping the methods
 * impacted since the mapping baseline (with the ledger row and stamp written together), ledger-only
 * empty-diff publishes, the untracked-library skip, cumulative-since-baseline stamps across
 * successive publishes, and the since-previous-publish dedup filter (a version-only re-publish
 * stamps nothing; only methods in files changed since the previous publish are stamped). See the
 * publish-stamp-task and mapping-baseline sections of the library publish-time stamping chapter in {@code WIKI.md}.
 */
class LibraryPublishStamperTest {

    private static final String LIB = "com.example:lib";
    private static final String LIB_SRC_DIR = "/projects/lib/src/main/java";
    /** Absolute source dir whose trailing two segments ("libs/widget") match the forced-selection
     *  tests' repo-relative changed-file paths - mirrors how {@code readSourceDirectories} records
     *  the library's source dirs in production (always absolute). */
    private static final String LIB_ABS_SRC_DIR = "/home/dev/repo/libs/widget";
    private static final String LIB_FILE_KEY = "com/example/Lib.java";
    private static final String OTHER_FILE_KEY = "com/example/Other.java";
    private static final int METHOD_LIB = 4242;
    private static final int METHOD_OTHER = 4343;
    private static final String BASE_TREE = "//libs/billing/releases/1.4.0";
    private static final String CURRENT_TREE = "//libs/billing/releases/1.4.1";
    private static final String REL_POM = "rel/billing-core/pom.xml";
    private static final String REL_SQL_V1 = "rel/billing-core/src/main/resources/db/V1.sql";
    private static final String REL_SQL_V2 = "rel/billing-core/src/main/resources/db/V2.sql";

    private JdbcDataStore dataStore;
    private File tempDir;
    private LibraryPublishStamper stamper;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-stamper-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new JdbcDataStore(new H2Dialect(), new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())), BranchSchema.schemaName("test", null), true);
        dataStore.getTiaData();
        stamper = new LibraryPublishStamper();
        seedMappingWithLibraryMethods();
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
     * First publish for a tracked library with no mapping baseline: the ledger row is written,
     * nothing is stamped (stamping the library's whole history would be wrong), and the baseline
     * is seeded to the publish HEAD so stamping starts from the next publish.
     */
    @Test
    void firstPublishSeedsBaselineWithoutStamping() {
        // given a tracked library with no mapping baseline
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR));

        // when the first publish is stamped
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-1", diffFor(LIB_FILE_KEY)), LIB, "1.0.0-SNAPSHOT", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the ledger is seeded, nothing is stamped and the baseline is set to the publish HEAD
        assertEquals(PublishStampResult.Outcome.SEEDED, result.getOutcome());
        assertEquals(1L, result.getPublishSeq());
        assertTrue(result.getStampedMethodIds().isEmpty());
        assertEquals(1, dataStore.readLibraryPublishes(LIB).size());
        assertTrue(dataStore.readPendingLibraryImpactedMethods(LIB).isEmpty());
        assertEquals("head-1", dataStore.readTrackedLibraries().get(LIB).getMappingBaselineCommit());
        assertNull(dataStore.readLibraryPublishes(LIB).get(0).getStampBaselineCommit());
    }

    /**
     * A publish after the baseline is seeded stamps the tracked methods impacted by the diff:
     * the ledger row carries the published identity and the stamp rows carry the assigned
     * sequence. The baseline must NOT advance - it only moves when the consumer re-covers the
     * library's suites.
     */
    @Test
    void publishStampsImpactedMethodsSinceBaseline() throws Exception {
        // given a tracked library with a seeded baseline and a jar to hash
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);
        File jar = new File(tempDir, "lib.jar");
        try (FileOutputStream fos = new FileOutputStream(jar)) {
            fos.write("jar-content".getBytes());
        }

        // when a publish with a change to the tracked library file is stamped
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)), LIB, "1.0.1-SNAPSHOT", jar.getAbsolutePath(),
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the impacted method is stamped against the assigned sequence
        assertEquals(PublishStampResult.Outcome.STAMPED, result.getOutcome());
        assertEquals(1L, result.getPublishSeq());
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());

        List<LibraryPublish> ledger = dataStore.readLibraryPublishes(LIB);
        assertEquals(1, ledger.size());
        assertEquals("1.0.1-SNAPSHOT", ledger.get(0).getPublishedVersion());
        assertNotNull(ledger.get(0).getJarHash());
        assertEquals("head-2", ledger.get(0).getCommitValue());

        List<PendingLibraryImpactedMethod> pending = dataStore.readPendingLibraryImpactedMethods(LIB);
        assertEquals(1, pending.size());
        assertEquals(Long.valueOf(1L), pending.get(0).getPublishSeq());
        assertEquals(Collections.singleton(METHOD_LIB), pending.get(0).getSourceMethodIds());

        // and the baseline is unchanged (it advances only when line numbers are re-captured)
        assertEquals("baseline-1", dataStore.readTrackedLibraries().get(LIB).getMappingBaselineCommit());
    }

    /**
     * A publish from a workspace other than the consumer's (e.g. the library's own release job)
     * diffs the publishing build's own source roots, not the consumer-workspace paths recorded on
     * the tracked library, which are not in the publishing workspace. Mapping keys are
     * package-relative, so the methods still match. The tracked row keeps the consumer's paths.
     */
    @Test
    void publishDiffsPublishingSourceDirsInsteadOfTrackedConsumerDirs() {
        // given a tracked library whose recorded source dir is in the consumer's workspace
        String consumerSrcDir = "/consumer-ws/libs/lib/src/main/java";
        TrackedLibrary lib = new TrackedLibrary(LIB, "/consumer-ws/libs/lib", consumerSrcDir);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);
        StubVCSReader reader = new StubVCSReader("head-2", diffFor(LIB_FILE_KEY));

        // when the library is published from its own workspace with its own source root
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.0.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.singletonList(LIB_SRC_DIR), "test", null);

        // then the diff ran over the publishing source root and the impacted method is stamped
        assertEquals(PublishStampResult.Outcome.STAMPED, result.getOutcome());
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertEquals(Collections.singletonList(Collections.singletonList(LIB_SRC_DIR)),
                reader.getRequestedSourceDirs());

        // and the tracked library still records the consumer's source dir
        assertEquals(consumerSrcDir, dataStore.readTrackedLibraries().get(LIB).getSourceDirsCsv());
    }

    /**
     * With no publishing source roots supplied (e.g. the publishing build has none on disk), the
     * publish diff falls back to the tracked library's recorded source dirs.
     */
    @Test
    void publishFallsBackToTrackedSourceDirsWhenNoPublishingDirs() {
        // given a tracked library with a seeded baseline and a recorded source dir
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);
        StubVCSReader reader = new StubVCSReader("head-2", diffFor(LIB_FILE_KEY));

        // when the publish supplies no source roots of its own
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.0.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the diff ran over the tracked source dir and the impacted method is stamped
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertEquals(Collections.singletonList(Collections.singletonList(LIB_SRC_DIR)),
                reader.getRequestedSourceDirs());
    }

    /**
     * A publish with no source changes since the baseline still writes the ledger row - the
     * publish happened and must be resolvable by the consumer's drain lookup - but no stamp.
     */
    @Test
    void emptyDiffPublishWritesLedgerRowOnly() {
        // given a tracked library with a seeded baseline
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);

        // when a publish with an empty diff is stamped
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2"), LIB, "1.0.1", null, StaticTestSelectionConfig.EMPTY,
                Collections.<String>emptyList(), "test", null);

        // then the ledger row exists and no stamp was written
        assertEquals(PublishStampResult.Outcome.STAMPED, result.getOutcome());
        assertEquals(1L, result.getPublishSeq());
        assertTrue(result.getStampedMethodIds().isEmpty());
        assertEquals(1, dataStore.readLibraryPublishes(LIB).size());
        assertTrue(dataStore.readPendingLibraryImpactedMethods(LIB).isEmpty());
    }

    /**
     * A publish for a coordinate with no tracked-library row writes nothing - the library has
     * never been reconciled, so there is no baseline, no source dirs and no consumer tracking it.
     */
    @Test
    void publishForUntrackedLibraryWritesNothing() {
        // given no tracked library row

        // when a publish is stamped for the untracked coordinate
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-1", diffFor(LIB_FILE_KEY)), LIB, "1.0.0", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then nothing was written
        assertEquals(PublishStampResult.Outcome.SKIPPED_NOT_TRACKED, result.getOutcome());
        assertEquals(0L, result.getPublishSeq());
        assertTrue(dataStore.readLibraryPublishes(LIB).isEmpty());
        assertTrue(dataStore.readPendingLibraryImpactedMethods(LIB).isEmpty());
    }

    /**
     * Stamps are cumulative since the mapping baseline: a second publish (baseline unmoved) whose
     * diff now spans two files stamps the superset. The union of pending methods therefore covers
     * every change since the baseline regardless of which publish the consumer drains at, and the
     * second ledger row gets the next sequence.
     */
    @Test
    void successivePublishesStampCumulativeSupersetSinceBaseline() {
        // given a tracked library with a seeded baseline
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);

        // when publish 1 changes Lib.java and publish 2's cumulative diff spans Lib.java and Other.java
        PublishStampResult first = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)), LIB, "1.0.1-SNAPSHOT", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);
        PublishStampResult second = stamper.stampPublish(dataStore,
                new StubVCSReader("head-3", diffFor(LIB_FILE_KEY), diffFor(OTHER_FILE_KEY)),
                LIB, "1.0.1-SNAPSHOT", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the sequences advance and the second stamp is the cumulative superset
        assertEquals(1L, first.getPublishSeq());
        assertEquals(2L, second.getPublishSeq());
        assertEquals(Collections.singleton(METHOD_LIB), first.getStampedMethodIds());
        assertEquals(new HashSet<>(Arrays.asList(METHOD_LIB, METHOD_OTHER)), second.getStampedMethodIds());

        // and the union of all pending methods covers every change since the baseline
        Set<Integer> pendingUnion = new HashSet<>();
        for (PendingLibraryImpactedMethod batch : dataStore.readPendingLibraryImpactedMethods(LIB)) {
            pendingUnion.addAll(batch.getSourceMethodIds());
        }
        assertEquals(new HashSet<>(Arrays.asList(METHOD_LIB, METHOD_OTHER)), pendingUnion);
        assertEquals(2, dataStore.readLibraryPublishes(LIB).size());
    }

    /**
     * A version-only re-publish records the ledger row but an empty stamp. Diff 1 (baseline..HEAD)
     * still reports the method, but Diff 2 (previousPublish..HEAD) reports no changed source file,
     * so the dedup filter removes it - the change is already pending from the earlier publish and
     * re-stamping it would make a consumer that resolves this later build re-run covered tests.
     */
    @Test
    void versionOnlyRepublishRecordsLedgerRowWithEmptyStamp() {
        // given a tracked library with a seeded baseline and a first publish that stamped the change
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);
        PublishStampResult first = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)), LIB, "1.7-SNAPSHOT", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);
        assertEquals(Collections.singleton(METHOD_LIB), first.getStampedMethodIds());

        // when a version-only publish follows: Lib.java still differs from the baseline (Diff 1),
        // but nothing changed since the previous publish head-2 (Diff 2 is empty)
        Map<String, Set<SourceFileDiffContext>> byBase = new HashMap<>();
        byBase.put("baseline-1", setOf(diffFor(LIB_FILE_KEY)));
        byBase.put("head-2", Collections.emptySet());
        PublishStampResult second = stamper.stampPublish(dataStore,
                new StubVCSReader("head-3", setOf(diffFor(LIB_FILE_KEY)), byBase), LIB, "1.7", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the ledger row is written but the stamp is empty, and only the first publish is pending
        assertEquals(PublishStampResult.Outcome.STAMPED, second.getOutcome());
        assertEquals(2L, second.getPublishSeq());
        assertTrue(second.getStampedMethodIds().isEmpty());
        assertEquals(2, dataStore.readLibraryPublishes(LIB).size());
        List<PendingLibraryImpactedMethod> pending = dataStore.readPendingLibraryImpactedMethods(LIB);
        assertEquals(1, pending.size());
        assertEquals(Long.valueOf(1L), pending.get(0).getPublishSeq());
        assertEquals(Collections.singleton(METHOD_LIB), pending.get(0).getSourceMethodIds());
    }

    /**
     * The dedup filter stays method-precise across files: a publish whose only change since the
     * previous publish is in Other.java stamps just that file's method, even though the cumulative
     * baseline diff (Diff 1) still reports Lib.java's already-pending method. Lib.java is dropped
     * because it did not change since the previous publish.
     */
    @Test
    void publishStampsOnlyMethodsInFilesChangedSincePreviousPublish() {
        // given a tracked library with a seeded baseline and a first publish that stamped Lib.java
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);
        stamper.stampPublish(dataStore, new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)),
                LIB, "1.0.1-SNAPSHOT", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // when the second publish's cumulative baseline diff spans both files but only Other.java
        // changed since the previous publish head-2
        Map<String, Set<SourceFileDiffContext>> byBase = new HashMap<>();
        byBase.put("baseline-1", setOf(diffFor(LIB_FILE_KEY), diffFor(OTHER_FILE_KEY)));
        byBase.put("head-2", setOf(diffFor(OTHER_FILE_KEY)));
        PublishStampResult second = stamper.stampPublish(dataStore,
                new StubVCSReader("head-3", setOf(diffFor(LIB_FILE_KEY), diffFor(OTHER_FILE_KEY)), byBase),
                LIB, "1.0.2-SNAPSHOT", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then only Other.java's method is stamped for the second publish
        assertEquals(Collections.singleton(METHOD_OTHER), second.getStampedMethodIds());
        assertEquals(2L, second.getPublishSeq());
    }

    /**
     * A library's own static test selection rule that matches a file changed since the previous
     * publish is recorded as a forced-selection batch, alongside any impacted-method stamp. This
     * lets a library force a consumer's drain to select tests for a change the coverage-driven
     * stamp cannot see - here a SQL migration, outside anything method-impact analysis tracks.
     */
    @Test
    void publishRecordsForcedSelectionWhenChangedFileMatchesLibraryRule() {
        // given a tracked library with a baseline, a previous publish, and a changed SQL file
        // since that previous publish
        trackedLibraryWithBaseline(LIB_ABS_SRC_DIR, "baseline-1", "prev-commit");
        StaticTestSelectionConfig config = new StaticTestSelectionConfig(Collections.singletonList(
                new StaticTestSelectionRule("sql-run-all", "\\.sql$", StaticTestSelectionRuleMode.RUN_ALL, null, null)), null);

        // when a publish is stamped with no tracked method change but a matching SQL file change
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", Collections.<SourceFileDiffContext>emptySet(), Collections.emptyMap(),
                        changedPathsAt("prev-commit", "libs/widget/src/main/resources/db/V2__add.sql")),
                LIB, "1.2.0", null, config, Collections.<String>emptyList(), "test", null);

        // then a RUN_ALL forced selection is recorded against the assigned publish sequence
        assertEquals(PublishStampResult.Outcome.STAMPED, result.getOutcome());
        assertEquals(1, result.getForcedSelections().size());
        assertEquals(StaticTestSelectionRuleMode.RUN_ALL, result.getForcedSelections().get(0).getMode());
        assertEquals("sql-run-all", result.getForcedSelections().get(0).getRuleName());
        List<PendingLibraryForcedSelection> persisted = dataStore.readPendingLibraryForcedSelections(LIB);
        assertEquals(1, persisted.size());
        assertEquals(result.getPublishSeq(), persisted.get(0).getPublishSeq());
    }

    /**
     * A library's POM-aware rule is evaluated like a consumer's: it fires for a functional POM
     * change since the previous publish, with the POM content read over that same diff.
     */
    @Test
    void publishRecordsForcedSelectionForAFunctionalPomChange() {
        // given a library POM whose external dependency was bumped since the previous publish
        trackedLibraryWithBaseline(LIB_ABS_SRC_DIR, "baseline-1", "prev-commit");
        StaticTestSelectionConfig config = new StaticTestSelectionConfig(Collections.singletonList(
                new StaticTestSelectionRule("pom-changes", null, StaticTestSelectionRuleMode.RUN_ALL, null,
                        EnumSet.of(PomChangeCategory.FUNCTIONAL))), null);
        StubVCSReader reader = new StubVCSReader("head-2", Collections.<SourceFileDiffContext>emptySet(),
                Collections.emptyMap(), changedPathsAt("prev-commit", "libs/widget/pom.xml"))
                .withFileContents(Collections.singletonMap("libs/widget/pom.xml",
                        new FileContentPair(libraryPom("1.0", "org.lib", "lib", "2.0"),
                                libraryPom("1.0", "org.lib", "lib", "2.1"))));

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.2.0", null, config,
                Collections.<String>emptyList(), "test", null);

        // then
        assertEquals(1, result.getForcedSelections().size());
        assertEquals("pom-changes", result.getForcedSelections().get(0).getRuleName());
        assertEquals("prev-commit", reader.fileContentsBase);
    }

    /**
     * A library POM-aware rule records nothing for an inert POM change: a release version bump, or a
     * bump of another tracked library (owned by the drain).
     */
    @Test
    void publishRecordsNoForcedSelectionForAnInertPomChange() {
        // given a library POM whose only changes are its own version and a tracked library's version
        trackedLibraryWithBaseline(LIB_ABS_SRC_DIR, "baseline-1", "prev-commit");
        String[] tracked = LIB.split(":");
        StaticTestSelectionConfig config = new StaticTestSelectionConfig(Collections.singletonList(
                new StaticTestSelectionRule("pom-changes", null, StaticTestSelectionRuleMode.RUN_ALL, null,
                        EnumSet.of(PomChangeCategory.FUNCTIONAL))), null);
        StubVCSReader reader = new StubVCSReader("head-2", Collections.<SourceFileDiffContext>emptySet(),
                Collections.emptyMap(), changedPathsAt("prev-commit", "libs/widget/pom.xml"))
                .withFileContents(Collections.singletonMap("libs/widget/pom.xml",
                        new FileContentPair(libraryPom("1.0", tracked[0], tracked[1], "3.0"),
                                libraryPom("1.1", tracked[0], tracked[1], "3.1"))));

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.2.0", null, config,
                Collections.<String>emptyList(), "test", null);

        // then
        assertEquals(PublishStampResult.Outcome.STAMPED, result.getOutcome());
        assertTrue(result.getForcedSelections().isEmpty());
    }

    /**
     * A release branched with only its version changed records no forced selection: the rules see
     * the files that differ from the baseline build's tree (here the POM, compared with the baseline
     * tree's POM, so its version bump is inert), not every file the release branch was created with.
     */
    @Test
    void versionOnlyReleaseFromARelocatedTreeRecordsNoForcedSelection() {
        // given
        StubVCSReader reader = releaseFromRelocatedTree(changedPathsAt("c140", REL_POM, REL_SQL_V1))
                .relocating(Collections.singleton(REL_POM), Collections.singletonMap(REL_POM,
                        new FileContentPair(libraryPom("1.4.0", "org.lib", "lib", "2.0"),
                                libraryPom("1.4.1", "org.lib", "lib", "2.0"))));

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null, sqlAndPomRules(),
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertTrue(result.getForcedSelections().isEmpty());
        assertEquals(Collections.singletonList(BASE_TREE + "@c140->" + CURRENT_TREE),
                reader.getRequestedRelocations());
    }

    /**
     * Changes under the library's other trees are not this release's: the baseline build's tree,
     * a release published after the baseline that the consumer skipped, and the development line
     * are all named to the reader so their range paths are left out. A row without a module root
     * names nothing.
     */
    @Test
    void otherPublishedTreesOfTheLibraryAreLeftOutOfTheReleaseWindow() {
        // given
        StubVCSReader reader = releaseFromRelocatedTree(changedPathsAt("c140", REL_POM))
                .relocating(Collections.<String>emptySet(), Collections.<String, FileContentPair>emptyMap());
        publishFrom("1.4.0.1", "c1401", 2L, "//libs/billing/releases/1.4.0.1/billing-core");
        publishFrom("1.5.0-SNAPSHOT", "c145", 3L, "//libs/billing/main/billing-core");
        publishFrom("1.3.9", "c139", 4L, null);

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null, sqlAndPomRules(),
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertTrue(result.getForcedSelections().isEmpty());
        assertEquals(Collections.singletonList(new HashSet<>(Arrays.asList(BASE_TREE,
                        "//libs/billing/releases/1.4.0.1", "//libs/billing/main"))),
                reader.getRequestedOtherTrees());
    }

    /**
     * A SQL file edited on the release differs from the baseline tree, so the SQL rule fires.
     */
    @Test
    void sqlEditedOnARelocatedReleaseFiresTheSqlRule() {
        // given
        StubVCSReader reader = releaseFromRelocatedTree(changedPathsAt("c140", REL_POM, REL_SQL_V1, REL_SQL_V2))
                .relocating(Collections.singleton(REL_SQL_V2), Collections.<String, FileContentPair>emptyMap());

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null, sqlAndPomRules(),
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertEquals(Collections.singletonList("sql-run-all"), ruleNames(result));
    }

    /**
     * A functional POM change on the release - a dependency bumped - fires the POM rule, with the
     * "before" side read from the baseline tree.
     */
    @Test
    void functionalPomChangeOnARelocatedReleaseFiresThePomRule() {
        // given
        StubVCSReader reader = releaseFromRelocatedTree(changedPathsAt("c140", REL_POM, REL_SQL_V1))
                .relocating(Collections.singleton(REL_POM), Collections.singletonMap(REL_POM,
                        new FileContentPair(libraryPom("1.4.0", "org.lib", "lib", "2.0"),
                                libraryPom("1.4.1", "org.lib", "lib", "2.1"))));

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null, sqlAndPomRules(),
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertEquals(Collections.singletonList("pom-changes"), ruleNames(result));
    }

    /**
     * When the trees cannot be compared the rules see the commit range, as before: every branched
     * file counts as changed and the SQL rule fires.
     */
    @Test
    void uncomparableTreesFallBackToTheCommitRange() {
        // given
        StubVCSReader reader = releaseFromRelocatedTree(changedPathsAt("c140", REL_SQL_V1))
                .relocating(null, null);

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null, sqlAndPomRules(),
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertEquals(Collections.singletonList("sql-run-all"), ruleNames(result));
    }

    /**
     * A baseline build recorded before module roots were has no tree to relocate from: the rules
     * see the commit range, as before.
     */
    @Test
    void baselineBuildWithoutAModuleRootUsesTheCommitRange() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c140");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.4.0", "c140", BASE_TREE + "/billing-core/src/main/java");
        StubVCSReader reader = new StubVCSReader("c141", Collections.<SourceFileDiffContext>emptySet(),
                Collections.emptyMap(), changedPathsAt("c140", REL_SQL_V1))
                .onLine(CURRENT_TREE + "/billing-core/src/main/java")
                .atModuleLocation(CURRENT_TREE + "/billing-core")
                .relocating(Collections.<String>emptySet(), Collections.<String, FileContentPair>emptyMap());

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null, sqlAndPomRules(),
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertEquals(Collections.singletonList("sql-run-all"), ruleNames(result));
        assertTrue(reader.getRequestedRelocations().isEmpty());
    }

    /**
     * A later publish on the release line measures from its previous publish on the same line, in
     * the same tree, so nothing is relocated.
     */
    @Test
    void laterPublishOnTheReleaseLineIsNotRelocated() {
        // given
        StubVCSReader reader = releaseFromRelocatedTree(changedPathsAt("c141", REL_SQL_V2))
                .relocating(Collections.<String>emptySet(), Collections.<String, FileContentPair>emptyMap());
        LibraryPublish earlier = new LibraryPublish(LIB, "1.4.1", null, "c141", 1L);
        earlier.setSourceLine(CURRENT_TREE + "/billing-core/src/main/java");
        earlier.setModuleRoot(CURRENT_TREE + "/billing-core");
        dataStore.persistLibraryPublish(earlier, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.2", null, sqlAndPomRules(),
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertEquals(Collections.singletonList("sql-run-all"), ruleNames(result));
        assertTrue(reader.getRequestedRelocations().isEmpty());
    }

    /**
     * The publishing module's location is recorded on the ledger row.
     */
    @Test
    void publishRecordsItsModuleRoot() {
        // given
        StubVCSReader reader = releaseFromRelocatedTree(changedPathsAt("c140"));

        // when
        stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null, StaticTestSelectionConfig.EMPTY,
                Collections.<String>emptyList(), "test", "/ws/rel/billing-core");

        // then
        assertEquals(CURRENT_TREE + "/billing-core", dataStore.readLibraryPublishes(LIB).get(1).getModuleRoot());
    }

    /**
     * Set up a consumer whose baseline build is release 1.4.0, published from its own release
     * branch with a recorded module root, and a reader publishing release 1.4.1 from the next
     * release branch.
     *
     * @param changedPathsByBase the commit-range listing per base commit
     * @return the reader, on the 1.4.1 line and module location
     */
    private StubVCSReader releaseFromRelocatedTree(Map<String, Set<String>> changedPathsByBase) {
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c140");
        dataStore.persistTrackedLibrary(lib);
        LibraryPublish baseline = new LibraryPublish(LIB, "1.4.0", null, "c140", 1L);
        baseline.setSourceLine(BASE_TREE + "/billing-core/src/main/java");
        baseline.setModuleRoot(BASE_TREE + "/billing-core");
        dataStore.persistLibraryPublish(baseline, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());
        return new StubVCSReader("c141", Collections.<SourceFileDiffContext>emptySet(), Collections.emptyMap(),
                changedPathsByBase)
                .onLine(CURRENT_TREE + "/billing-core/src/main/java")
                .atModuleLocation(CURRENT_TREE + "/billing-core");
    }

    /**
     * Record a publish of the library from another tree on the ledger.
     *
     * @param version the published version
     * @param commit the commit it was published at
     * @param seq its ledger sequence
     * @param moduleRoot its module root, or null when not recorded
     */
    private void publishFrom(String version, String commit, long seq, String moduleRoot) {
        LibraryPublish row = new LibraryPublish(LIB, version, null, commit, seq);
        row.setSourceLine(moduleRoot != null ? moduleRoot + "/src/main/java" : null);
        row.setModuleRoot(moduleRoot);
        dataStore.persistLibraryPublish(row, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());
    }

    /**
     * A SQL RUN_ALL rule and a functional-POM RUN_ALL rule.
     *
     * @return the static config holding both rules
     */
    private static StaticTestSelectionConfig sqlAndPomRules() {
        return new StaticTestSelectionConfig(Arrays.asList(
                new StaticTestSelectionRule("sql-run-all", "\\.sql$", StaticTestSelectionRuleMode.RUN_ALL, null, null),
                new StaticTestSelectionRule("pom-changes", null, StaticTestSelectionRuleMode.RUN_ALL, null,
                        EnumSet.of(PomChangeCategory.FUNCTIONAL))), null);
    }

    /**
     * The names of the rules a publish recorded forced selections for.
     *
     * @param result the publish result
     * @return the rule names, in order
     */
    private static List<String> ruleNames(PublishStampResult result) {
        List<String> names = new ArrayList<>();
        for (PendingLibraryForcedSelection selection : result.getForcedSelections()) {
            names.add(selection.getRuleName());
        }
        return names;
    }

    /**
     * A jar POM {@code org.acme:widget-app} with one dependency.
     *
     * @param version the project version.
     * @param dependencyGroupId the dependency's groupId.
     * @param dependencyArtifactId the dependency's artifactId.
     * @param dependencyVersion the dependency's version.
     * @return the POM text.
     */
    private static String libraryPom(String version, String dependencyGroupId, String dependencyArtifactId,
                                     String dependencyVersion) {
        return "<project><groupId>org.acme</groupId><artifactId>widget-app</artifactId><version>" + version
                + "</version><dependencies><dependency><groupId>" + dependencyGroupId + "</groupId><artifactId>"
                + dependencyArtifactId + "</artifactId><version>" + dependencyVersion
                + "</version></dependency></dependencies></project>";
    }

    /**
     * A changed file that matches no configured rule records no forced selection - static rules only
     * add selections on an actual pattern match, they never force anything speculatively.
     */
    @Test
    void publishRecordsNoForcedSelectionWhenNoRuleMatches() {
        // given the same setup but the changed file does not match the configured rule
        trackedLibraryWithBaseline(LIB_ABS_SRC_DIR, "baseline-1", "prev-commit");
        StaticTestSelectionConfig config = new StaticTestSelectionConfig(Collections.singletonList(
                new StaticTestSelectionRule("sql-run-all", "\\.sql$", StaticTestSelectionRuleMode.RUN_ALL, null, null)), null);

        // when
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", Collections.<SourceFileDiffContext>emptySet(), Collections.emptyMap(),
                        changedPathsAt("prev-commit", "libs/widget/src/main/java/Foo.java")),
                LIB, "1.2.0", null, config, Collections.<String>emptyList(), "test", null);

        // then no forced selection is recorded
        assertTrue(result.getForcedSelections().isEmpty());
        assertTrue(dataStore.readPendingLibraryForcedSelections(LIB).isEmpty());
    }

    /**
     * The forced-selection evaluation is scoped to the since-previous-publish diff, so a matching
     * change on one publish does not leak into a later republish whose own diff has no matching
     * change - the same dedup guarantee the impacted-method stamp already provides, now proven for
     * forced selections: publish A's since-"prev-commit" diff contains a matching SQL file and
     * records a forced selection; publish B's since-"head-2" diff (head-2 is now the previous
     * publish commit) contains no matching file and records none.
     */
    @Test
    void publishRecordsNoForcedSelectionOnRepublishWithNoNewMatchingChange() {
        // given a tracked library with a baseline and a previous publish
        trackedLibraryWithBaseline(LIB_ABS_SRC_DIR, "baseline-1", "prev-commit");
        StaticTestSelectionConfig config = new StaticTestSelectionConfig(Collections.singletonList(
                new StaticTestSelectionRule("sql-run-all", "\\.sql$", StaticTestSelectionRuleMode.RUN_ALL, null, null)), null);

        // when publish A's diff since "prev-commit" has a matching SQL file
        PublishStampResult first = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", Collections.<SourceFileDiffContext>emptySet(), Collections.emptyMap(),
                        changedPathsAt("prev-commit", "libs/widget/src/main/resources/db/V2__add.sql")),
                LIB, "1.2.0", null, config, Collections.<String>emptyList(), "test", null);

        // and publish B's diff since "head-2" (publish A's commit, now the previous publish) has no
        // matching file
        PublishStampResult second = stamper.stampPublish(dataStore,
                new StubVCSReader("head-3", Collections.<SourceFileDiffContext>emptySet(), Collections.emptyMap(),
                        changedPathsAt("head-2", "libs/widget/src/main/java/Foo.java")),
                LIB, "1.3.0", null, config, Collections.<String>emptyList(), "test", null);

        // then publish A recorded the forced selection and publish B recorded none
        assertEquals(1, first.getForcedSelections().size());
        assertTrue(second.getForcedSelections().isEmpty());
        assertEquals(1, dataStore.readPendingLibraryForcedSelections(LIB).size());
    }

    /**
     * A library's static rules are evaluated repo-wide, not restricted to the library's own module
     * directory: a changed file anywhere in the shared repo that matches the rule's file pattern
     * forces a selection. This is deliberate - a library may depend on a collaborating module in the
     * same repo (e.g. a service it makes HTTP calls to) whose change should force the library's
     * consumers to re-test. Scoping is the rule author's job via the rule's {@code filePathPattern}.
     */
    @Test
    void publishRecordsForcedSelectionForChangeOutsideLibraryModuleMatchingRule() {
        // given a tracked library "widget" and a rule matching any .sql file
        trackedLibraryWithBaseline(LIB_ABS_SRC_DIR, "baseline-1", "prev-commit");
        StaticTestSelectionConfig config = new StaticTestSelectionConfig(Collections.singletonList(
                new StaticTestSelectionRule("sql-run-all", "\\.sql$", StaticTestSelectionRuleMode.RUN_ALL, null, null)), null);

        // when the only changed file since the previous publish is under a sibling module "gadget"
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", Collections.<SourceFileDiffContext>emptySet(), Collections.emptyMap(),
                        changedPathsAt("prev-commit", "libs/gadget/src/main/resources/db/V2.sql")),
                LIB, "1.2.0", null, config, Collections.<String>emptyList(), "test", null);

        // then a forced selection is recorded - the rule fired on the repo-wide match
        assertEquals(1, result.getForcedSelections().size());
        assertEquals("sql-run-all", result.getForcedSelections().get(0).getRuleName());
        assertEquals(1, dataStore.readPendingLibraryForcedSelections(LIB).size());
    }

    /**
     * Build a single-entry base-commit-to-changed-paths map for {@link StubVCSReader}.
     *
     * @param baseCommit the commit key {@link VCSReader#getChangedFilePaths} is expected to be called with.
     * @param paths the repo-relative changed paths to return for that commit.
     * @return an immutable single-entry map from {@code baseCommit} to {@code paths}.
     */
    private static Map<String, Set<String>> changedPathsAt(String baseCommit, String... paths) {
        return Collections.singletonMap(baseCommit, new HashSet<>(Arrays.asList(paths)));
    }

    /**
     * Build and persist a tracked library with a mapping baseline and one previous publish ledger
     * row on the line the stub reader reports for these tests ({@code "test"}), for tests exercising the since-previous-publish forced-selection scope: the previous
     * publish commit is what {@link LibraryPublishStamper} diffs {@code getChangedFilePaths} from.
     *
     * @param sourceDir the library's absolute source dir, used as both project dir and source dirs CSV.
     * @param baselineCommit the mapping baseline commit to seed on the tracked library.
     * @param previousPublishCommit the commit value recorded on the seeded previous publish ledger row.
     * @return the persisted tracked library.
     */
    private TrackedLibrary trackedLibraryWithBaseline(String sourceDir, String baselineCommit,
                                                       String previousPublishCommit) {
        TrackedLibrary lib = new TrackedLibrary(LIB, sourceDir, sourceDir);
        lib.setMappingBaselineCommit(baselineCommit);
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.1.0", previousPublishCommit, "test");
        return lib;
    }

    /**
     * Build a mutable set of the given diff contexts.
     *
     * @param diffs the diff contexts to collect.
     * @return a new {@link HashSet} holding them.
     */
    private static Set<SourceFileDiffContext> setOf(SourceFileDiffContext... diffs) {
        return new HashSet<>(Arrays.asList(diffs));
    }

    /**
     * Seed a mapping where the library files {@code Lib.java} and {@code Other.java} each have one
     * tracked method spanning lines 2-8, covered by a test suite apiece.
     */
    private void seedMappingWithLibraryMethods() {
        TiaData tiaData = dataStore.getTiaData();
        tiaData.setCommitValue("seed-commit");
        tiaData.setLastUpdated(Instant.now());

        Map<Integer, MethodImpactTracker> methods = new HashMap<>();
        methods.put(METHOD_LIB, new MethodImpactTracker("com/example/Lib.method.()V", 2, 8));
        methods.put(METHOD_OTHER, new MethodImpactTracker("com/example/Other.method.()V", 2, 8));

        Map<String, TestSuiteTracker> testSuites = new HashMap<>();
        TestSuiteTracker libTest = new TestSuiteTracker("com.example.LibTest");
        libTest.setClassesImpacted(Collections.singletonList(
                new ClassImpactTracker(LIB_FILE_KEY, new HashSet<>(Collections.singletonList(METHOD_LIB)))));
        testSuites.put("com.example.LibTest", libTest);
        TestSuiteTracker otherTest = new TestSuiteTracker("com.example.OtherTest");
        otherTest.setClassesImpacted(Collections.singletonList(
                new ClassImpactTracker(OTHER_FILE_KEY, new HashSet<>(Collections.singletonList(METHOD_OTHER)))));
        testSuites.put("com.example.OtherTest", otherTest);

        tiaData.setTestSuitesTracked(testSuites);
        tiaData.setMethodsTracked(methods);
        dataStore.persistCoreData(tiaData);
        dataStore.persistTestSuites(testSuites);
        dataStore.persistSourceMethods(methods);
    }

    /**
     * Build a MODIFY diff for a library source file under the library source dir.
     *
     * @param mappingKey the stored mapping key (e.g. {@code com/example/Lib.java})
     * @return a content-less MODIFY diff context for that file
     */
    private static SourceFileDiffContext diffFor(String mappingKey) {
        String path = LIB_SRC_DIR + "/" + mappingKey;
        return new SourceFileDiffContext(path, path, ChangeType.MODIFY);
    }

    /**
     * The publish's source line is recorded on its ledger row.
     */
    @Test
    void publishRecordsItsSourceLineOnTheLedgerRow() {
        // given a tracked library with a seeded baseline
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);

        // when a publish from line A is stamped
        stamper.stampPublish(dataStore, new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)).onLine("lineA"),
                LIB, "1.0.1", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the ledger row carries line A
        assertEquals("lineA", dataStore.readLibraryPublishes(LIB).get(0).getSourceLine());
    }

    /**
     * A reader with no path-based line (Git) records the publishing workspace's branch as the
     * line - the workspace identity's branch, not the reader's own branch name.
     */
    @Test
    void publishFallsBackToThePublishingBranchWhenTheReaderHasNoPathBasedLine() {
        // given a tracked library with a seeded baseline
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);

        // when a reader with no line of its own stamps a publish from a workspace on "main"
        stamper.stampPublish(dataStore, new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)),
                LIB, "1.0.1", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "main", null);

        // then the ledger row carries the publishing branch
        assertEquals("main", dataStore.readLibraryPublishes(LIB).get(0).getSourceLine());
    }

    /**
     * A schema following another line is stamped like any other. Whether its consumer's jar
     * contains this line's changes is decided at the drain, which discards the batch when the
     * consumer still holds a build from the line it follows and switches line when it does not -
     * the pending batch is what makes a consumer that moved to this line notice it.
     */
    @Test
    void publishFromAnotherLineIsStampedForTheDrainToJudge() {
        // given a tracked library that follows line A
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        lib.setFollowedLine("lineA");
        dataStore.persistTrackedLibrary(lib);

        // when a publish from line B with a change to a tracked file is stamped
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)).onLine("lineB"),
                LIB, "2.0", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the ledger row carries line B and the stamp is pending
        assertEquals(PublishStampResult.Outcome.STAMPED, result.getOutcome());
        assertEquals(1L, result.getPublishSeq());
        assertEquals("lineB", dataStore.readLibraryPublishes(LIB).get(0).getSourceLine());
        assertEquals(1, dataStore.readPendingLibraryImpactedMethods(LIB).size());
        assertEquals(Collections.singleton(METHOD_LIB),
                dataStore.readPendingLibraryImpactedMethods(LIB).get(0).getSourceMethodIds());
    }

    /**
     * Until a schema's line is established it receives every line's stamps.
     */
    @Test
    void publishStampsASchemaThatFollowsNoLineYet() {
        // given a tracked library with a baseline and no followed line
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);

        // when a publish from line B is stamped
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-2", diffFor(LIB_FILE_KEY)).onLine("lineB"),
                LIB, "2.0", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the impacted method is stamped
        assertEquals(PublishStampResult.Outcome.STAMPED, result.getOutcome());
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
    }

    /**
     * "Since the previous publish" is measured from the previous publish on the SAME line. A
     * publish from another line in between must not hide this line's earlier edits: the file
     * changed since line A's last publish (c1) though not since line B's (c2).
     */
    @Test
    void previousPublishIsScopedToThePublishingLine() {
        // given line A published at c1, then line B published at c2, into a schema with no line
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("baseline-1");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.0", "c1", "lineA");
        persistPublishOnLine("9.0", "c2", "lineB");
        Map<String, Set<SourceFileDiffContext>> diffsByBase = new HashMap<>();
        diffsByBase.put("baseline-1", Collections.singleton(diffFor(LIB_FILE_KEY)));
        diffsByBase.put("c1", Collections.singleton(diffFor(LIB_FILE_KEY)));
        diffsByBase.put("c2", Collections.<SourceFileDiffContext>emptySet());

        // when line A publishes again
        PublishStampResult result = stamper.stampPublish(dataStore,
                new StubVCSReader("head-3", Collections.<SourceFileDiffContext>emptySet(), diffsByBase).onLine("lineA"),
                LIB, "1.1", null, StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then the method changed since line A's previous publish is stamped
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
    }

    /**
     * A baseline build published from another line - the previous release's own release branch -
     * is diffed against this publish by location. The commit diff sees nothing it can use (on
     * Perforce every file on a new release branch reads as added), so only the location diff
     * finds the changed method.
     */
    @Test
    void baselineBuildFromAnotherLineIsDiffedByLocation() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c140");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.4.0", "c140", "//libA/releases/1.4.0/src");
        StubVCSReader reader = new StubVCSReader("c141", Collections.<SourceFileDiffContext>emptySet(),
                Collections.<String, Set<SourceFileDiffContext>>emptyMap())
                .onLine("//libA/releases/1.4.1/src")
                .fromLine("//libA/releases/1.4.0/src", Collections.singleton(diffFor(LIB_FILE_KEY)));

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertEquals(Collections.singletonList("//libA/releases/1.4.0/src@c140"), reader.getRequestedBaseLines());
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertEquals("c140", dataStore.readLibraryPublishes(LIB).get(1).getStampBaselineCommit());
    }

    /**
     * A baseline build on the publishing line whose commit predates the line's source - a release
     * published just before its release branch was created, then hotfixed on that branch - is
     * diffed from where the source begins, and the "before" content is read there. Diffed from the
     * baseline commit itself, every file would read as added and nothing would be stamped.
     */
    @Test
    void sameLineBaselineThatPredatesItsSourceIsDiffedFromWhereTheSourceBegins() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c62");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.4.10", "c62", "lineR");
        Map<String, Set<SourceFileDiffContext>> diffsByBase = new HashMap<>();
        diffsByBase.put("c63", Collections.singleton(diffFor(LIB_FILE_KEY)));
        StubVCSReader reader = new StubVCSReader("c66", Collections.<SourceFileDiffContext>emptySet(), diffsByBase)
                .onLine("lineR")
                .withSourceBeginningAt("c62", "c63");

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.10", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertEquals(Collections.singletonList("c63"), reader.getContentBases());
    }

    /**
     * A baseline build on the publishing line is diffed from its commit, as before.
     */
    @Test
    void baselineBuildOnThePublishingLineIsDiffedFromItsCommit() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c1");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.0", "c1", "lineA");
        StubVCSReader reader = new StubVCSReader("c2", diffFor(LIB_FILE_KEY)).onLine("lineA");

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertTrue(reader.getRequestedBaseLines().isEmpty());
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertEquals("c1", dataStore.readLibraryPublishes(LIB).get(1).getStampBaselineCommit());
    }

    /**
     * When two builds were published at the baseline commit, the one on the publishing line names
     * where the baseline's source lived, so no location diff is needed.
     */
    @Test
    void baselineBuildOnThePublishingLineIsPreferredAtASharedCommit() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c1");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.0", "c1", "lineA");
        persistPublishOnLine("2.0", "c1", "lineB");
        StubVCSReader reader = new StubVCSReader("c2", diffFor(LIB_FILE_KEY)).onLine("lineA");

        // when
        stamper.stampPublish(dataStore, reader, LIB, "1.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertTrue(reader.getRequestedBaseLines().isEmpty());
    }

    /**
     * A baseline with no build published at its commit (taken from a consumer's sealed commit)
     * says nothing about where its source lived, so the diff runs from the commit.
     */
    @Test
    void baselineWithNoPublishedBuildIsDiffedFromItsCommit() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("sealed-1");
        dataStore.persistTrackedLibrary(lib);
        StubVCSReader reader = new StubVCSReader("c2", diffFor(LIB_FILE_KEY)).onLine("lineA");

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertTrue(reader.getRequestedBaseLines().isEmpty());
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertNull(dataStore.readLibraryPublishes(LIB).get(0).getStampBaselineCommit());
    }

    /**
     * When the reader cannot pair the baseline build's location with the current one, the diff
     * falls back to the commit diff.
     */
    @Test
    void unpairableLocationsFallBackToTheCommitDiff() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c140");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.4.0", "c140", "//libA/releases/1.4.0/src");
        StubVCSReader reader = new StubVCSReader("c141", diffFor(LIB_FILE_KEY))
                .onLine("//libA/releases/1.4.1/src")
                .fromLine("//libA/releases/1.4.0/src", null);

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertEquals(1, reader.getRequestedBaseLines().size());
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertNull(dataStore.readLibraryPublishes(LIB).get(1).getStampBaselineCommit());
    }

    /**
     * A release whose source matches the baseline build's records an empty stamp that is still
     * complete: the consumer can take it on a line switch and select nothing.
     */
    @Test
    void identicalReleaseRecordsACompleteEmptyStamp() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c140");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.4.0", "c140", "//libA/releases/1.4.0/src");
        StubVCSReader reader = new StubVCSReader("c141", diffFor(LIB_FILE_KEY))
                .onLine("//libA/releases/1.4.1/src")
                .fromLine("//libA/releases/1.4.0/src", Collections.<SourceFileDiffContext>emptySet());

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertTrue(result.getStampedMethodIds().isEmpty());
        assertTrue(dataStore.readPendingLibraryImpactedMethods(LIB).isEmpty());
        assertEquals("c140", dataStore.readLibraryPublishes(LIB).get(1).getStampBaselineCommit());
    }

    /**
     * A ledger row written before source lines were recorded does not count as the previous
     * publish on a known line: a fresh release line would otherwise always fall back to that row,
     * trim its stamp against it and never record a complete stamp.
     */
    @Test
    void publishWithNoRecordedLineIsNotThePreviousPublishOnAKnownLine() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c140");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.0", "c100", null);
        persistPublishOnLine("1.4.0", "c140", "//libA/releases/1.4.0/src");
        StubVCSReader reader = new StubVCSReader("c141", diffFor(LIB_FILE_KEY))
                .onLine("//libA/releases/1.4.1/src")
                .fromLine("//libA/releases/1.4.0/src", Collections.singleton(diffFor(LIB_FILE_KEY)));

        // when
        PublishStampResult result = stamper.stampPublish(dataStore, reader, LIB, "1.4.1", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertEquals(Collections.singleton(METHOD_LIB), result.getStampedMethodIds());
        assertEquals("c140", dataStore.readLibraryPublishes(LIB).get(2).getStampBaselineCommit());
    }

    /**
     * A stamp trimmed by Diff 2 (a previous publish on the line after the baseline) leaves out
     * changes an earlier stamp carries, so it is not complete against the baseline.
     */
    @Test
    void stampTrimmedSinceAPreviousPublishIsNotComplete() {
        // given
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", LIB_SRC_DIR);
        lib.setMappingBaselineCommit("c1");
        dataStore.persistTrackedLibrary(lib);
        persistPublishOnLine("1.0", "c1", "lineA");
        persistPublishOnLine("1.1", "c2", "lineA");
        StubVCSReader reader = new StubVCSReader("c3", diffFor(LIB_FILE_KEY)).onLine("lineA");

        // when
        stamper.stampPublish(dataStore, reader, LIB, "1.2", null,
                StaticTestSelectionConfig.EMPTY, Collections.<String>emptyList(), "test", null);

        // then
        assertNull(dataStore.readLibraryPublishes(LIB).get(2).getStampBaselineCommit());
    }

    /**
     * Persist a stampless ledger row at a commit on a line.
     *
     * @param version the published version
     * @param commit the publish commit
     * @param line the source line
     */
    private void persistPublishOnLine(String version, String commit, String line) {
        LibraryPublish publish = new LibraryPublish(LIB, version, null, commit, 1L);
        publish.setSourceLine(line);
        dataStore.persistLibraryPublish(publish, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());
    }

    /**
     * Stub reader returning a diff set per requested base commit and, on content load, supplying
     * original/changed content that differs on line 5 - inside the seeded methods' 2-8 range - so
     * method-impact analysis yields the tracked method for each diffed file. The varargs
     * constructor returns the same diffs for any base (Diff 1 and Diff 2 see the same change); the
     * map constructor lets a test return different diffs for the baseline (Diff 1) than for the
     * previous-publish commit (Diff 2), which is how the dedup filter is exercised.
     */
    private static final class StubVCSReader implements VCSReader {
        private final String headCommit;
        private final Set<SourceFileDiffContext> defaultDiffs;
        private final Map<String, Set<SourceFileDiffContext>> diffsByBase;
        private final Map<String, Set<String>> changedFilePathsByBase;
        private Map<String, FileContentPair> fileContents = Collections.emptyMap();
        private String fileContentsBase;
        private final List<List<String>> requestedSourceDirs = new ArrayList<>();
        private final Map<String, String> sourceCommitByCommit = new HashMap<>();
        private final List<String> contentBases = new ArrayList<>();
        private String sourceLine;
        private final Map<String, Set<SourceFileDiffContext>> diffsByBaseLine = new HashMap<>();
        private final List<String> requestedBaseLines = new ArrayList<>();
        private String moduleLocation;
        private Set<String> relocatedWindow;
        private Map<String, FileContentPair> relocatedContents;
        private final List<String> requestedRelocations = new ArrayList<>();
        private final List<Set<String>> requestedOtherTrees = new ArrayList<>();

        StubVCSReader(String headCommit, SourceFileDiffContext... diffs) {
            this(headCommit, new HashSet<>(Arrays.asList(diffs)), Collections.emptyMap(), Collections.emptyMap());
        }

        StubVCSReader(String headCommit, Set<SourceFileDiffContext> defaultDiffs,
                      Map<String, Set<SourceFileDiffContext>> diffsByBase) {
            this(headCommit, defaultDiffs, diffsByBase, Collections.emptyMap());
        }

        /**
         * Build a stub whose {@link #getChangedFilePaths} answers per requested base commit from
         * {@code changedFilePathsByBase}, defaulting to an empty set for any commit not present -
         * for exercising forced-selection evaluation, which is scoped to the since-previous-publish
         * diff and so must be able to differ between successive publishes in the same test.
         *
         * @param headCommit the commit {@link #getHeadCommit()} returns.
         * @param defaultDiffs the diff set {@link #getDiffFiles} returns for any base not in {@code diffsByBase}.
         * @param diffsByBase the diff set {@link #getDiffFiles} returns per requested base commit.
         * @param changedFilePathsByBase the repo-relative paths {@link #getChangedFilePaths} returns
         *                                per requested base commit; a commit absent from the map
         *                                yields an empty set, matching a real "nothing changed" diff.
         */
        StubVCSReader(String headCommit, Set<SourceFileDiffContext> defaultDiffs,
                      Map<String, Set<SourceFileDiffContext>> diffsByBase,
                      Map<String, Set<String>> changedFilePathsByBase) {
            this.headCommit = headCommit;
            this.defaultDiffs = defaultDiffs;
            this.diffsByBase = diffsByBase;
            this.changedFilePathsByBase = changedFilePathsByBase;
        }

        /**
         * Make this stub a reader with a path-based line, as Perforce is.
         *
         * @param sourceLine the line {@link #getSourceLine} reports
         * @return this stub, for chaining
         */
        StubVCSReader onLine(String sourceLine) {
            this.sourceLine = sourceLine;
            return this;
        }

        /**
         * Report the configured path-based line, or the workspace branch when none was set (the
         * interface default, as Git behaves).
         *
         * @param sourceDirs unused
         * @param workspaceBranch the publishing workspace's branch
         * @return the configured line, or the workspace branch
         */
        @Override
        public String getSourceLine(List<String> sourceDirs, String workspaceBranch) {
            return sourceLine != null ? sourceLine : workspaceBranch;
        }

        /**
         * Answer {@link #getDiffFilesFromLine} for a baseline line with the given diffs; null
         * stands for locations the reader cannot pair.
         *
         * @param baseLine the baseline build's line
         * @param diffs the diffs to return, or null
         * @return this stub, for chaining
         */
        StubVCSReader fromLine(String baseLine, Set<SourceFileDiffContext> diffs) {
            diffsByBaseLine.put(baseLine, diffs);
            return this;
        }

        /**
         * Return the diffs configured for the baseline line, recording the line and commit asked
         * for; a line with nothing configured gets the ordinary diff, as the interface default does.
         *
         * @param baseLine the baseline build's line, recorded
         * @param baseCommit the baseline commit, recorded
         * @param sourceFilesDirs the source dirs requested
         * @return the configured diffs, null for unpairable, or the ordinary diff
         */
        @Override
        public Set<SourceFileDiffContext> getDiffFilesFromLine(String baseLine, String baseCommit,
                                                               List<String> sourceFilesDirs) {
            requestedBaseLines.add(baseLine + "@" + baseCommit);
            if (diffsByBaseLine.containsKey(baseLine)) {
                return diffsByBaseLine.get(baseLine);
            }
            return getDiffFiles(baseCommit, sourceFilesDirs, Collections.<String>emptyList(), false);
        }

        /**
         * Return each {@link #getDiffFilesFromLine} request as {@code line@commit}, in call order.
         *
         * @return the requested baseline lines and commits
         */
        List<String> getRequestedBaseLines() {
            return requestedBaseLines;
        }

        /**
         * Report the given location for the publishing module directory.
         *
         * @param location the module location, as a depot path
         * @return this stub
         */
        StubVCSReader atModuleLocation(String location) {
            this.moduleLocation = location;
            return this;
        }

        /**
         * Answer the relocated window and the relocated content loads; null stands for trees the
         * reader cannot compare or read across.
         *
         * @param window the window to return for any relocation
         * @param contents the content to return per path for any relocation
         * @return this stub
         */
        StubVCSReader relocating(Set<String> window, Map<String, FileContentPair> contents) {
            this.relocatedWindow = window;
            this.relocatedContents = contents;
            return this;
        }

        /**
         * The relocations the window was asked for, as {@code baseTree@commit->currentTree}.
         *
         * @return the requested relocations, in order
         */
        List<String> getRequestedRelocations() {
            return requestedRelocations;
        }

        /**
         * The other trees named on each relocation request, in order.
         *
         * @return the other trees per request
         */
        List<Set<String>> getRequestedOtherTrees() {
            return requestedOtherTrees;
        }

        /**
         * Return the configured module location.
         *
         * @param moduleDir unused
         * @return the configured location, or null
         */
        @Override
        public String getModuleLocation(String moduleDir) {
            return moduleLocation;
        }

        /**
         * Record the relocation asked for and return the configured window.
         *
         * @param rangePaths unused
         * @param baseLocation the base tree
         * @param baseCommit the base commit
         * @param currentLocation the current tree
         * @param otherLocations the other trees, recorded for {@link #getRequestedOtherTrees}
         * @return the configured window, or null
         */
        @Override
        public Set<String> relocateChangedFilePaths(Set<String> rangePaths, String baseLocation, String baseCommit,
                                                    String currentLocation, Set<String> otherLocations) {
            requestedRelocations.add(baseLocation + "@" + baseCommit + "->" + currentLocation);
            requestedOtherTrees.add(otherLocations);
            return relocatedWindow;
        }

        /**
         * Return the configured relocated content for each requested path.
         *
         * @param paths the requested paths
         * @param baseLocation unused
         * @param baseCommit unused
         * @param currentLocation unused
         * @return the content per path, or null when no relocated content is configured
         */
        @Override
        public Map<String, FileContentPair> loadFileContentsFromLocation(Set<String> paths, String baseLocation,
                                                                         String baseCommit, String currentLocation) {
            if (relocatedContents == null) {
                return null;
            }
            Map<String, FileContentPair> loaded = new HashMap<>();
            for (String path : paths) {
                loaded.put(path, relocatedContents.containsKey(path)
                        ? relocatedContents.get(path) : new FileContentPair(null, null));
            }
            return loaded;
        }

        @Override public String getBranchName() { return "test"; }
        @Override public String getHeadCommit() { return headCommit; }
        @Override public boolean isHeadBehind(String commit) { return false; }

        /**
         * Return the diff set configured for the requested base, recording the source dirs the
         * diff was restricted to.
         *
         * @param baseChangeNum the diff base commit.
         * @param sourceFilesDirs the source dirs requested, recorded.
         * @param testFilesDirs unused.
         * @param checkLocalChanges unused.
         * @return the diffs configured for {@code baseChangeNum}, or the default diffs.
         */
        @Override
        public Set<SourceFileDiffContext> getDiffFiles(String baseChangeNum, List<String> sourceFilesDirs,
                                                       List<String> testFilesDirs, boolean checkLocalChanges) {
            requestedSourceDirs.add(new ArrayList<>(sourceFilesDirs));
            return diffsByBase.getOrDefault(baseChangeNum, defaultDiffs);
        }

        /**
         * Return the source dirs passed to each {@link #getDiffFiles} call, in call order.
         *
         * @return the requested source dirs per diff call.
         */
        List<List<String>> getRequestedSourceDirs() {
            return requestedSourceDirs;
        }

        /**
         * Make the source begin at a later commit than a diff asks to start from, as a Perforce
         * release branch created just after the build published from it does.
         *
         * @param commit the commit a diff asks to start from
         * @param sourceCommit the commit the source begins at
         * @return this stub, for chaining
         */
        StubVCSReader withSourceBeginningAt(String commit, String sourceCommit) {
            sourceCommitByCommit.put(commit, sourceCommit);
            return this;
        }

        /**
         * Return where the source begins for the commit, as configured; unconfigured commits are
         * returned unchanged, as the interface default does.
         *
         * @param commit the commit a diff asks to start from
         * @param sourceDirs unused
         * @return the configured commit, or {@code commit}
         */
        @Override
        public String resolveSourceCommit(String commit, List<String> sourceDirs) {
            return sourceCommitByCommit.getOrDefault(commit, commit);
        }

        /**
         * Return the base commit of each {@link #loadContentForDiffs} call, in call order.
         *
         * @return the requested content bases
         */
        List<String> getContentBases() {
            return contentBases;
        }

        @Override
        public void loadContentForDiffs(Collection<SourceFileDiffContext> diffsToLoad, String baseChangeNum,
                                        boolean checkLocalChanges) {
            contentBases.add(baseChangeNum);
            String original = "l1\nl2\nl3\nl4\nl5-old\nl6\nl7\nl8\nl9\nl10\n";
            String changed = "l1\nl2\nl3\nl4\nl5-new\nl6\nl7\nl8\nl9\nl10\n";
            for (SourceFileDiffContext diff : diffsToLoad) {
                diff.setSourceContentOriginal(original);
                diff.setSourceContentNew(changed);
            }
        }

        @Override
        public Set<String> getChangedFilePaths(String baseChangeNum, boolean checkLocalChanges) {
            return changedFilePathsByBase.getOrDefault(baseChangeNum, Collections.<String>emptySet());
        }

        /**
         * Serve the before / after content of files by path, for POM-aware rules.
         *
         * @param contents the content by repo-relative path.
         * @return this reader.
         */
        StubVCSReader withFileContents(Map<String, FileContentPair> contents) {
            this.fileContents = contents;
            return this;
        }

        /**
         * Serve the configured content for the requested paths and record the diff baseline.
         *
         * @param paths the requested paths.
         * @param baseChangeNum the diff baseline, recorded.
         * @param checkLocalChanges unused.
         * @return the configured content of each requested path (absent paths have none).
         */
        @Override
        public Map<String, FileContentPair> loadFileContents(final Set<String> paths, final String baseChangeNum,
                                                             final boolean checkLocalChanges) {
            fileContentsBase = baseChangeNum;
            Map<String, FileContentPair> loaded = new HashMap<>();
            for (String path : paths) {
                loaded.put(path, fileContents.containsKey(path) ? fileContents.get(path) : new FileContentPair(null, null));
            }
            return loaded;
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

        @Override public void close() { }
    }
}
