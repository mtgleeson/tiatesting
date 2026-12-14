package org.tiatesting.core.vcs;

import org.tiatesting.core.diff.SourceFileDiffContext;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Interface used to define the common version control system read operations used by Tia.
 */
public interface VCSReader {

    /**
     * Find the name of the current branch used by local version control system.
     *
     * @return the VCS branch name
     */
    String getBranchName();

    /**
     * Get the head commit value for the VCS repository.
     *
     * @return the head commit value
     */
    String getHeadCommit();

    /**
     * Report whether the workspace head is behind the given commit: the commit descends from the
     * head, so the head is older code than the commit. A run that updates the mapping is refused
     * in that case, because the mapping already reflects the newer code. See the "Persist flow and
     * crash safety" chapter in {@code WIKI.md}.
     *
     * <p>Called once per mapping-run selection, before the diff. Implementations should cost at
     * most one bounded VCS walk, and nothing when the head equals {@code commit}.
     *
     * @param commit a commit value as stored in the mapping
     * @return true when the head is strictly behind {@code commit}; false when it is equal, ahead,
     *         diverged from it (Git), or {@code commit} isn't in the repository
     */
    boolean isHeadBehind(String commit);

    /**
     * Find all the source and test files changed from a given commit value to the head of the VCS
     * (or in the local workspace), as diff contexts carrying their paths and change type but
     * <strong>no file content</strong>. Content is fetched separately via
     * {@link #loadContentForDiffs} so the caller can first decide which files actually need it
     * (e.g. only files tracked in the mapping) and avoid fetching content for the rest.
     *
     * <p>Each returned context has its {@code vcsFetchKey} populated - the VCS-native handle
     * {@link #loadContentForDiffs} fetches its content by.
     *
     * @param baseChangeNum the current commit number stored in the mapping
     * @param sourceFilesDirs the list of source code directories for the source project being analysed
     * @param testFilesDirs the list of test file directories for the project being analysed
     * @param checkLocalChanges should local changes be checked by Tia.
     * @return the set of diff file contexts, without content
     */
    Set<SourceFileDiffContext> getDiffFiles(final String baseChangeNum, final List<String> sourceFilesDirs,
                                            final List<String> testFilesDirs, final boolean checkLocalChanges);

    /**
     * Find the source files that differ between a build published from another source location and
     * the workspace head - the publish diff of a library whose mapping baseline build came from a
     * different source line, such as the previous release's own release branch. Like
     * {@link #getDiffFiles} the contexts carry no content; a context whose "before" side lives at
     * the base location has its {@code originalVcsFetchKey} set, so {@link #loadContentForDiffs}
     * reads each side from where it lives.
     *
     * <p>Called once per library publish whose baseline build was published from another line,
     * never on the select-tests path. The default is the answer for a VCS whose diff is already
     * independent of where the source lives (Git diffs one commit's tree against another's): the
     * ordinary diff from {@code baseCommit}. A VCS whose diff follows a location's history
     * (Perforce depot paths) overrides this with a content comparison between the two locations.
     *
     * @param baseLine the source line the baseline build was published from, as its ledger row records it
     * @param baseCommit the commit the baseline build was published at
     * @param sourceFilesDirs the publishing module's source directories
     * @return the differing files without content, or null when the base location cannot be paired
     *         with the current one, in which case the caller must not trust the result as complete
     */
    default Set<SourceFileDiffContext> getDiffFilesFromLine(final String baseLine, final String baseCommit,
                                                            final List<String> sourceFilesDirs) {
        return getDiffFiles(baseCommit, sourceFilesDirs, Collections.<String>emptyList(), false);
    }

    /**
     * Load the before/after file content onto the given diff contexts (produced by
     * {@link #getDiffFiles}), keyed by each context's {@code vcsFetchKey}. Only the contexts
     * passed in are fetched, so a caller can restrict the (potentially expensive) content fetch
     * to the files it actually needs.
     *
     * @param diffs the diff contexts to populate; may be empty
     * @param baseChangeNum the current commit number stored in the mapping (the "before" baseline)
     * @param checkLocalChanges whether the diffs are local-workspace changes
     */
    void loadContentForDiffs(final Collection<SourceFileDiffContext> diffs, final String baseChangeNum,
                             final boolean checkLocalChanges);

