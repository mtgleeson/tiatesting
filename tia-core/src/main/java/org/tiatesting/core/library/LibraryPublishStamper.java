package org.tiatesting.core.library;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.diff.diffanalyze.FileImpactAnalyzer;
import org.tiatesting.core.diff.diffanalyze.MethodImpactAnalyzer;
import org.tiatesting.core.model.LibraryPublish;
import org.tiatesting.core.model.MethodImpactTracker;
import org.tiatesting.core.model.PendingLibraryForcedSelection;
import org.tiatesting.core.model.TrackedLibrary;
import org.tiatesting.core.persistence.DataStore;
import org.tiatesting.core.sourcefile.SourceFilenameUtil;
import org.tiatesting.core.staticselection.FiredStaticRule;
import org.tiatesting.core.staticselection.StaticTestSelectionConfig;
import org.tiatesting.core.staticselection.StaticTestSelectionResolver;
import org.tiatesting.core.staticselection.StaticTestSelectionRule;
import org.tiatesting.core.staticselection.pom.PomChangeAnalyzer;
import org.tiatesting.core.staticselection.pom.PomChangeClassifier;
import org.tiatesting.core.vcs.VCSReader;

import java.io.File;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Producer side of publish-time library stamping: invoked from the library module's build when an
 * artifact is published (Maven install/deploy, Gradle publish), it records the published build in
 * the publish ledger and stamps the source methods impacted since the library's mapping baseline -
 * all at the one moment the version and jar content are unambiguous facts. The consumer's drain
 * later resolves the artifact it holds to a ledger row and runs the tests covering every stamp at
 * or below that row's sequence. See the publish-stamp-task section of the library publish-time stamping chapter in {@code WIKI.md}.
 *
 * <p>The impacted-method analysis uses two diffs with distinct jobs. Diff 1 identifies the
 * methods: it diffs the library's source dirs from the library's {@code mapping_baseline_commit}
 * to HEAD - not from the previous publish - so the diff's original-side line coordinates exactly
 * match the tracked method ranges in the mapping and the intersection yields exact method ids. It
 * runs on every publish and is always method-precise (it is cumulative: it re-reports every method
 * that differs from the baseline). Diff 2 is a dedup filter: it diffs from the previous publish's
 * commit to HEAD purely to answer, per file, "did this file change at all since the last publish?"
 * Its hunks are never mapped to methods - the previous-publish coordinates do not align with the
 * baseline-based mapping ranges, so it can only be trusted at file level.
 *
 * <p>The stamp recorded is the method ids from Diff 1 restricted to files that changed since the
 * previous publish (Diff 2). A publish that introduces no new source change (a version-only
 * release, or a re-publish of the same commit) therefore records an empty stamp rather than
 * re-stamping methods already pending from an earlier publish - which would otherwise re-run
 * already-covered tests once a consumer resolves that later build. The filter never drops a
 * genuinely new change (a method is always stamped at the publish whose diff touches its file);
 * it only over-retains an already-stamped method that shares a file with a newly-changed one,
 * costing at worst one extra run of already-green tests. The first publish in each baseline
 * window (the seed, and the first publish after a consumer drain advances the baseline) has its
 * previous publish equal to the baseline, so the filter is a no-op and that publish is fully
 * precise. See the publish-stamp-task and mapping-baseline sections of the library publish-time
 * stamping chapter in {@code WIKI.md}.
 */
public class LibraryPublishStamper {

    private static final Logger log = LoggerFactory.getLogger(LibraryPublishStamper.class);

    private final FileImpactAnalyzer fileImpactAnalyzer = new FileImpactAnalyzer(new MethodImpactAnalyzer());

