package org.tiatesting.core.library;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.vcs.FileContentPair;
import org.tiatesting.core.vcs.MappingDrift;
import org.tiatesting.core.vcs.VCSReader;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The view of the VCS a release's static rules are evaluated through when the release was
 * published from a relocated tree (a per-version release branch) and has no earlier publish on its
 * own line, so "changed since the previous publish" is measured from the consumer's baseline build
 * in another tree. Two questions are answered across the relocation instead of at one path:
 * <ul>
 *   <li>{@link #getChangedFilePaths}: the files under the release tree that differ by content from
 *       the baseline tree, plus the commit-range paths outside it that are not under another tree
 *       the library was published from - not every file the release was created with, nor another
 *       release's changes;</li>
 *   <li>{@link #loadFileContents}: a file under the release tree reads its "before" side from the
 *       same path below the baseline tree, so a POM whose only change is its version stays inert.</li>
 * </ul>
 * Only questions about the baseline commit's range are relocated. Whenever the wrapped reader
 * cannot answer across the relocation, the question is answered as it otherwise would be: that
 * selects more, never less. Everything else is passed through. See the source-lines section of the
 * library publish-time stamping chapter in {@code WIKI.md}.
 *
 * <p>The wrapped reader is not owned: {@link #close} leaves it open.
 */
final class RelocatedPublishVCSReader implements VCSReader {

    private static final Logger log = LoggerFactory.getLogger(RelocatedPublishVCSReader.class);

    private final VCSReader delegate;
    private final Relocation relocation;
    private final String baselineCommit;
    private final Set<String> otherTrees;

    /**
     * Wrap a reader for one release's rule evaluation.
     *
     * @param delegate the publish's reader
     * @param relocation the trees the baseline build's and the release's source live in
     * @param baselineCommit the commit the baseline build was published at - the start of the
     *                       range whose questions are relocated
     * @param otherTrees the trees of the library's other published builds (see
     *                   {@link Relocation#treesOfOtherBuilds}), whose commit-range paths are not this
     *                   release's changes
     */
    RelocatedPublishVCSReader(final VCSReader delegate, final Relocation relocation, final String baselineCommit,
                              final Set<String> otherTrees) {
        this.delegate = delegate;
        this.relocation = relocation;
        this.baselineCommit = baselineCommit;
        this.otherTrees = otherTrees;
    }

    /**
     * List the files changed since a commit. For the baseline commit's range the release tree's
     * files are compared with the baseline tree by content, and changes under the library's other
     * trees are left out; otherwise, or when the comparison is unavailable, the commit-range listing
     * is returned.
     *
     * @param baseChangeNum the start of the range
     * @param checkLocalChanges whether to list local changes instead of a range
     * @return the changed workspace-relative paths
     */
    @Override
    public Set<String> getChangedFilePaths(final String baseChangeNum, final boolean checkLocalChanges) {
        Set<String> rangePaths = delegate.getChangedFilePaths(baseChangeNum, checkLocalChanges);
        if (!isRelocated(baseChangeNum, checkLocalChanges)) {
            return rangePaths;
        }
        Set<String> window = delegate.relocateChangedFilePaths(rangePaths, relocation.getBaseTree(), baselineCommit,
                relocation.getCurrentTree(), otherTrees);
        if (window == null) {
            log.info("Could not compare the release tree {} with the baseline build's; the static rules see every "
                    + "file changed since {}.", relocation, baselineCommit);
            return rangePaths;
        }
        return window;
    }

    /**
     * Load files' "before" and "after" content. For the baseline commit's range a file under the
     * release tree reads its "before" side from the baseline tree; otherwise, or when that is
     * unavailable, the content is loaded as the wrapped reader loads it.
     *
     * @param paths the workspace-relative paths to load
     * @param baseChangeNum the "before" commit
     * @param checkLocalChanges whether to compare against the working copy
     * @return one entry per requested path
     */
    @Override
    public Map<String, FileContentPair> loadFileContents(final Set<String> paths, final String baseChangeNum,
                                                         final boolean checkLocalChanges) {
        if (isRelocated(baseChangeNum, checkLocalChanges)) {
            Map<String, FileContentPair> contents = delegate.loadFileContentsFromLocation(paths,
                    relocation.getBaseTree(), baselineCommit, relocation.getCurrentTree());
            if (contents != null) {
                return contents;
            }
        }
        return delegate.loadFileContents(paths, baseChangeNum, checkLocalChanges);
    }

    /**
     * Whether a question is about the baseline commit's range, the one measured across the
     * relocation.
     *
     * @param baseChangeNum the start of the range asked about
     * @param checkLocalChanges whether the question is about local changes
     * @return true when the question is relocated
     */
    private boolean isRelocated(final String baseChangeNum, final boolean checkLocalChanges) {
        return !checkLocalChanges && baselineCommit.equals(baseChangeNum);
    }

    /**
     * Return the wrapped reader's branch name.
     *
     * @return the branch name
     */
    @Override
    public String getBranchName() {
        return delegate.getBranchName();
    }

    /**
     * Return the wrapped reader's head commit.
     *
     * @return the head commit
     */
    @Override
    public String getHeadCommit() {
        return delegate.getHeadCommit();
    }

    /**
     * Ask the wrapped reader whether the head is behind a commit.
     *
     * @param commit the commit to compare with
     * @return the wrapped reader's answer
     */
    @Override
    public boolean isHeadBehind(final String commit) {
        return delegate.isHeadBehind(commit);
    }

    /**
     * Return the wrapped reader's diff.
     *
     * @param baseChangeNum the start of the range
     * @param sourceFilesDirs the source directories
     * @param testFilesDirs the test directories
     * @param checkLocalChanges whether to diff local changes
     * @return the wrapped reader's diff
     */
    @Override
    public Set<SourceFileDiffContext> getDiffFiles(final String baseChangeNum, final List<String> sourceFilesDirs,
                                                   final List<String> testFilesDirs,
                                                   final boolean checkLocalChanges) {
        return delegate.getDiffFiles(baseChangeNum, sourceFilesDirs, testFilesDirs, checkLocalChanges);
    }

    /**
     * Return the wrapped reader's diff from another line.
     *
     * @param baseLine the baseline build's line
     * @param baseCommit the baseline build's commit
     * @param sourceFilesDirs the source directories
     * @return the wrapped reader's answer
     */
    @Override
    public Set<SourceFileDiffContext> getDiffFilesFromLine(final String baseLine, final String baseCommit,
                                                           final List<String> sourceFilesDirs) {
        return delegate.getDiffFilesFromLine(baseLine, baseCommit, sourceFilesDirs);
    }

    /**
     * Return the wrapped reader's source line.
     *
     * @param sourceDirs the source directories
     * @param workspaceBranch the workspace's branch
     * @return the wrapped reader's answer
     */
    @Override
    public String getSourceLine(final List<String> sourceDirs, final String workspaceBranch) {
        return delegate.getSourceLine(sourceDirs, workspaceBranch);
    }

    /**
     * Return the wrapped reader's module location.
     *
     * @param moduleDir the module directory
     * @return the wrapped reader's answer
     */
    @Override
    public String getModuleLocation(final String moduleDir) {
        return delegate.getModuleLocation(moduleDir);
    }

    /**
     * Ask the wrapped reader where the source begins.
     *
     * @param commit the commit the diff would start from
     * @param sourceDirs the source directories
     * @return the wrapped reader's answer
     */
    @Override
    public String resolveSourceCommit(final String commit, final List<String> sourceDirs) {
        return delegate.resolveSourceCommit(commit, sourceDirs);
    }

    /**
     * Ask the wrapped reader to relocate a window.
     *
     * @param rangePaths the commit-range paths
     * @param baseLocation the base tree
     * @param baseCommit the base commit
     * @param currentLocation the current tree
     * @param otherLocations the other trees whose range paths are dropped
     * @return the wrapped reader's answer
     */
    @Override
    public Set<String> relocateChangedFilePaths(final Set<String> rangePaths, final String baseLocation,
                                                final String baseCommit, final String currentLocation,
                                                final Set<String> otherLocations) {
        return delegate.relocateChangedFilePaths(rangePaths, baseLocation, baseCommit, currentLocation,
                otherLocations);
    }

    /**
     * Ask the wrapped reader for content across two trees.
     *
     * @param paths the paths to load
     * @param baseLocation the base tree
     * @param baseCommit the base commit
     * @param currentLocation the current tree
     * @return the wrapped reader's answer
     */
    @Override
    public Map<String, FileContentPair> loadFileContentsFromLocation(final Set<String> paths,
                                                                     final String baseLocation,
                                                                     final String baseCommit,
                                                                     final String currentLocation) {
        return delegate.loadFileContentsFromLocation(paths, baseLocation, baseCommit, currentLocation);
    }

    /**
     * Load content onto diffs through the wrapped reader.
     *
     * @param diffs the diffs to fill in
     * @param baseChangeNum the "before" commit
     * @param checkLocalChanges whether to compare against the working copy
     */
    @Override
    public void loadContentForDiffs(final Collection<SourceFileDiffContext> diffs, final String baseChangeNum,
                                    final boolean checkLocalChanges) {
        delegate.loadContentForDiffs(diffs, baseChangeNum, checkLocalChanges);
    }

    /**
     * Ask the wrapped reader for mapping drift.
     *
     * @param baseChangeNum the stored commit
     * @param localDiffs the local diffs
     * @return the wrapped reader's answer
     */
    @Override
    public MappingDrift findMappingDrift(final String baseChangeNum,
                                         final Collection<SourceFileDiffContext> localDiffs) {
        return delegate.findMappingDrift(baseChangeNum, localDiffs);
    }

    /**
     * Return the wrapped reader's workspace root.
     *
     * @return the workspace root, or null when unknown
     */
    @Override
    public String getWorkspaceRoot() {
        return delegate.getWorkspaceRoot();
    }

    /**
     * Do nothing: the wrapped reader belongs to the publish, which closes it.
     */
    @Override
    public void close() {
    }
}