    /**
     * Get the repo-relative, forward-slash-normalised paths of every file changed in the
     * commit range from {@code baseChangeNum} to the current head (or the local workspace
     * when {@code checkLocalChanges} is {@code true}). No file content is loaded and no
     * file-type filter is applied — paths for source, test, and arbitrary non-Java files
     * (e.g. {@code .sql}, {@code .properties}) are all returned. Deletes and renames are
     * included.
     *
     * <p>Intended for static test selection rules that match changed file paths against
     * user-supplied regexes; the existing {@link #getDiffFiles} path remains the
     * input to method-level impact analysis and is unaffected.
     *
     * @param baseChangeNum the current commit number stored in the mapping. In local mode a VCS
     *                      may use it to find the workspace's base revision (Git diffs from where
     *                      {@code HEAD}'s history meets it).
     * @param checkLocalChanges when {@code true}, return paths for files changed in the local
     *                          workspace rather than the commit range.
     * @return the set of changed file paths; never {@code null}, may be empty.
     */
    Set<String> getChangedFilePaths(final String baseChangeNum, final boolean checkLocalChanges);

    /**
     * Load the "before" and "after" content of arbitrary files by path. Unlike
     * {@link #loadContentForDiffs}, the paths need not come from {@link #getDiffFiles} and need not
     * be changed at all: an unchanged file comes back with equal old and new content. Used by
     * POM-aware static test selection rules, which classify what changed inside a build file
     * (and read unchanged parent / module POMs to resolve it).
     *
     * <p>For the commit range the "before" side is the file at {@code baseChangeNum} and the
     * "after" side is the file at head. For local changes the "before" side is the file at the
     * workspace's base revision (Git: the merge base of {@code HEAD} and {@code baseChangeNum};
     * Perforce: {@code #have}) and the "after" side is the working-copy file on disk. A side is
     * {@code null} when the file does not exist there.
     *
     * @param paths the repo-relative, forward-slash-normalised paths to load, in the same form
     *              {@link #getChangedFilePaths} returns.
     * @param baseChangeNum the current commit number stored in the mapping (the "before" baseline
     *                      for the commit range; in local mode a VCS may use it to find the
     *                      workspace's base revision).
     * @param checkLocalChanges whether to compare the workspace's base revision against the
     *                          working copy instead of the commit range.
     * @return one entry per requested path, keyed by the path as given; never {@code null}.
     */
    Map<String, FileContentPair> loadFileContents(final Set<String> paths, final String baseChangeNum,
                                                  final boolean checkLocalChanges);

    /**
     * For locally changed files, find the ones whose version the local edit is based on differs
     * from the version at {@code baseChangeNum} (the commit the stored mapping was built at), and
     * the changes that make up the difference on each side. A file drifts when the workspace, or
     * the file itself, is behind the stored mapping commit (the mapped version has changes the
     * workspace doesn't), ahead of it (the workspace has changes the mapping doesn't), or both.
     * For such a file the stored method line ranges describe a different version of the file than
     * the one the local diff is taken against, so the local diff can't be reliably matched to
     * tracked methods by line number.
     *
     * <p>Only called in local-changes mode, with the tracked modified source files of the local
     * diff. Implementations should cost at most one VCS round trip for the whole set.
     *
     * @param baseChangeNum the current commit number stored in the mapping.
     * @param localDiffs the locally changed files to check, as produced by {@link #getDiffFiles}
     *                   with {@code checkLocalChanges} set; may be empty.
     * @return the drifted files, keyed by their {@code vcsFetchKey}, or
     *         {@link MappingDrift#baselineNotFound()} when {@code baseChangeNum} is not
     *         in the local repository; never {@code null}.
     */
    MappingDrift findMappingDrift(final String baseChangeNum,
                                                      final Collection<SourceFileDiffContext> localDiffs);

    /**
     * Do any clean up action when no further interactions with the VCS are needed.
     */
    void close();

    /**
     * Identify the source line the given source directories belong to: where that source lives in
     * the VCS, independent of the workspace viewing it. Two builds of a library are on the same
     * line when they were built from the same place. See the source-lines section of the library
     * publish-time stamping chapter in {@code WIKI.md}.
     *
     * <p>Called once per library publish, never on the select-tests path and never by a test run.
     * The default is the answer for a VCS where a branch is the line (Git): the branch the
     * publishing workspace identifies as. That is the workspace identity's branch - the
     * configured one when set - and not this reader's own branch name, which is a commit SHA on
     * a detached HEAD and would make every CI publish a line of its own. A VCS that can name the
     * source's real location (Perforce depot paths) overrides this and ignores the branch.
     *
     * @param sourceDirs the absolute source directories of the module being published
     * @param workspaceBranch the branch the publishing workspace identifies as, or null when unknown
     * @return the line, or null when it cannot be identified
     */
    default String getSourceLine(List<String> sourceDirs, String workspaceBranch) {
        return workspaceBranch;
    }