    /**
     * Record a published library build: write its ledger row (assigning the next per-library
     * sequence) and, in the same transaction, stamp the source methods impacted since the
     * library's mapping baseline.
     *
     * <p>Outcomes:
     * <ul>
     *   <li>{@code SKIPPED_NOT_TRACKED} - the coordinate has no {@code tia_library} row (never
     *       reconciled); nothing is written.</li>
     *   <li>{@code SEEDED} - first publish for the library (no mapping baseline yet): the ledger
     *       row is written, nothing is stamped, and the baseline is seeded to HEAD so stamping
     *       starts from the next publish. Stamping the library's entire history would be wrong.</li>
     *   <li>{@code STAMPED} - the ledger row and the impacted-method stamp are written atomically.
     *       An empty diff still writes the ledger row (the publish happened and must be resolvable
     *       by the consumer's drain lookup) with no stamp rows.</li>
     * </ul>
     *
     * <p>The stamp is written whichever source line the schema follows. The publisher cannot know
     * whether a consumer still takes its builds from the line it follows; the consumer's drain
     * can, because it identifies the jar it holds. A batch from another line is discarded there
     * unrun while the consumer stays on its line. If the consumer has taken a build from this line,
     * the pending batch makes the drain identify the held build and so notice the move, without
     * waiting for the line it left to publish again. See the
     * source-lines section of the library publish-time stamping chapter in {@code WIKI.md}.
     *
     * @param dataStore the shared Tia data store (tracked libraries, mapping reads, ledger writes).
     * @param vcsReader the VCS reader for the repository (library and consumer share one repo).
     * @param groupArtifact the {@code groupId:artifactId} of the library being published.
     * @param publishedVersion the exact version being published (e.g. {@code 0.1.1-SNAPSHOT}).
     * @param jarFilePath path to the built artifact to content-hash, or null when unavailable
     *                    (the ledger row is still written, with a null hash).
     * @param staticConfig the library's own static test selection rules, evaluated against the
     *                     files it changed since its previous publish; pass
     *                     {@link StaticTestSelectionConfig#EMPTY} when the library configures none.
     * @param publishingSourceDirs the source roots of the library module being published, as they
     *                             exist in the publishing build's own workspace. These drive the
     *                             publish-time diffs in preference to the tracked library's recorded
     *                             source dirs, which are absolute paths from the consumer's workspace
     *                             and need not exist (or be mapped in the VCS client) on the
     *                             publishing machine. The tracked row is not modified - the consumer
     *                             still needs its own paths. Pass an empty list to fall back to the
     *                             tracked library's recorded dirs.
     * @param publishingBranch the branch the publishing workspace identifies as (its workspace
     *                         identity's branch), or null when unknown. It is the source line on a
     *                         VCS where a branch is the line; a VCS with a path-based line ignores it.
     * @param publishingModuleDir the absolute directory of the library module being published, or
     *                            null when unknown. Its VCS location is recorded on the ledger row
     *                            as the module root.
     * @return the outcome, the assigned publish sequence (0 when skipped), the stamped method ids
     *         and any forced-selection batches recorded from the library's static rules.
     */
    public PublishStampResult stampPublish(DataStore dataStore, VCSReader vcsReader, String groupArtifact,
                                           String publishedVersion, String jarFilePath,
                                           final StaticTestSelectionConfig staticConfig,
                                           final List<String> publishingSourceDirs,
                                           final String publishingBranch,
                                           final String publishingModuleDir) {
        Map<String, TrackedLibrary> trackedLibraries = dataStore.readTrackedLibraries();
        TrackedLibrary tracked = trackedLibraries.get(groupArtifact);
        if (tracked == null) {
            log.warn("Library '{}' is not tracked (no tia_library row) - skipping publish stamp.", groupArtifact);
            return new PublishStampResult(PublishStampResult.Outcome.SKIPPED_NOT_TRACKED, 0, Collections.emptySet(),
                    Collections.<PendingLibraryForcedSelection>emptyList());
        }

        String jarHash = jarFilePath != null
                ? LibraryJarHasher.computeSha256Hash(new File(jarFilePath)) : null;
        String headCommit = vcsReader.getHeadCommit();
        String sourceLine = vcsReader.getSourceLine(
                resolveLibrarySourceDirs(tracked, publishingSourceDirs), publishingBranch);
        if (sourceLine == null) {
            log.warn("Could not identify the source line of library '{}' - recording this publish with no line, "
                    + "which every consumer schema treats as its own.", groupArtifact);
        }
        LibraryPublish publish = new LibraryPublish(groupArtifact, publishedVersion, jarHash,
                headCommit, System.currentTimeMillis());
        publish.setSourceLine(sourceLine);
        publish.setModuleRoot(publishingModuleDir != null ? vcsReader.getModuleLocation(publishingModuleDir) : null);

        if (tracked.getMappingBaselineCommit() == null) {
            long seq = dataStore.persistLibraryPublish(publish, Collections.emptySet(),
                    Collections.<PendingLibraryForcedSelection>emptyList());
            tracked.setMappingBaselineCommit(headCommit);
            dataStore.persistTrackedLibrary(tracked);
            log.info("First publish for library '{}' - ledger seeded at seq {} (version '{}'), baseline commit set to {}; nothing stamped.",
                    groupArtifact, seq, publishedVersion, headCommit);
            return new PublishStampResult(PublishStampResult.Outcome.SEEDED, seq, Collections.emptySet(),
                    Collections.<PendingLibraryForcedSelection>emptyList());
        }

        List<LibraryPublish> ledger = dataStore.readLibraryPublishes(groupArtifact);
        LibraryPublish previousPublish = findPreviousPublishOnLine(ledger, sourceLine);
        String previousPublishCommit = previousPublish != null
                ? previousPublish.getCommitValue() : tracked.getMappingBaselineCommit();
        LibraryPublish baselinePublish = findBaselinePublish(ledger, tracked.getMappingBaselineCommit(), sourceLine);
        ImpactedMethods impacted = findImpactedMethodsSinceBaseline(dataStore, vcsReader, tracked,
                previousPublishCommit, publishingSourceDirs, sourceLine, baselinePublish);
        Set<Integer> impactedMethods = impacted.methodIds;
        if (impacted.complete) {
            publish.setStampBaselineCommit(tracked.getMappingBaselineCommit());
        }
        VCSReader ruleReader = previousPublish == null
                ? readerForFirstPublishOnLine(vcsReader, tracked, publish, sourceLine, baselinePublish, ledger)
                : vcsReader;
        List<PendingLibraryForcedSelection> forcedSelections = evaluateForcedSelections(
                ruleReader, tracked, previousPublishCommit, publishedVersion, staticConfig, trackedLibraries.keySet());
        long seq = dataStore.persistLibraryPublish(publish, impactedMethods, forcedSelections);
        log.info("Stamped publish of library '{}' version '{}' at seq {} with {} impacted methods and {} forced-selection rule(s).",
                groupArtifact, publishedVersion, seq, impactedMethods.size(), forcedSelections.size());
        return new PublishStampResult(PublishStampResult.Outcome.STAMPED, seq, impactedMethods, forcedSelections);
    }

    /**
     * Find the library's most recent publish on the publishing line - the "from" side of the dedup
     * filter's Diff 2 and of the static rules' window. Publishes from other lines are skipped:
     * measuring "since the previous publish" from another line's publish would filter out this
     * line's own earlier edits. When the line has no earlier publish the caller measures from the
     * mapping baseline, which makes the filter a no-op.
     *
     * <p>When the publishing line is known, rows with no recorded line (written before lines were
     * recorded) are skipped too. Otherwise every new line - each versioned release branch - would
     * fall back to such a row, be trimmed against it and never record a complete stamp. Skipping
     * one can only make the stamp larger, since Diff 2 only removes methods.
     *
     * @param ledger the library's publish ledger in this schema, in sequence order.
     * @param sourceLine the publishing line, or null when unknown (then every row matches).
     * @return the previous same-line publish, or null when the line has none.
     */
    private static LibraryPublish findPreviousPublishOnLine(List<LibraryPublish> ledger, String sourceLine) {
        for (int i = ledger.size() - 1; i >= 0; i--) {
            String rowLine = ledger.get(i).getSourceLine();
            if (sourceLine != null && rowLine == null) {
                continue;
            }
            if (SourceLines.matches(rowLine, sourceLine)) {
                return ledger.get(i);
            }
        }
        return null;
    }

    /**
     * Choose the reader the static rules of a line's first publish are evaluated through. Their
     * window is measured from the mapping baseline; when the baseline build was published from
     * another tree - the previous release's own release branch - the commit range would list every
     * file this release was created with. Given both builds' module roots, the window is instead
     * measured across the relocation (see {@link RelocatedPublishVCSReader}), leaving out changes
     * under the trees of the library's other ledger builds - another release created after the
     * baseline, when a consumer skipped it. Otherwise the reader is used as it is.
     *
     * @param vcsReader the publish's reader
     * @param tracked the tracked library, whose mapping baseline the window starts at
     * @param publish the publish being stamped, carrying its source line and module root
     * @param sourceLine the publishing line, or null when unknown
     * @param baselinePublish the baseline build's ledger row, or null when unknown
     * @param ledger the library's publish ledger in this schema, whose module roots name its trees
     * @return the reader to evaluate the static rules through
     */
    private static VCSReader readerForFirstPublishOnLine(VCSReader vcsReader, TrackedLibrary tracked,
                                                         LibraryPublish publish, String sourceLine,
                                                         LibraryPublish baselinePublish,
                                                         List<LibraryPublish> ledger) {
        if (baselinePublish == null || sourceLine == null || baselinePublish.getSourceLine() == null
                || baselinePublish.getSourceLine().equals(sourceLine)) {
            return vcsReader;
        }
        Relocation relocation = Relocation.between(baselinePublish.getModuleRoot(), publish.getModuleRoot());
        if (relocation == null) {
            return vcsReader;
        }
        log.info("Library '{}' was published from {}; its static rules see what changed since the baseline build "
                + "(seq {}) by comparing the two trees.", tracked.getGroupArtifact(), relocation,
                baselinePublish.getPublishSeq());
        List<String> moduleRoots = new ArrayList<>(ledger.size());
        for (LibraryPublish row : ledger) {
            moduleRoots.add(row.getModuleRoot());
        }
        return new RelocatedPublishVCSReader(vcsReader, relocation, tracked.getMappingBaselineCommit(),
                Relocation.treesOfOtherBuilds(moduleRoots, publish.getModuleRoot()));
    }