    /**
     * Name the publishing module's directory as the VCS locates it, independent of the workspace
     * viewing it. A release's first forced-selection window is measured across the relocation
     * between this location and its baseline build's (see the source-lines section of the library
     * publish-time stamping chapter in {@code WIKI.md}).
     *
     * <p>Called once per library publish, never on the select-tests path. The default records
     * nothing: on a VCS where a branch is the line (Git), a release's window is a commit diff that
     * already spans branches, so there is nothing to relocate.
     *
     * @param moduleDir the absolute directory of the module being published
     * @return the module's location (a depot path on Perforce), or null when not recorded
     */
    default String getModuleLocation(String moduleDir) {
        return null;
    }

    /**
     * Find the commit to diff the given source directories from, when a diff is asked to start at a
     * commit recorded by an earlier build. A Perforce release branch can be created just after the
     * build published from it, so the branch holds no file at the recorded changelist, and a
     * changelist-range diff from there reads every file as added - a later hotfix to a tracked
     * method then stamps nothing. Such source is diffed from where it begins instead. Called once
     * per library publish, never on the select-tests path. See the "Two diffs" section of the
     * library publish-time stamping chapter in {@code WIKI.md}.
     *
     * <p>The default returns the commit unchanged: on a VCS whose commits hold the whole tree (Git)
     * there is nothing to resolve.
     *
     * @param commit the commit the diff would start from
     * @param sourceDirs the source directories the diff is restricted to
     * @return {@code commit}, or a later commit where the source first holds files
     */
    default String resolveSourceCommit(String commit, List<String> sourceDirs) {
        return commit;
    }

    /**
     * Rebuild a release's first forced-selection window for a relocated tree (a release branch
     * created after the baseline build). The commit-range listing from the baseline includes every
     * file the release was created with; for files under the current tree it is replaced by those
     * that differ by content from the baseline tree. Range paths outside the current tree are kept,
     * except those under another tree the library was published from (another release branch,
     * its development line): their changes belong to those builds, and this release's own content
     * is already measured by the tree comparison. Publish-time only.
     *
     * <p>The default cannot compare locations and returns null: the caller keeps the commit-range
     * listing. A VCS whose history spans branches (Git) needs nothing else.
     *
     * @param rangePaths the workspace-relative paths the commit range from the baseline listed
     * @param baseLocation the baseline build's tree root, as {@link #getModuleLocation} names it
     * @param baseCommit the commit the baseline build was published at
     * @param currentLocation the publishing build's tree root, as {@link #getModuleLocation} names it
     * @param otherLocations the roots of the other trees the library was published from, whose
     *                       range paths are dropped; may include {@code baseLocation}
     * @return the window as workspace-relative paths, or null when the two trees cannot be compared
     */
    default Set<String> relocateChangedFilePaths(Set<String> rangePaths, String baseLocation, String baseCommit,
                                                 String currentLocation, Set<String> otherLocations) {
        return null;
    }

    /**
     * Load the "before" and "after" content of workspace-relative paths under a relocated tree: the
     * "before" side from the same path below the baseline tree at the baseline commit, the "after"
     * side from the current tree at head. Publish-time only.
     *
     * <p>The default cannot read another location and returns null: the caller loads the paths as
     * it otherwise would.
     *
     * @param paths the workspace-relative paths to load
     * @param baseLocation the baseline build's tree root
     * @param baseCommit the commit the baseline build was published at
     * @param currentLocation the publishing build's tree root
     * @return one entry per requested path (a side is null when the file does not exist there), or
     *         null when the content cannot be read across locations
     */
    default Map<String, FileContentPair> loadFileContentsFromLocation(Set<String> paths, String baseLocation,
                                                                      String baseCommit, String currentLocation) {
        return null;
    }

    /**
     * Name the directory the paths from {@link #getChangedFilePaths} are relative to, so a caller
     * can tell which changed files lie in a given project directory. Read from local state - no
     * server call. A VCS that cannot name one returns null and callers then treat every changed
     * path as in scope.
     *
     * @return the absolute workspace root (Git work tree, Perforce client root), or null when unknown
     */
    default String getWorkspaceRoot() {
        return null;
    }
}