    /**
     * Find the ledger row of the build the mapping baseline was published at, so Diff 1 knows where
     * the baseline's source lived. Several rows can share a commit (two lines published from one
     * changelist, or a re-publish); a row on the publishing line is preferred, then the highest
     * sequence.
     *
     * @param ledger the library's publish ledger in this schema, in sequence order.
     * @param baselineCommit the library's mapping baseline commit.
     * @param sourceLine the publishing line, or null when unknown.
     * @return the baseline build's ledger row, or null when no publish was made at the baseline
     *         commit (a baseline taken from a consumer's sealed commit, for example).
     */
    private static LibraryPublish findBaselinePublish(List<LibraryPublish> ledger, String baselineCommit,
                                              String sourceLine) {
        LibraryPublish found = null;
        for (int i = ledger.size() - 1; i >= 0; i--) {
            LibraryPublish row = ledger.get(i);
            if (baselineCommit == null || !baselineCommit.equals(row.getCommitValue())) {
                continue;
            }
            if (sourceLine != null && sourceLine.equals(row.getSourceLine())) {
                return row;
            }
            if (found == null) {
                found = row;
            }
        }
        return found;
    }

    /**
     * Run Diff 1, from the mapping baseline to HEAD. When the baseline build was published from
     * another source line - the previous release's own release branch, for example - the diff
     * compares the two locations' content, since the current location may not have existed at
     * the baseline. Otherwise, or when the VCS cannot pair the two locations, it is the ordinary
     * diff from the baseline commit (see {@link #diffFromBaselineCommit}).
     *
     * @param vcsReader the VCS reader used to diff.
     * @param tracked the tracked library whose baseline drives the diff.
     * @param sourceDirs the directories to diff.
     * @param sourceLine the publishing line, or null when unknown.
     * @param baselinePublish the baseline build's ledger row, or null when unknown.
     * @return the files changed since the baseline without content, whether the diff ran from
     *         the baseline build's known location (same line, or paired by location), and the
     *         commit their "before" content is read at.
     */
    private BaselineDiff diffSinceBaseline(VCSReader vcsReader, TrackedLibrary tracked,
                                           List<String> sourceDirs, String sourceLine,
                                           LibraryPublish baselinePublish) {
        String baseline = tracked.getMappingBaselineCommit();
        String baselineLine = baselinePublish != null ? baselinePublish.getSourceLine() : null;
        boolean lineKnown = baselineLine != null && sourceLine != null;
        if (lineKnown && !baselineLine.equals(sourceLine)) {
            Set<SourceFileDiffContext> diffs = vcsReader.getDiffFilesFromLine(baselineLine, baseline, sourceDirs);
            if (diffs != null) {
                log.info("Library '{}' baseline build (seq {}) was published from source line '{}'; diffed it "
                        + "against line '{}' by location.", tracked.getGroupArtifact(),
                        baselinePublish.getPublishSeq(), baselineLine, sourceLine);
                return new BaselineDiff(diffs, true, baseline);
            }
            log.info("Library '{}' baseline build (seq {}) was published from source line '{}', which cannot be "
                    + "paired with line '{}'; diffing from the baseline commit instead.", tracked.getGroupArtifact(),
                    baselinePublish.getPublishSeq(), baselineLine, sourceLine);
            return diffFromBaselineCommit(vcsReader, tracked, sourceDirs, false);
        }
        return diffFromBaselineCommit(vcsReader, tracked, sourceDirs, lineKnown);
    }

    /**
     * Run Diff 1 as the ordinary diff from the mapping baseline commit. The baseline can be a
     * commit recorded just before the publishing source existed - a release published from the
     * workspace head just before its release branch was created - and then a diff from it reads
     * every file as added, so a later edit to a tracked method stamps nothing. The diff starts
     * where the source begins instead ({@link VCSReader#resolveSourceCommit}); that is the
     * baseline commit itself whenever the source held files there.
     *
     * @param vcsReader the VCS reader used to diff.
     * @param tracked the tracked library whose baseline drives the diff.
     * @param sourceDirs the directories to diff.
     * @param fromKnownLocation whether the baseline build's location is known to be this one.
     * @return the files changed since the baseline without content, and the commit the diff ran from.
     */
    private BaselineDiff diffFromBaselineCommit(VCSReader vcsReader, TrackedLibrary tracked,
                                                List<String> sourceDirs, boolean fromKnownLocation) {
        String baseline = tracked.getMappingBaselineCommit();
        String from = baseline == null ? null : vcsReader.resolveSourceCommit(baseline, sourceDirs);
        if (from != null && !from.equals(baseline)) {
            log.info("Library '{}' source held no file at its mapping baseline {}; diffing from {}, where it begins.",
                    tracked.getGroupArtifact(), baseline, from);
        }
        return new BaselineDiff(vcsReader.getDiffFiles(from, sourceDirs, Collections.emptyList(), false),
                fromKnownLocation, from);
    }

    /**
     * Compute the tracked source methods to stamp for this publish. Runs two diffs (see the
     * publish-stamp-task section of the library publish-time stamping chapter in {@code WIKI.md}):
     * Diff 1, from the mapping baseline to HEAD, identifies the impacted methods precisely (its
     * coordinates align with the mapping ranges); Diff 2, from the previous publish's commit to
     * HEAD, is a file-level filter that keeps only the impacted methods whose file actually changed
     * since the previous publish. The result is method-granular but deduped, so a version-only or
     * same-commit re-publish stamps nothing.
     *
     * @param dataStore the data store for the changed-files-to-tracked-methods read.
     * @param vcsReader the VCS reader used to diff and load file content.
     * @param tracked the tracked library whose baseline and source dirs drive the diff.
     * @param previousPublishCommit the commit of the previous publish, driving the Diff 2 filter.
     * @param publishingSourceDirs the publishing module's own source roots; preferred over the
     *                             tracked library's recorded dirs when non-empty.
     * @param sourceLine the publishing line, or null when unknown.
     * @param baselinePublish the ledger row of the build the mapping baseline was published at, or
     *                        null when unknown; names where the baseline's source lived for Diff 1.
     * @return the impacted tracked method ids (empty when nothing changed since the previous
     *         publish or nothing is tracked), and whether they are complete against the baseline:
     *         Diff 1 ran from the baseline build's known location and Diff 2 trimmed nothing.
     */
    private ImpactedMethods findImpactedMethodsSinceBaseline(DataStore dataStore, VCSReader vcsReader,
                                                          TrackedLibrary tracked, String previousPublishCommit,
                                                          List<String> publishingSourceDirs, String sourceLine,
                                                          LibraryPublish baselinePublish) {
        List<String> sourceDirs = resolveLibrarySourceDirs(tracked, publishingSourceDirs);
        if (sourceDirs.isEmpty()) {
            log.warn("Library '{}' has no source dirs in the publishing build and no source dirs or project dir "
                    + "recorded - cannot diff, stamping nothing.", tracked.getGroupArtifact());
            return new ImpactedMethods(Collections.<Integer>emptySet(), false);
        }

        String baseline = tracked.getMappingBaselineCommit();
        BaselineDiff baselineDiff = diffSinceBaseline(vcsReader, tracked, sourceDirs, sourceLine, baselinePublish);
        boolean complete = baselineDiff.fromKnownLocation
                && (previousPublishCommit == null || previousPublishCommit.equals(baseline));
        List<SourceFileDiffContext> modified = fileImpactAnalyzer
                .groupImpactedTestFiles(baselineDiff.diffs, Collections.emptyList())
                .get(FileImpactAnalyzer.SOURCE_FILE_MODIFIED);
        if (modified.isEmpty()) {
            return new ImpactedMethods(Collections.<Integer>emptySet(), complete);
        }

        modified = restrictToFilesChangedSincePreviousPublish(vcsReader, tracked, previousPublishCommit,
                modified, sourceDirs);
        if (modified.isEmpty()) {
            return new ImpactedMethods(Collections.<Integer>emptySet(), complete);
        }

        Map<String, Map<Integer, MethodImpactTracker>> methodsTrackedByFile =
                loadMethodsTrackedForDiffs(dataStore, modified, sourceDirs);
        List<SourceFileDiffContext> trackedDiffs = filterToTrackedFiles(modified, methodsTrackedByFile, sourceDirs);
        if (trackedDiffs.isEmpty()) {
            return new ImpactedMethods(Collections.<Integer>emptySet(), complete);
        }

        vcsReader.loadContentForDiffs(trackedDiffs, baselineDiff.contentBase, false);
        return new ImpactedMethods(
                fileImpactAnalyzer.getMethodsForFilesChanged(trackedDiffs, methodsTrackedByFile, sourceDirs),
                complete);
    }

    /**
     * Diff 1's changed files, whether it ran from the baseline build's known source location, and
     * the commit the files' "before" content is read at.
     */
    private static final class BaselineDiff {
        private final Set<SourceFileDiffContext> diffs;
        private final boolean fromKnownLocation;
        private final String contentBase;

        /**
         * Hold one Diff 1 result.
         *
         * @param diffs the files changed since the baseline, without content
         * @param fromKnownLocation whether the diff ran from the baseline build's known location
         * @param contentBase the commit the "before" content is read at: the commit the diff ran
         *                    from (a location diff pins its own sides on each file)
         */
        private BaselineDiff(Set<SourceFileDiffContext> diffs, boolean fromKnownLocation, String contentBase) {
            this.diffs = diffs;
            this.fromKnownLocation = fromKnownLocation;
            this.contentBase = contentBase;
        }
    }

    /**
     * The methods a publish stamps, and whether they are complete against the mapping baseline:
     * every tracked method that differs between the baseline build's source and this build's.
     */
    private static final class ImpactedMethods {
        private final Set<Integer> methodIds;
        private final boolean complete;

        /**
         * Hold one publish's impacted methods.
         *
         * @param methodIds the impacted tracked method ids
         * @param complete whether they are complete against the mapping baseline
         */
        private ImpactedMethods(Set<Integer> methodIds, boolean complete) {
            this.methodIds = methodIds;
            this.complete = complete;
        }
    }

    /**
     * Diff 2, the dedup filter: keep only the baseline-diff modified files that also changed since
     * the previous publish's commit. This is deliberately file-granular - the previous-publish-to-HEAD
     * diff's line coordinates do not align with the baseline-based mapping ranges, so it cannot be
     * used to pick out individual methods, only whole files. It never drops a genuinely new change
     * (a file is always in this diff at the publish that edits it); it only removes files that were
     * already stamped by an earlier publish and untouched since. When the previous publish is the
     * baseline itself (the first publish in a baseline window), the filter is skipped entirely, so
     * that publish stamps the full precise baseline diff.
     *
     * @param vcsReader the VCS reader used to run the since-previous-publish diff.
     * @param tracked the tracked library (used for its group:artifact in logging).
     * @param previousPublishCommit the "from" commit of the filter diff.
     * @param baselineModified the modified files from the baseline diff (Diff 1).
     * @param sourceDirs the library source dirs to restrict the diff to.
     * @return the subset of {@code baselineModified} whose files also changed since the previous
     *         publish; the input unchanged when the previous publish equals the baseline.
     */
    private List<SourceFileDiffContext> restrictToFilesChangedSincePreviousPublish(
            VCSReader vcsReader, TrackedLibrary tracked, String previousPublishCommit,
            List<SourceFileDiffContext> baselineModified, List<String> sourceDirs) {
        String baseline = tracked.getMappingBaselineCommit();
        if (previousPublishCommit == null || previousPublishCommit.equals(baseline)) {
            return baselineModified;
        }

        Set<SourceFileDiffContext> sincePrevious = vcsReader.getDiffFiles(previousPublishCommit, sourceDirs,
                Collections.emptyList(), false);
        Set<String> pathsChangedSincePrevious = new HashSet<>();
        for (SourceFileDiffContext diff : sincePrevious) {
            pathsChangedSincePrevious.add(diff.getNewFilePath());
        }

        List<SourceFileDiffContext> kept = new ArrayList<>();
        for (SourceFileDiffContext diff : baselineModified) {
            if (pathsChangedSincePrevious.contains(diff.getNewFilePath())) {
                kept.add(diff);
            } else {
                log.debug("Library '{}' file {} is impacted since the mapping baseline but unchanged since the "
                                + "previous publish ({}) - already stamped, not re-stamping.",
                        tracked.getGroupArtifact(), diff.getNewFilePath(), previousPublishCommit);
            }
        }
        return kept;
    }

    /**
     * Resolve the directories to diff for a library publish. The publishing module's own source
     * roots win when supplied: the tracked library's recorded dirs are absolute paths captured by
     * the consumer's build, so when the library is published from a different workspace (e.g. its
     * own CI job with its own VCS client) they point outside that workspace and the diff finds
     * nothing. Mapping keys are package-relative, so the publishing roots still line up with the
     * tracked methods. Otherwise falls back to the tracked library's recorded source dirs, then its
     * project dir.
     *
     * @param tracked the tracked library.
     * @param publishingSourceDirs the publishing module's own source roots; may be null or empty.
     * @return the directories to restrict the diff to; empty when none is available.
     */
    private List<String> resolveLibrarySourceDirs(TrackedLibrary tracked, List<String> publishingSourceDirs) {
        List<String> dirs = new ArrayList<>();
        if (publishingSourceDirs != null) {
            for (String dir : publishingSourceDirs) {
                if (dir != null && !dir.trim().isEmpty()) {
                    dirs.add(dir.trim());
                }
            }
        }
        if (!dirs.isEmpty()) {
            log.debug("Library '{}' publish diff uses the publishing build's source dirs {} (tracked: {}).",
                    tracked.getGroupArtifact(), dirs, tracked.getSourceDirsCsv());
            return dirs;
        }

        if (tracked.getSourceDirsCsv() != null && !tracked.getSourceDirsCsv().isEmpty()) {
            for (String dir : tracked.getSourceDirsCsv().split(",")) {
                String trimmed = dir.trim();
                if (!trimmed.isEmpty()) {
                    dirs.add(trimmed);
                }
            }
        } else if (tracked.getProjectDir() != null) {
            dirs.add(tracked.getProjectDir());
        }
        return dirs;
    }

    /**
     * Evaluate the library's own static test selection rules against the files it changed since its
     * previous publish, producing a forced-selection batch per firing rule (a POM-aware rule fires only
     * for POM changes in its categories, as in consumer-side selection). The since-previous-publish
     * scope deduplicates: a version-only or no-matching-change re-publish yields nothing, mirroring the
     * method-stamp dedup. All changed file types are considered (the unfiltered
     * {@link VCSReader#getChangedFilePaths}) and evaluated repo-wide: a rule can match non-code files
     * (e.g. a SQL migration) that the coverage-driven method stamp cannot see, and can deliberately
     * match files anywhere in a shared repo (e.g. a collaborating service the library depends on).
     * Scoping is the rule author's responsibility via each rule's {@code filePathPattern}. See the
     * library publish-time stamping chapter in {@code WIKI.md}.
     *
     * @param vcsReader the VCS reader for the shared repository.
     * @param tracked the tracked library being published.
     * @param previousPublishCommit the commit of the library's previous publish (the diff baseline here).
     * @param publishedVersion the version being published (recorded as each batch's stamp version).
     * @param staticConfig the library's static test selection config; may be disabled/empty.
     * @param trackedLibraries the {@code groupId:artifactId} of every tracked library; their version
     *                         changes are inert for POM-aware rules, since the drain handles them.
     * @return the forced-selection batches; empty when the config is disabled or no rule fires.
     */
    private List<PendingLibraryForcedSelection> evaluateForcedSelections(
            VCSReader vcsReader, TrackedLibrary tracked, String previousPublishCommit,
            String publishedVersion, StaticTestSelectionConfig staticConfig, Set<String> trackedLibraries) {
        if (staticConfig == null || !staticConfig.isEnabled() || previousPublishCommit == null) {
            return Collections.emptyList();
        }
        Set<String> changedPaths = vcsReader.getChangedFilePaths(previousPublishCommit, false);
        if (changedPaths.isEmpty()) {
            return Collections.emptyList();
        }

        PomChangeAnalyzer pomAnalyzer = new PomChangeAnalyzer(vcsReader, previousPublishCommit, false, changedPaths,
                new PomChangeClassifier(trackedLibraries), staticConfig.getExternalPomSource());
        List<PendingLibraryForcedSelection> forced = new ArrayList<>();
        for (FiredStaticRule fired : new StaticTestSelectionResolver(staticConfig).evaluateRules(changedPaths, pomAnalyzer)) {
            StaticTestSelectionRule rule = fired.getRule();
            List<String> patternStrings = new ArrayList<>();
            for (Pattern p : rule.getSuiteNamePatterns()) {
                patternStrings.add(p.pattern());
            }
            forced.add(new PendingLibraryForcedSelection(tracked.getGroupArtifact(), publishedVersion,
                    0L, rule.getName(), rule.getMode(), patternStrings));
            log.info("Library '{}' static rule '{}' matched a changed file - recording forced selection (mode {}).",
                    tracked.getGroupArtifact(), rule.getName(), rule.getMode());
        }
        return forced;
    }

    /**
     * Run the targeted changed-files-to-tracked-methods read for the library's modified diffs:
     * normalize each diff's original file path to its stored mapping key and query the tracked
     * methods (with line ranges) for those files in one call.
     *
     * @param dataStore the data store to query.
     * @param modifiedDiffs the modified source-file diff contexts.
     * @param sourceDirs the library source dirs (used for key normalization).
     * @return the tracked methods for the changed files, keyed by mapping key then method id.
     */
    private Map<String, Map<Integer, MethodImpactTracker>> loadMethodsTrackedForDiffs(
            DataStore dataStore, List<SourceFileDiffContext> modifiedDiffs, List<String> sourceDirs) {
        Set<String> changedFileKeys = new HashSet<>();
        for (SourceFileDiffContext diff : modifiedDiffs) {
            changedFileKeys.add(SourceFilenameUtil.normalizeToMappingKey(diff.getOldFilePath(), sourceDirs));
        }
        return dataStore.getMethodsTrackedForFiles(changedFileKeys);
    }

    /**
     * Filter the modified diffs down to files tracked in the mapping. Untracked changed files
     * have no method ranges to intersect (and no covering tests to select), so they are dropped
     * before the content fetch.
     *
     * @param modifiedDiffs the modified source-file diff contexts.
     * @param methodsTrackedByFile the changed-files-to-tracked-methods result.
     * @param sourceDirs the library source dirs (used for key normalization).
     * @return the subset of diffs whose files are tracked in the mapping.
     */
    private List<SourceFileDiffContext> filterToTrackedFiles(
            List<SourceFileDiffContext> modifiedDiffs,
            Map<String, Map<Integer, MethodImpactTracker>> methodsTrackedByFile,
            List<String> sourceDirs) {
        List<SourceFileDiffContext> tracked = new ArrayList<>();
        for (SourceFileDiffContext diff : modifiedDiffs) {
            String mappingKey = SourceFilenameUtil.normalizeToMappingKey(diff.getOldFilePath(), sourceDirs);
            if (methodsTrackedByFile.containsKey(mappingKey)) {
                tracked.add(diff);
            } else {
                log.debug("Skipping untracked changed library file: {}", diff.getOldFilePath());
            }
        }
        return tracked;
    }

    /**
     * Result of a publish stamp attempt: what happened, the assigned ledger sequence, the
     * method ids that were stamped and any forced-selection batches recorded from the library's
     * own static test selection rules.
     */
    public static class PublishStampResult {

        /** What the stamp attempt did - see {@link LibraryPublishStamper#stampPublish}. */
        public enum Outcome {
            /** The coordinate has no tracked-library row; nothing was written. */
            SKIPPED_NOT_TRACKED,
            /** First publish: ledger row written and baseline seeded, nothing stamped. */
            SEEDED,
            /** Ledger row and impacted-method stamp written (stamp possibly empty). */
            STAMPED
        }

        private final Outcome outcome;
        private final long publishSeq;
        private final Set<Integer> stampedMethodIds;
        private final List<PendingLibraryForcedSelection> forcedSelections;

        /**
         * Construct a stamp result.
         *
         * @param outcome what the stamp attempt did.
         * @param publishSeq the assigned ledger sequence, or 0 when nothing was written.
         * @param stampedMethodIds the method ids stamped for this publish; empty when none.
         * @param forcedSelections the forced-selection batches recorded from the library's static
         *                         test selection rules; empty when none matched (or the config was
         *                         disabled, or the outcome is not {@code STAMPED}).
         */
        public PublishStampResult(Outcome outcome, long publishSeq, Set<Integer> stampedMethodIds,
                                  List<PendingLibraryForcedSelection> forcedSelections) {
            this.outcome = outcome;
            this.publishSeq = publishSeq;
            this.stampedMethodIds = stampedMethodIds;
            this.forcedSelections = forcedSelections;
        }

        public Outcome getOutcome() {
            return outcome;
        }

        public long getPublishSeq() {
            return publishSeq;
        }

        public Set<Integer> getStampedMethodIds() {
            return stampedMethodIds;
        }

        /**
         * Return the forced-selection batches recorded for this publish.
         *
         * @return the forced-selection batches; empty when none matched.
         */
        public List<PendingLibraryForcedSelection> getForcedSelections() {
            return forcedSelections;
        }
    }
}
