package org.tiatesting.vcs.perforce;

import com.perforce.p4java.core.IFileDiff;
import com.perforce.p4java.core.file.*;
import com.perforce.p4java.exception.AccessException;
import com.perforce.p4java.exception.ConnectionException;
import com.perforce.p4java.exception.P4JavaException;
import com.perforce.p4java.option.server.GetDepotFilesOptions;
import com.perforce.p4java.option.server.GetExtendedFilesOptions;
import com.perforce.p4java.option.server.GetFileDiffsOptions;
import org.apache.commons.io.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tiatesting.core.diff.ChangeType;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.vcs.FileContentPair;
import org.tiatesting.core.vcs.MappingDrift;
import org.tiatesting.core.vcs.VCSAnalyzerException;
import org.tiatesting.vcs.perforce.connection.P4Connection;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.tiatesting.core.sourcefile.FileExtensions.GROOVY_FILE_EXT;
import static org.tiatesting.core.sourcefile.FileExtensions.JAVA_FILE_EXT;

/**
 * Build the list of source files that have been changed since the previously analyzed commit.
 */
public class P4DiffAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(P4DiffAnalyzer.class);

    /**
     * Revision specifier for the revision of a file the workspace is synced to. This is the base
     * an opened file's local edit sits on, so it is the "before" side of a local-changes diff.
     * Unlike {@code @<workspace head CL>}, it stays correct when files in the workspace are synced
     * to different changelists.
     */
    static final String HAVE_REVISION = "#have";

    /**
     * Marks, in {@link #treeChangelists}, a tree that held no file at a changelist and has no
     * change after it.
     */
    private static final String NO_TREE = "";

    /**
     * The changelist each tree is compared at, keyed by {@code root@changelist}, for the life of
     * this analyzer (one build). A comparison that lists a file on a side records that side as held
     * at its changelist; {@link #treeChangelist} asks the server once for any other.
     */
    private final Map<String, String> treeChangelists = new HashMap<>();

    /**
     * Build the list of files that have changes either since the previously stored submit, or from local changes.
     * Return the list of SourceFileDiffContext.
     *
     * @param p4Context object used to hold data about a P4 repository being analysed by Tia.
     * @param baseCl the current changelist stored in the mapping
     * @param sourceAndTestFiles the list of source code and test files for the source project being analysed
     * @param checkLocalChanges should local changes be analyzed for test selection
     * @return list of SourceFileDiffContext for the files impacted in the given commit range to head
     */
    protected Set<SourceFileDiffContext> getDiffFiles(final P4Context p4Context, final String baseCl,
                                                      final List<String> sourceAndTestFiles,
                                                      final boolean checkLocalChanges) {
        String clTo = p4Context.getHeadCL();
        List<IFileSpec> sourceAndTestFilesSpecs = getSourceAndTestFilesSpecs(p4Context.getP4Connection(), sourceAndTestFiles);

        // get changes from the previously stored CL number to HEAD - the diff list only, no content.
        // Content is loaded separately via loadContentForDiffContexts so the caller can restrict it
        // to a chosen subset of files.
        Set<SourceFileDiffContext> sourceFileDiffContexts = new HashSet<>();

        if (checkLocalChanges){
            // get the local changes compared to local HEAD
            sourceFileDiffContexts.addAll(getLocalChanges(p4Context, sourceAndTestFilesSpecs));
        } else {
            // get the changes since the CL that was last run with Tia
            sourceFileDiffContexts.addAll(getChangesSinceLastRunCL(p4Context, baseCl, clTo, sourceAndTestFilesSpecs));
        }

        return sourceFileDiffContexts;
    }

    /**
     * Resolve the source line for a set of source directories: the depot paths the client view
     * maps them to. A virtual or importing stream resolves to the real depot location, so the
     * same source gives the same line through any workspace. Costs one {@code p4 where}.
     *
     * @param p4Context the Perforce context for the workspace
     * @param sourceDirs the absolute source directories of the module being published
     * @return the line, or null when no directory resolves through the client view
     */
    String resolveSourceLine(final P4Context p4Context, final List<String> sourceDirs) {
        if (sourceDirs == null || sourceDirs.isEmpty()) {
            return null;
        }
        List<String> depotPaths = new ArrayList<>();
        for (IFileSpec spec : getSourceAndTestFilesSpecs(p4Context.getP4Connection(), sourceDirs)) {
            depotPaths.add(spec.getDepotPathString());
        }
        return joinSourceLine(depotPaths, p4Context.getP4Connection().getServer().isCaseSensitive());
    }

    /**
     * Resolve the publishing module's directory to its depot path through the client view, with
     * one {@code p4 where}. A virtual or importing stream resolves to the real depot location.
     *
     * @param p4Context the Perforce context for the workspace
     * @param moduleDir the absolute directory of the module being published
     * @return the depot path without a trailing {@code /...}, or null when the directory is not
     *         mapped in the client view
     */
    String resolveModuleLocation(final P4Context p4Context, final String moduleDir) {
        if (moduleDir == null || moduleDir.trim().isEmpty()) {
            return null;
        }
        for (IFileSpec spec : getSourceAndTestFilesSpecs(p4Context.getP4Connection(),
                Collections.singletonList(moduleDir))) {
            String depotPath = stripRecursiveWildcard(spec.getDepotPathString());
            if (depotPath != null) {
                return depotPath;
            }
        }
        return null;
    }

    /**
     * Find the source files that differ between a build published from another depot location and
     * the workspace head, by comparing the two locations' content with {@code p4 diff2 -q} - one
     * server call per source root. Used for a library publish whose mapping baseline build was
     * published from another source line, such as the previous release's own release branch: that
     * location's history holds no record of the current location's files, so the changelist-range
     * diff would see every file as added. Files are paired by their path below each root. Each
     * tree is compared at a changelist where it holds files: a tree created after its recorded
     * changelist is compared at its first change after it (see {@link #compareTrees}). See the
     * "Two diffs" section of the library publish-time stamping chapter in {@code WIKI.md}.
     *
     * <p>A modified file's context reads its "before" content from the base location
     * ({@code originalVcsFetchKey}) and its "after" content from the current one, each at the
     * changelist its tree was compared at. Old and new paths
     * are the file's local path under the current root, so they line up with the package-relative
     * mapping keys whichever side the file exists on.
     *
     * @param p4Context the Perforce context for the publishing workspace
     * @param baseLine the source line the baseline build was published from: comma-joined depot
     *                 roots, as {@link #joinSourceLine} built it
     * @param baseCl the changelist the baseline build was published at
     * @param sourceDirs the publishing module's source directories
     * @return the differing source files without content, or null when the base roots cannot be
     *         paired with the current ones (different counts, a failed comparison, or a tree that
     *         held no file at its changelist and has no change after it)
     */
    Set<SourceFileDiffContext> getDiffFilesFromLine(final P4Context p4Context, final String baseLine,
                                                    final String baseCl, final List<String> sourceDirs) {
        if (baseLine == null || baseLine.trim().isEmpty() || sourceDirs == null || sourceDirs.isEmpty()) {
            return null;
        }
        P4Connection p4Connection = p4Context.getP4Connection();
        boolean caseSensitive = p4Connection.getServer().isCaseSensitive();
        List<String[]> currentRoots = resolveSourceRoots(p4Connection, sourceDirs, caseSensitive);
        List<String> baseRoots = new ArrayList<>(new TreeSet<>(Arrays.asList(baseLine.split(","))));
        if (currentRoots.isEmpty() || currentRoots.size() != baseRoots.size()) {
            log.info("Cannot pair the baseline source line '{}' with the {} current source root(s) {}; "
                    + "falling back to the changelist-range diff.", baseLine, currentRoots.size(),
                    currentRoots.stream().map(root -> root[0]).collect(Collectors.toList()));
            return null;
        }

        long started = System.currentTimeMillis();
        String headCl = p4Context.getHeadCL();
        Map<String, SourceFileDiffContext> diffsByDepotPath = new HashMap<>();
        List<String> compared = new ArrayList<>(baseRoots.size());
        for (int i = 0; i < baseRoots.size(); i++) {
            String baseRoot = baseRoots.get(i).trim();
            String currentRoot = currentRoots.get(i)[0];
            String localRoot = currentRoots.get(i)[1];
            TreeComparison comparison = compareTrees(p4Connection, baseRoot, baseCl, currentRoot, headCl);
            if (comparison == null) {
                log.info("Cannot compare the baseline source line '{}' at {} with the current source roots at {}; "
                        + "falling back to the changelist-range diff.", baseLine, baseCl, headCl);
                return null;
            }
            compared.add(baseRoot + "@" + comparison.baseCl + " with " + currentRoot + "@" + comparison.currentCl);
            for (IFileDiff fileDiff : comparison.fileDiffs) {
                IFileDiff.Status status = fileDiff.getStatus();
                if (status == null || status == IFileDiff.Status.IDENTICAL) {
                    continue;
                }
                addCrossLocationDiff(fileDiff, baseRoot, currentRoot, localRoot, caseSensitive, comparison,
                        diffsByDepotPath);
            }
        }
        log.info("Compared the baseline source line '{}' with the current source roots in {} ms ({}): "
                + "{} source file(s) differ.", baseLine, System.currentTimeMillis() - started,
                String.join("; ", compared), diffsByDepotPath.size());
        return new HashSet<>(diffsByDepotPath.values());
    }

    /**
     * Find the changelist to diff source directories from, when a changelist-range diff is asked
     * to start at a changelist recorded by an earlier build. A release branch created just after
     * the build published from it holds no file at that changelist, so a range diff from there
     * reads every file as added (an add and a later edit in one range are reported as an add) and
     * a hotfix to a tracked method stamps nothing. Each source root is checked with
     * {@link #treeChangelist}: a root created after the changelist is diffed from its first change.
     * A first change beyond the workspace head is not in this build, so the changelist is kept.
     * See the "Two diffs" section of the library publish-time stamping chapter in {@code WIKI.md}.
     *
     * <p>Costs one {@code p4 where} and one {@code p4 files -e -m1} per root, plus one
     * {@code p4 changes -r -m1} for a root with no file at the changelist. Publish-time only.
     *
     * @param p4Context the Perforce context for the publishing workspace
     * @param commit the changelist the diff would start from
     * @param sourceDirs the source directories the diff is restricted to
     * @return {@code commit}, or the latest first change of a root created after it, up to the
     *         workspace head; {@code commit} when a query fails
     */
    String resolveSourceCommit(final P4Context p4Context, final String commit, final List<String> sourceDirs) {
        if (commit == null || sourceDirs == null || sourceDirs.isEmpty()) {
            return commit;
        }
        P4Connection p4Connection = p4Context.getP4Connection();
        boolean caseSensitive = p4Connection.getServer().isCaseSensitive();
        try {
            long head = Long.parseLong(p4Context.getHeadCL());
            long resolved = Long.parseLong(commit);
            for (String[] root : resolveSourceRoots(p4Connection, sourceDirs, caseSensitive)) {
                String treeCl = treeChangelist(p4Connection, root[0], commit);
                if (treeCl != null) {
                    long cl = Long.parseLong(treeCl);
                    if (cl <= head && cl > resolved) {
                        resolved = cl;
                    }
                }
            }
            String resolvedCommit = String.valueOf(resolved);
            if (!resolvedCommit.equals(commit)) {
                log.info("The source roots {} held no file at {}; diffing them from {}, their first change after it.",
                        sourceDirs, commit, resolvedCommit);
            }
            return resolvedCommit;
        } catch (P4JavaException | NumberFormatException e) {
            log.warn("Could not find where the source roots {} begin at or after {}; diffing from {}: {}",
                    sourceDirs, commit, commit, e.getMessage());
            return commit;
        }
    }

    /**
     * Turn one {@code p4 diff2} result into a diff context keyed by its current-location depot
     * path. A file on the base side only is keyed by where it would sit under the current root.
     * Files that are not Java or Groovy source are skipped, as the changelist-range diff skips them.
     *
     * @param fileDiff the diff2 result; status is not {@code IDENTICAL}
     * @param baseRoot the base location's depot root
     * @param currentRoot the current location's depot root
     * @param localRoot the current root's local workspace directory
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @param comparison the comparison the result came from; its changelists are where each side's
     *                   content is read
     * @param diffsByDepotPath the contexts built so far, keyed by current-location depot path
     */
    private void addCrossLocationDiff(final IFileDiff fileDiff, final String baseRoot, final String currentRoot,
                                      final String localRoot, final boolean caseSensitive,
                                      final TreeComparison comparison,
                                      final Map<String, SourceFileDiffContext> diffsByDepotPath) {
        IFileDiff.Status status = fileDiff.getStatus();
        String baseFile = fileDiff.getDepotFile1();
        String currentFile = fileDiff.getDepotFile2();
        String relative = status == IFileDiff.Status.LEFT_ONLY
                ? pathBelowRoot(baseFile, baseRoot, caseSensitive)
                : pathBelowRoot(currentFile, currentRoot, caseSensitive);
        if (relative == null || !isFileSourceCode(relative)) {
            return;
        }
        String localPath = new File(localRoot, relative).getPath();
        SourceFileDiffContext diff;
        if (status == IFileDiff.Status.RIGHT_ONLY) {
            diff = new SourceFileDiffContext(null, localPath, ChangeType.ADD);
            diff.setVcsFetchKey(currentFile);
        } else if (status == IFileDiff.Status.LEFT_ONLY) {
            currentFile = currentRoot + "/" + relative;
            diff = new SourceFileDiffContext(localPath, null, ChangeType.DELETE);
            diff.setVcsFetchKey(baseFile);
        } else {
            diff = new SourceFileDiffContext(localPath, null, ChangeType.MODIFY);
            diff.setVcsFetchKey(currentFile);
        }
        diff.setOriginalVcsFetchKey(baseFile);
        diff.setOriginalVcsFetchCommit(comparison.baseCl);
        diff.setVcsFetchCommit(comparison.currentCl);
        diffsByDepotPath.put(currentFile, diff);
    }

    /**
     * Return a depot file's path below a depot root, by the server's case rule.
     *
     * @param depotFile the depot file, or null
     * @param root the depot root the file lies under
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @return the path below the root without a leading slash, or null when the file is not under it
     */
    private static String pathBelowRoot(final String depotFile, final String root, final boolean caseSensitive) {
        if (depotFile == null || depotFile.length() <= root.length() + 1
                || !depotFile.regionMatches(!caseSensitive, 0, root, 0, root.length())
                || depotFile.charAt(root.length()) != '/') {
            return null;
        }
        return depotFile.substring(root.length() + 1);
    }

    /**
     * Resolve source directories to their depot roots and local directories through the client
     * view (one {@code p4 where}), de-duplicated and sorted the way {@link #joinSourceLine} sorts a
     * line, so the roots pair index by index with a recorded line's roots.
     *
     * @param p4Connection the Perforce connection
     * @param sourceDirs the source directories to resolve
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @return each root as {@code {depotRoot, localRoot}}, sorted by depot-path key
     */
    private List<String[]> resolveSourceRoots(final P4Connection p4Connection, final List<String> sourceDirs,
                                              final boolean caseSensitive) {
        TreeMap<String, String[]> rootsByKey = new TreeMap<>();
        for (IFileSpec spec : getSourceAndTestFilesSpecs(p4Connection, sourceDirs)) {
            String depotRoot = stripRecursiveWildcard(spec.getDepotPathString());
            String localRoot = stripRecursiveWildcard(spec.getLocalPathString());
            if (depotRoot != null && localRoot != null) {
                rootsByKey.putIfAbsent(depotPathKey(depotRoot, caseSensitive), new String[]{depotRoot, localRoot});
            }
        }
        return new ArrayList<>(rootsByKey.values());
    }

    /**
     * Strip a trailing recursive wildcard ({@code /...} or {@code \...}) from a depot or local path.
     *
     * @param path the path, or null
     * @return the path without the wildcard, or null when {@code path} is null
     */
    private static String stripRecursiveWildcard(final String path) {
        if (path != null && (path.endsWith("/...") || path.endsWith("\\..."))) {
            return path.substring(0, path.length() - 4);
        }
        return path;
    }

    /**
     * Build a source line from resolved depot paths: each stripped of a trailing {@code /...},
     * keyed by the server's case rule, de-duplicated, sorted and comma-joined.
     *
     * @param depotPaths the depot paths the source directories resolved to
     * @param caseSensitive whether the server compares depot paths case-sensitively
     * @return the line, or null when there are no depot paths
     */
    static String joinSourceLine(final List<String> depotPaths, final boolean caseSensitive) {
        TreeSet<String> keys = new TreeSet<>();
        for (String depotPath : depotPaths) {
            String trimmed = depotPath.endsWith("/...") ? depotPath.substring(0, depotPath.length() - 4) : depotPath;
            keys.add(depotPathKey(trimmed, caseSensitive));
        }
        return keys.isEmpty() ? null : String.join(",", keys);
    }

    /**
     * Load the before/after file content onto the given diff contexts, keyed by each context's
     * {@link SourceFileDiffContext#getVcsFetchKey() depot-path fetch key}, the "before" by its
     * {@link SourceFileDiffContext#getOriginalVcsFetchKey() original-side key}. For the submitted-range
     * case the "before" is read at {@code baseCl} and the "after" at head; for local changes the
     * "before" is read at the workspace's {@link #HAVE_REVISION have revision} and the "after" is
     * the working-copy content from {@link SourceFileDiffContext#getLocalContentPath()}.
     *
     * <p>A diff with a pinned {@link SourceFileDiffContext#getOriginalVcsFetchCommit() original} or
     * {@link SourceFileDiffContext#getVcsFetchCommit() new} commit has that side read there instead.
     * With no pins each side is still one {@code p4 files} and one batched {@code p4 print}.
     *
     * @param p4Context the Perforce context (connection + head CL)
     * @param diffs the diff contexts to populate; may be empty
     * @param baseCl the stored changelist the mapping is valid for (the submitted-range "before")
     * @param checkLocalChanges whether the diffs are local-workspace changes
     */
    void loadContentForDiffContexts(P4Context p4Context, Collection<SourceFileDiffContext> diffs,
                                            String baseCl, boolean checkLocalChanges) {
        if (diffs.isEmpty()) {
            return;
        }

        P4Connection p4Connection = p4Context.getP4Connection();
        if (checkLocalChanges) {
            // The "before" side is keyed by the original-side key, which differs from the fetch key
            // only for a diff between two source locations (getDiffFilesFromLine).
            Map<String, SourceFileDiffContext> originalsByDepotPath = new HashMap<>();
            for (SourceFileDiffContext diff : diffs) {
                originalsByDepotPath.put(diff.getOriginalVcsFetchKey(), diff);
            }
            readFileContentForVersion(p4Connection, HAVE_REVISION, true, originalsByDepotPath);
            loadLocalContentFromDisk(diffs, false);
            return;
        }
        for (Map.Entry<String, Map<String, SourceFileDiffContext>> group
                : groupBySide(diffs, true, atChangelist(baseCl)).entrySet()) {
            readFileContentForVersion(p4Connection, group.getKey(), true, group.getValue());
        }
        for (Map.Entry<String, Map<String, SourceFileDiffContext>> group
                : groupBySide(diffs, false, atChangelist(p4Context.getHeadCL())).entrySet()) {
            readFileContentForVersion(p4Connection, group.getKey(), false, group.getValue());
        }
    }

    /**
     * Group diffs by the revision one side of their content is read at, keyed within each group
     * by that side's fetch key: the diff's pinned commit for the side, or the caller's default.
     * Diffs with no content on the side (an add's "before", a delete's "after") are left out, so no
     * group is empty.
     *
     * @param diffs the diffs to load
     * @param forOriginal true for the "before" side, false for the "after" side
     * @param defaultRevision the revision specifier for diffs with no pinned commit on the side
     * @return the diffs by revision specifier, then by depot path
     */
    private static Map<String, Map<String, SourceFileDiffContext>> groupBySide(
            final Collection<SourceFileDiffContext> diffs, final boolean forOriginal, final String defaultRevision) {
        Map<String, Map<String, SourceFileDiffContext>> groups = new LinkedHashMap<>();
        for (SourceFileDiffContext diff : diffs) {
            if (diff.getChangeType() == (forOriginal ? ChangeType.ADD : ChangeType.DELETE)) {
                continue;
            }
            String commit = forOriginal ? diff.getOriginalVcsFetchCommit() : diff.getVcsFetchCommit();
            String revision = commit != null ? atChangelist(commit) : defaultRevision;
            String key = forOriginal ? diff.getOriginalVcsFetchKey() : diff.getVcsFetchKey();
            groups.computeIfAbsent(revision, r -> new HashMap<>()).put(key, diff);
        }
        return groups;
    }

    /**
     * Return the workspace-root-relative, forward-slash-normalised paths of every file changed
     * either in the CL range from {@code baseCl} to head or in the local workspace. No file
     * content is loaded and no file-type filter is applied (paths for all file types are
     * returned).
     *
     * <p>Paths are normalised through the client view: each depot path is resolved to its local
     * workspace path with {@code p4 where} and then relativized against the client's root
     * directory. Resolving through the view (rather than stripping a stream-path prefix) makes
     * files that reach the workspace via stream {@code import}/overlay paths visible - their
     * depot path lives outside the stream, but their local path is inside the workspace like
     * any other file. It also works for classic (non-stream) clients, which have no stream
     * path at all. For a stream client whose root maps the stream directly, the resulting
     * relative paths are identical to the previous stream-prefix behaviour.
     *
     * @param p4Context object used to hold data about a Perforce server being analysed by Tia.
     * @param baseCl the current changelist stored in the mapping; ignored when {@code checkLocalChanges} is {@code true}.
     * @param checkLocalChanges when {@code true}, return paths for files opened in the local
     *                          workspace rather than the CL range.
     * @return the set of changed file paths; never {@code null}, may be empty.
     */
    protected Set<String> getChangedFilePaths(final P4Context p4Context, final String baseCl,
                                              final boolean checkLocalChanges) {
        Set<String> changedPaths = new HashSet<>();

        try {
            List<? extends IFileSpec> rawChangedFiles = checkLocalChanges
                    ? getLocalChangedFileSpecs(p4Context.getP4Connection())
                    : getRangeChangedFileSpecs(p4Context.getP4Connection(), baseCl, p4Context.getHeadCL());

            List<String> depotPaths = rawChangedFiles.stream()
                    .map(IFileSpec::getDepotPathString)
                    .filter(Objects::nonNull)
                    .distinct()
                    .collect(Collectors.toList());
            if (depotPaths.isEmpty()) {
                return changedPaths;
            }
            changedPaths.addAll(toWorkspaceRelativePaths(p4Context.getP4Connection(), depotPaths));
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }

        return changedPaths;
    }

    /**
     * Resolve depot paths to local workspace paths through the client view with one
     * {@code p4 where}, relativized against the workspace root. A depot path need not exist: the
     * view maps it by its path alone.
     *
     * @param p4Connection the Perforce connection
     * @param depotPaths the depot paths to resolve
     * @return the workspace-root-relative, forward-slash paths of those the client view maps
     * @throws P4JavaException if the {@code p4 where} call fails
     */
    private Set<String> toWorkspaceRelativePaths(final P4Connection p4Connection, final List<String> depotPaths)
            throws P4JavaException {
        Set<String> paths = new HashSet<>();
        List<IFileSpec> whereFileSpecs = p4Connection.getClient().where(FileSpecBuilder.makeFileSpecList(depotPaths));
        String workspaceRootPrefix = buildWorkspaceRootPrefix(p4Connection);
        for (IFileSpec whereFileSpec : whereFileSpecs) {
            String localPath = whereFileSpec.getLocalPathString();
            if (localPath == null) {
                // not mapped in the client view (or a where info/error entry) - can't be
                // expressed as a workspace-relative path.
                log.trace("Skipping changed file with no local mapping in the client view: {}",
                        whereFileSpec.getDepotPathString());
                continue;
            }
            String normalizedLocalPath = localPath.replace('\\', '/');
            if (normalizedLocalPath.startsWith(workspaceRootPrefix)) {
                paths.add(normalizedLocalPath.substring(workspaceRootPrefix.length()));
            } else {
                log.trace("Skipping changed file outside the client workspace root: {}", normalizedLocalPath);
            }
        }
        return paths;
    }

    /**
     * Rebuild a release's first forced-selection window for a relocated tree. The changelist range
     * from the baseline lists every file the release branch was created with; for files under the
     * current tree it is replaced by the files that differ by content from the baseline tree (one
     * {@code p4 diff2 -q}, all file types). Range paths outside the current tree - other changes in
     * the client view - are kept unless they lie under one of the library's other trees (another
     * release branch, its development line), whose changes belong to those builds. Both are decided
     * by the range paths' own depot paths (one {@code p4 where}), so no assumption is made about how
     * the client view lays the trees out. Each tree is compared at a changelist where it holds files
     * (see {@link #compareTrees}). See the source-lines section of the library publish-time
     * stamping chapter in {@code WIKI.md}.
     *
     * @param p4Context the Perforce context for the publishing workspace
     * @param rangePaths the workspace-relative paths the changelist range from the baseline listed
     * @param baseLocation the baseline build's tree root (depot path)
     * @param baseCl the changelist the baseline build was published at
     * @param currentLocation the publishing build's tree root (depot path)
     * @param otherLocations the roots (depot paths) of the library's other trees, whose range paths
     *                       are dropped
     * @return the range paths outside the current tree and the other trees, plus the differing files
     *         under the current tree (a file only in the base tree at the path it would have), or
     *         null when the two trees cannot be compared (a call failed, or a tree held no file at
     *         its changelist and has no change after it)
     */
    Set<String> relocateChangedFilePaths(final P4Context p4Context, final Set<String> rangePaths,
                                         final String baseLocation, final String baseCl,
                                         final String currentLocation, final Set<String> otherLocations) {
        P4Connection p4Connection = p4Context.getP4Connection();
        boolean caseSensitive = p4Connection.getServer().isCaseSensitive();
        long started = System.currentTimeMillis();
        TreeComparison comparison = compareTrees(p4Connection, baseLocation, baseCl, currentLocation,
                p4Context.getHeadCL());
        if (comparison == null) {
            log.info("Cannot compare {} with {}; using the changelist range.", baseLocation, currentLocation);
            return null;
        }

        List<String> depotPaths = new ArrayList<>();
        for (IFileDiff fileDiff : comparison.fileDiffs) {
            IFileDiff.Status status = fileDiff.getStatus();
            if (status == null || status == IFileDiff.Status.IDENTICAL) {
                continue;
            }
            String depotPath = status == IFileDiff.Status.LEFT_ONLY
                    ? relocate(fileDiff.getDepotFile1(), baseLocation, currentLocation, caseSensitive)
                    : fileDiff.getDepotFile2();
            if (depotPath != null) {
                depotPaths.add(depotPath);
            }
        }

        Set<String> differing;
        try {
            differing = depotPaths.isEmpty() ? new HashSet<String>() : toWorkspaceRelativePaths(p4Connection, depotPaths);
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }
        Set<String> window = new HashSet<>(differing);
        int outside = 0;
        int otherTrees = 0;
        Map<String, String> rangeDepotPaths = rangePaths.isEmpty() ? Collections.<String, String>emptyMap()
                : resolveDepotPaths(p4Connection, rangePaths, buildWorkspaceRootPrefix(p4Connection));
        for (String path : rangePaths) {
            String depotPath = rangeDepotPaths.get(path);
            if (depotPath != null && pathBelowRoot(depotPath, currentLocation, caseSensitive) != null) {
                continue;
            }
            if (depotPath != null && isBelowAny(depotPath, otherLocations, caseSensitive)) {
                otherTrees++;
                continue;
            }
            window.add(path);
            outside++;
        }
        log.info("Compared {}@{} with {}@{} in {} ms: {} file(s) differ; {} changed file(s) outside the tree kept, "
                        + "{} in the library's other trees {} left out.",
                baseLocation, comparison.baseCl, currentLocation, comparison.currentCl,
                System.currentTimeMillis() - started,
                differing.size(), outside, otherTrees, otherLocations);
        return window;
    }

    /**
     * Compare two trees by content with {@code p4 diff2 -q}, each at a changelist where it holds
     * files. Each tree is first compared at its recorded changelist. When the result lists no
     * file on a side, that tree is checked. A tree that held no file at its changelist, such as a
     * release branch created after the build published from it, is compared again at its first
     * change after that changelist, the content it was created with. Without this, comparing two
     * trees at changelists before either existed returns nothing, and the empty result reads as
     * "nothing changed". See the "Two diffs" section of the library publish-time stamping chapter
     * in {@code WIKI.md}.
     *
     * <p>Costs one {@code p4 diff2}. Only for a side the result lists no file on, it adds one
     * {@code p4 files -e -m1}, and when that finds nothing, one {@code p4 changes -r -m1} and a
     * second {@code p4 diff2}.
     *
     * @param p4Connection the Perforce connection
     * @param baseRoot the baseline build's tree root (depot path, no wildcard)
     * @param baseCl the changelist the baseline build was published at
     * @param currentRoot the publishing build's tree root (depot path, no wildcard)
     * @param currentCl the workspace head changelist
     * @return the comparison and the changelists it ran at, or null when a tree held no file at
     *         its changelist and has no change after it, or a Perforce call failed
     */
    private TreeComparison compareTrees(final P4Connection p4Connection, final String baseRoot, final String baseCl,
                                        final String currentRoot, final String currentCl) {
        try {
            List<IFileDiff> fileDiffs = diffTrees(p4Connection, baseRoot, baseCl, currentRoot, currentCl);
            boolean baseSeen = false;
            boolean currentSeen = false;
            for (IFileDiff fileDiff : fileDiffs) {
                IFileDiff.Status status = fileDiff.getStatus();
                if (status == null) {
                    continue;
                }
                baseSeen |= status != IFileDiff.Status.RIGHT_ONLY;
                currentSeen |= status != IFileDiff.Status.LEFT_ONLY;
            }
            if (baseSeen) {
                treeChangelists.put(treeKey(baseRoot, baseCl), baseCl);
            }
            if (currentSeen) {
                treeChangelists.put(treeKey(currentRoot, currentCl), currentCl);
            }
            String basePin = treeChangelist(p4Connection, baseRoot, baseCl);
            String currentPin = basePin == null ? null : treeChangelist(p4Connection, currentRoot, currentCl);
            if (basePin == null || currentPin == null) {
                log.info("{} held no file at {} and has no change after it; it cannot be compared with {}.",
                        basePin == null ? baseRoot : currentRoot, basePin == null ? baseCl : currentCl,
                        basePin == null ? currentRoot : baseRoot);
                return null;
            }
            if (basePin.equals(baseCl) && currentPin.equals(currentCl)) {
                return new TreeComparison(fileDiffs, baseCl, currentCl);
            }
            log.info("Comparing {}@{} with {}@{} instead of at {} and {}: a tree that held no file at its recorded "
                    + "changelist is compared at its first change after it.",
                    baseRoot, basePin, currentRoot, currentPin, baseCl, currentCl);
            return new TreeComparison(diffTrees(p4Connection, baseRoot, basePin, currentRoot, currentPin),
                    basePin, currentPin);
        } catch (P4JavaException e) {
            log.warn("Comparing {}@{} with {}@{} failed: {}", baseRoot, baseCl, currentRoot, currentCl,
                    e.getMessage());
            return null;
        }
    }

    /**
     * Run one quiet {@code p4 diff2} between two trees at two changelists.
     *
     * @param p4Connection the Perforce connection
     * @param baseRoot the base tree's depot root
     * @param baseCl the changelist to read the base tree at
     * @param currentRoot the current tree's depot root
     * @param currentCl the changelist to read the current tree at
     * @return the differing files, empty when none (never null)
     * @throws P4JavaException when the server call fails
     */
    private static List<IFileDiff> diffTrees(final P4Connection p4Connection, final String baseRoot,
                                             final String baseCl, final String currentRoot, final String currentCl)
            throws P4JavaException {
        List<IFileDiff> fileDiffs = p4Connection.getServer().getFileDiffs(
                FileSpecBuilder.makeFileSpecList(baseRoot + "/...@" + baseCl).get(0),
                FileSpecBuilder.makeFileSpecList(currentRoot + "/...@" + currentCl).get(0),
                null, new GetFileDiffsOptions().setQuiet(true));
        return fileDiffs != null ? fileDiffs : Collections.<IFileDiff>emptyList();
    }

    /**
     * Find the changelist to read a tree at. That is the given changelist when the tree held a
     * file there, otherwise the tree's first change after it. Memoized per tree and changelist,
     * so a window comparison and the content loaded for it ask the server once.
     *
     * @param p4Connection the Perforce connection
     * @param root the tree's depot root
     * @param cl the changelist the tree is recorded at
     * @return the changelist to read the tree at, or null when it held no file at {@code cl} and
     *         has no change after it
     * @throws P4JavaException when a server call fails (nothing is memoized then)
     */
    private String treeChangelist(final P4Connection p4Connection, final String root, final String cl)
            throws P4JavaException {
        String key = treeKey(root, cl);
        String known = treeChangelists.get(key);
        if (known == null) {
            known = hasFilesAt(p4Connection, root, cl) ? cl : firstChangeAfter(p4Connection, root, cl);
            treeChangelists.put(key, known != null ? known : NO_TREE);
        }
        return NO_TREE.equals(known) ? null : known;
    }

    /**
     * Build the {@link #treeChangelists} key for a tree at a changelist.
     *
     * @param root the tree's depot root
     * @param cl the changelist
     * @return the key
     */
    private static String treeKey(final String root, final String cl) {
        return root + "@" + cl;
    }

    /**
     * Whether a depot tree held an undeleted file at a changelist, with one {@code p4 files -e -m1}.
     * The server answers a tree with no file there with an error spec.
     *
     * @param p4Connection the Perforce connection
     * @param root the tree's depot root
     * @param cl the changelist to check it at
     * @return true when the tree held a file at {@code cl}
     * @throws P4JavaException when the server call fails
     */
    private static boolean hasFilesAt(final P4Connection p4Connection, final String root, final String cl)
            throws P4JavaException {
        List<IFileSpec> specs = p4Connection.getServer().getDepotFiles(
                FileSpecBuilder.makeFileSpecList(root + "/...@" + cl), new GetDepotFilesOptions("-e", "-m1"));
        if (specs != null) {
            for (IFileSpec spec : specs) {
                if (spec != null && spec.getOpStatus() == FileSpecOpStatus.VALID && spec.getDepotPathString() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Find a tree's first submitted change after a changelist, with one
     * {@code p4 changes -s submitted -r -m1 <root>/...@>CL,#head}. {@code -m1} applies after
     * {@code -r}, so this is the oldest change in the range. The command is sent with explicit
     * argv so the range reaches the server verbatim.
     *
     * @param p4Connection the Perforce connection
     * @param root the tree's depot root
     * @param cl the changelist to look after
     * @return the change number, or null when the tree has no change after {@code cl}
     * @throws P4JavaException when the server call fails
     */
    private static String firstChangeAfter(final P4Connection p4Connection, final String root, final String cl)
            throws P4JavaException {
        List<Map<String, Object>> rows = p4Connection.getServer().execMapCmdList("changes",
                new String[]{"-s", "submitted", "-r", "-m1", root + "/...@>" + cl + ",#head"}, null);
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                Object change = row.get("change");
                if (change != null) {
                    return change.toString();
                }
            }
        }
        return null;
    }

    /**
     * Whether a depot path lies below any of the given roots.
     *
     * @param depotPath the depot path to test
     * @param roots the depot roots
     * @param caseSensitive whether the server compares paths case-sensitively
     * @return true when the path is below one of the roots
     */
    private static boolean isBelowAny(final String depotPath, final Set<String> roots, final boolean caseSensitive) {
        for (String root : roots) {
            if (pathBelowRoot(depotPath, root, caseSensitive) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Load the "before" and "after" content of workspace-relative paths under a relocated tree:
     * the "before" side from the same path below the baseline location at the baseline changelist,
     * by depot path (the baseline location need not be in the client view), and the "after" side
     * from the current location at head. Paths under the trees are read at the changelists the trees
     * were compared at (see {@link #compareTrees}); other paths at the baseline and head changelists.
     * One {@code p4 where} plus one existence query and one batched {@code p4 print} per side and
     * changelist.
     *
     * @param p4Context the Perforce context for the publishing workspace
     * @param paths the workspace-relative paths to load, under the current location
     * @param baseLocation the baseline build's tree root (depot path)
     * @param baseCl the changelist the baseline build was published at
     * @param currentLocation the publishing build's tree root (depot path)
     * @return one entry per requested path; a side is null when the file does not exist there, and
     *         a path outside the current location has its "before" side read at the same path
     */
    Map<String, FileContentPair> loadFileContentsFromLocation(final P4Context p4Context, final Set<String> paths,
                                                              final String baseLocation, final String baseCl,
                                                              final String currentLocation) {
        Map<String, FileContentPair> contents = new HashMap<>();
        if (paths.isEmpty()) {
            return contents;
        }
        P4Connection p4Connection = p4Context.getP4Connection();
        boolean caseSensitive = p4Connection.getServer().isCaseSensitive();
        Map<String, String> depotPathByPath = resolveDepotPaths(p4Connection, paths,
                buildWorkspaceRootPrefix(p4Connection));
        String headCl = p4Context.getHeadCL();
        String baseTreeCl = readableChangelist(p4Connection, baseLocation, baseCl);
        String currentTreeCl = readableChangelist(p4Connection, currentLocation, headCl);
        Map<String, String> baseDepotPathByPath = new HashMap<>();
        Map<String, List<String>> oldByRevision = new LinkedHashMap<>();
        Map<String, List<String>> newByRevision = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : depotPathByPath.entrySet()) {
            String depotPath = entry.getValue();
            String relocated = relocate(depotPath, currentLocation, baseLocation, caseSensitive);
            String baseDepotPath = relocated != null ? relocated : depotPath;
            baseDepotPathByPath.put(entry.getKey(), baseDepotPath);
            oldByRevision.computeIfAbsent(atChangelist(relocated != null ? baseTreeCl : baseCl),
                    r -> new ArrayList<>()).add(baseDepotPath);
            newByRevision.computeIfAbsent(atChangelist(relocated != null ? currentTreeCl : headCl),
                    r -> new ArrayList<>()).add(depotPath);
        }

        Map<String, String> oldByDepotPath = printByRevision(p4Connection, oldByRevision);
        Map<String, String> newByDepotPath = printByRevision(p4Connection, newByRevision);
        for (String path : paths) {
            String depotPath = depotPathByPath.get(path);
            String baseDepotPath = baseDepotPathByPath.get(path);
            contents.put(path, new FileContentPair(baseDepotPath != null ? oldByDepotPath.get(baseDepotPath) : null,
                    depotPath != null ? newByDepotPath.get(depotPath) : null));
        }
        return contents;
    }

    /**
     * Find the changelist to read a tree's content at: where it was compared, if a comparison or an
     * earlier call settled that, otherwise as {@link #treeChangelist} finds it. A tree with no file
     * at its changelist and no change after it, or a failed query, is read at its recorded
     * changelist, where its files are absent (null content, as before).
     *
     * @param p4Connection the Perforce connection
     * @param root the tree's depot root
     * @param cl the changelist the tree is recorded at
     * @return the changelist to read the tree at
     */
    private String readableChangelist(final P4Connection p4Connection, final String root, final String cl) {
        try {
            String treeCl = treeChangelist(p4Connection, root, cl);
            return treeCl != null ? treeCl : cl;
        } catch (P4JavaException e) {
            log.warn("Could not find where {} holds files at or after {}; reading it at {}: {}", root, cl, cl,
                    e.getMessage());
            return cl;
        }
    }

    /**
     * Print depot paths grouped by revision, one existence query and one batched print per revision.
     *
     * @param p4Connection the Perforce connection
     * @param depotPathsByRevision the depot paths to print, by revision specifier
     * @return content keyed by depot path, for the paths that exist at their revision
     */
    private Map<String, String> printByRevision(final P4Connection p4Connection,
                                                final Map<String, List<String>> depotPathsByRevision) {
        Map<String, String> contentByDepotPath = new HashMap<>();
        for (Map.Entry<String, List<String>> group : depotPathsByRevision.entrySet()) {
            contentByDepotPath.putAll(printExistingDepotFiles(p4Connection, group.getValue(), group.getKey()));
        }
        return contentByDepotPath;
    }

    /**
     * Move a depot file from below one root to the same path below another.
     *
     * @param depotFile the depot file, or null
     * @param fromRoot the root it lies under
     * @param toRoot the root to move it under
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @return the file below {@code toRoot}, or null when it is not under {@code fromRoot}
     */
    private static String relocate(final String depotFile, final String fromRoot, final String toRoot,
                                   final boolean caseSensitive) {
        String below = pathBelowRoot(depotFile, fromRoot, caseSensitive);
        return below != null ? toRoot + "/" + below : null;
    }

    /**
     * Load the "before" and "after" content of the given workspace-root-relative paths (the
     * form {@link #getChangedFilePaths} returns). Each path is resolved to its depot path through
     * the client view with one {@code p4 where} call. For the CL range the "before" side is
     * printed at {@code baseCl} and the "after" side at head; for local changes the "before" side
     * is printed at the workspace's {@link #HAVE_REVISION have revision} and the "after" side is
     * the working-copy file on disk. Each printed side
     * is one {@code p4 files} existence query plus one batched {@code p4 print}, regardless of
     * how many paths are requested.
     *
     * @param p4Context the Perforce context (connection + head CL).
     * @param paths the workspace-root-relative, forward-slash paths to load.
     * @param baseCl the stored changelist the mapping is valid for (the CL-range "before");
     *               ignored when {@code checkLocalChanges} is {@code true}.
     * @param checkLocalChanges whether to compare head against the working copy.
     * @return one entry per requested path; a side is {@code null} when the file does not exist
     *         there. A path the client view does not map has no depot side, so only its
     *         working-copy side (local changes) can be non-null.
     */
    Map<String, FileContentPair> loadFileContents(final P4Context p4Context, final Set<String> paths,
                                                  final String baseCl, final boolean checkLocalChanges) {
        Map<String, FileContentPair> contents = new HashMap<>();
        if (paths.isEmpty()) {
            return contents;
        }

        P4Connection p4Connection = p4Context.getP4Connection();
        String workspaceRootPrefix = buildWorkspaceRootPrefix(p4Connection);
        Map<String, String> depotPathByPath = resolveDepotPaths(p4Connection, paths, workspaceRootPrefix);

        Map<String, String> oldByDepotPath;
        Map<String, String> newByDepotPath;
        if (checkLocalChanges) {
            oldByDepotPath = printExistingDepotFiles(p4Connection, depotPathByPath.values(), HAVE_REVISION);
            newByDepotPath = null;
        } else {
            oldByDepotPath = printExistingDepotFiles(p4Connection, depotPathByPath.values(), atChangelist(baseCl));
            newByDepotPath = printExistingDepotFiles(p4Connection, depotPathByPath.values(),
                    atChangelist(p4Context.getHeadCL()));
        }

        for (String path : paths) {
            String depotPath = depotPathByPath.get(path);
            String oldContent = depotPath != null ? oldByDepotPath.get(depotPath) : null;
            String newContent = checkLocalChanges
                    ? readWorkspaceFile(workspaceRootPrefix + path)
                    : (depotPath != null ? newByDepotPath.get(depotPath) : null);
            contents.put(path, new FileContentPair(oldContent, newContent));
        }
        return contents;
    }

    /**
     * Resolve workspace-root-relative paths to depot paths through the client view with a single
     * {@code p4 where} call. Each where-result is matched back to the requested path by
     * relativizing its local path against the workspace root. Entries with no depot path (the
     * overridden line of a layered client view) or no local path are ignored, so paths the view
     * does not map are absent from the result.
     *
     * @param p4Connection the Perforce connection.
     * @param paths the workspace-root-relative paths to resolve.
     * @param workspaceRootPrefix the normalised workspace root prefix (see {@link #buildWorkspaceRootPrefix}).
     * @return depot path keyed by requested path, for the paths the client view maps.
     */
    private Map<String, String> resolveDepotPaths(final P4Connection p4Connection, final Set<String> paths,
                                                  final String workspaceRootPrefix) {
        List<String> localPaths = new ArrayList<>(paths.size());
        for (String path : paths) {
            localPaths.add(workspaceRootPrefix + path);
        }

        Map<String, String> depotPathByPath = new HashMap<>();
        try {
            List<IFileSpec> whereFileSpecs = p4Connection.getClient().where(FileSpecBuilder.makeFileSpecList(localPaths));
            for (IFileSpec whereFileSpec : whereFileSpecs) {
                String depotPath = whereFileSpec.getDepotPathString();
                String localPath = whereFileSpec.getLocalPathString();
                if (depotPath == null || localPath == null) {
                    continue;
                }
                String normalizedLocalPath = localPath.replace('\\', '/');
                if (!normalizedLocalPath.startsWith(workspaceRootPrefix)) {
                    continue;
                }
                String path = normalizedLocalPath.substring(workspaceRootPrefix.length());
                if (paths.contains(path)) {
                    depotPathByPath.put(path, depotPath);
                }
            }
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }

        if (depotPathByPath.size() < paths.size()) {
            Set<String> unmapped = new HashSet<>(paths);
            unmapped.removeAll(depotPathByPath.keySet());
            log.debug("Paths not mapped in the client view, loaded with no content: {}", unmapped);
        }
        return depotPathByPath;
    }

    /**
     * Print the content of the given depot paths at a revision, skipping paths that do not
     * exist there. Existence is checked first with one {@code p4 files} query: a path missing at
     * the revision comes back with no depot path, and a path whose revision is a delete has no
     * content to print. The remaining paths are fetched in one batched {@code p4 print}.
     *
     * @param p4Connection the Perforce connection.
     * @param depotPaths the depot paths to print.
     * @param revision the revision specifier appended to each depot path, e.g. {@code @1234}
     *                 or {@link #HAVE_REVISION}.
     * @return content keyed by depot path, for the paths that exist at {@code revision}.
     */
    private Map<String, String> printExistingDepotFiles(final P4Connection p4Connection,
                                                        final Collection<String> depotPaths, final String revision) {
        if (depotPaths.isEmpty()) {
            return Collections.emptyMap();
        }

        List<String> annotatedPaths = new ArrayList<>(depotPaths.size());
        for (String depotPath : depotPaths) {
            annotatedPaths.add(depotPath + revision);
        }

        Set<String> requestedDepotPaths = new HashSet<>(depotPaths);
        List<String> existingDepotPaths = new ArrayList<>();
        try {
            List<IFileSpec> fileSpecs = p4Connection.getServer().getDepotFiles(
                    FileSpecBuilder.makeFileSpecList(annotatedPaths), false);
            if (fileSpecs != null) {
                for (IFileSpec fileSpec : fileSpecs) {
                    String depotPath = fileSpec.getDepotPathString();
                    if (depotPath != null && requestedDepotPaths.contains(depotPath) && !isDeletedRevision(fileSpec)) {
                        existingDepotPaths.add(depotPath);
                    }
                }
            }
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }

        if (existingDepotPaths.isEmpty()) {
            return Collections.emptyMap();
        }
        return printDepotFilesAtRevision(p4Connection, existingDepotPaths, revision, "content by path at " + revision);
    }

    /**
     * For locally opened files, find the ones whose synced revision ({@code #have}) differs from
     * their revision at the stored changelist, and the submitted changelists that make up the
     * difference. One batched {@code p4 files -a} call covers every file with two ranges each:
     * {@code <depotPath>#>have,@<baseCl>} lists the revisions the stored changelist has after the
     * synced one (behind), and {@code <depotPath>@>baseCl,#have} lists the synced revisions after
     * the stored changelist (ahead). At most one of the two is non-empty for a file, and each
     * revision is assigned to a side by whether its changelist is after {@code baseCl}. The check
     * is per file rather than against the workspace head changelist, so it also catches a single
     * file synced to a different revision than the rest of the workspace.
     *
     * <p>The command is sent with {@code execMapCmdList} and explicit argv, as {@code p4 print}
     * is (see {@link #loadFileSpecsContentIntoDiffContext}), so the revision ranges reach the
     * server verbatim instead of being parsed into p4java file specs.
     *
     * @param p4Context the Perforce context (connection + head CL).
     * @param baseCl the changelist the stored mapping was built at.
     * @param localDiffs the locally opened files to check; their fetch keys are depot paths.
     * @return the drift of each drifted file keyed by depot path, with changelist numbers oldest
     *         first.
     */
    MappingDrift findMappingDrift(final P4Context p4Context, final String baseCl,
                                  final Collection<SourceFileDiffContext> localDiffs) {
        if (localDiffs.isEmpty()) {
            return MappingDrift.none();
        }

        List<String> argv = new ArrayList<>(localDiffs.size() * 2 + 1);
        argv.add("-a");
        for (SourceFileDiffContext diff : localDiffs) {
            argv.add(diff.getVcsFetchKey() + "#>have," + atChangelist(baseCl));
            argv.add(diff.getVcsFetchKey() + "@>" + baseCl + "," + HAVE_REVISION);
        }

        List<Map<String, Object>> results;
        try {
            results = p4Context.getP4Connection().getServer().execMapCmdList("files",
                    argv.toArray(new String[0]), null);
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }

        // A range with no revisions comes back as an error entry ("no revision(s) after that
        // revision", "no file(s) at that changelist number", "file(s) not on client"), which
        // carries no depotFile/change and is skipped.
        int base = Integer.parseInt(baseCl);
        Map<String, TreeSet<Integer>> notInWorkspaceByDepotPath = new LinkedHashMap<>();
        Map<String, TreeSet<Integer>> notInMappingByDepotPath = new LinkedHashMap<>();
        if (results != null) {
            for (Map<String, Object> result : results) {
                Object depotFile = result.get("depotFile");
                Object change = result.get("change");
                if (depotFile != null && change != null) {
                    int cl = Integer.parseInt(change.toString());
                    Map<String, TreeSet<Integer>> side = cl > base ? notInMappingByDepotPath : notInWorkspaceByDepotPath;
                    side.computeIfAbsent(depotFile.toString(), key -> new TreeSet<>()).add(cl);
                }
            }
        }

        Map<String, MappingDrift.FileDrift> driftByDepotPath = new LinkedHashMap<>();
        for (SourceFileDiffContext diff : localDiffs) {
            String depotPath = diff.getVcsFetchKey();
            List<String> notInWorkspace = toChangeIds(notInWorkspaceByDepotPath.get(depotPath));
            List<String> notInMapping = toChangeIds(notInMappingByDepotPath.get(depotPath));
            if (!notInWorkspace.isEmpty() || !notInMapping.isEmpty()) {
                driftByDepotPath.put(depotPath, new MappingDrift.FileDrift(notInWorkspace, notInMapping));
            }
        }
        return MappingDrift.of(driftByDepotPath);
    }

    /**
     * Convert a sorted set of changelist numbers to change id strings.
     *
     * @param changelists the changelist numbers in ascending order; {@code null} for none.
     * @return the changelists as strings, oldest first; empty when {@code changelists} is {@code null}.
     */
    private static List<String> toChangeIds(final TreeSet<Integer> changelists) {
        if (changelists == null) {
            return Collections.emptyList();
        }
        return changelists.stream().map(String::valueOf).collect(Collectors.toList());
    }

    /**
     * Build the revision specifier for a changelist, e.g. {@code @1234}, for appending to a
     * depot path.
     *
     * @param cl the changelist number.
     * @return the {@code @<cl>} revision specifier.
     */
    private static String atChangelist(final String cl) {
        return "@" + cl;
    }

    /**
     * Check whether a {@code p4 files} result names a revision with no content: the head action
     * at the queried changelist removed the file.
     *
     * @param fileSpec the file spec returned by {@code getDepotFiles}.
     * @return {@code true} when the revision is a delete, move/delete or purge.
     */
    private boolean isDeletedRevision(final IFileSpec fileSpec) {
        FileAction action = fileSpec.getAction();
        return action == FileAction.DELETE || action == FileAction.MOVE_DELETE || action == FileAction.PURGE;
    }

    /**
     * Read a working-copy file as UTF-8.
     *
     * @param localPath the absolute local path of the file.
     * @return the file content, or {@code null} when no file exists at that path.
     */
    private String readWorkspaceFile(final String localPath) {
        File file = new File(localPath);
        if (!file.isFile()) {
            return null;
        }
        try {
            return FileUtils.readFileToString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new VCSAnalyzerException(e);
        }
    }

    /**
     * Name the directory {@link #getChangedFilePaths} relativizes local paths against: the
     * client's configured root. Read from the client spec loaded on connect, with no server call.
     *
     * @param p4Context object used to hold data about a Perforce server being analysed by Tia.
     * @return the client root, or null when the client has none
     */
    protected String getWorkspaceRoot(final P4Context p4Context) {
        String root = p4Context.getP4Connection().getClient().getRoot();
        return root == null || root.trim().isEmpty() ? null : root;
    }

    /**
     * Build the forward-slash, trailing-slash-terminated workspace root prefix used to
     * relativize local file paths, from the client's configured root directory.
     *
     * @param p4Connection the Perforce connection whose client root to use.
     * @return the normalised root prefix, e.g. {@code /Users/me/ws/} or {@code C:/ws/}.
     */
    private String buildWorkspaceRootPrefix(final P4Connection p4Connection) {
        String root = p4Connection.getClient().getRoot().replace('\\', '/');
        return root.endsWith("/") ? root : root + "/";
    }

    /**
     * The changelists a submitted-range diff covers, given the stored changelist and the workspace
     * head. Normally the head is ahead and the range is {@code stored+1..head}. When the head is
     * behind the stored changelist - an older build rebuilt, for example - the range is
     * {@code head+1..stored} and {@link #isReversed()} is set: the files changed in it are exactly
     * the files that differ between the stored version and the head, and walking them newest first
     * with each action inverted gives the change from the stored version to the head. See the
     * "Persist flow and crash safety" chapter in {@code WIKI.md}.
     */
    static final class ChangelistRange {
        private final int from;
        private final int to;
        private final boolean reversed;

        /**
         * @param from the first changelist in the range, inclusive
         * @param to the last changelist in the range, inclusive
         * @param reversed whether the head is behind the stored changelist
         */
        private ChangelistRange(final int from, final int to, final boolean reversed) {
            this.from = from;
            this.to = to;
            this.reversed = reversed;
        }

        /**
         * Work out the range between the stored changelist and the head. The stored changelist
         * itself is never included when the head is ahead (it was already analysed), and the head
         * itself is never included when the head is behind (it's the version being compared to).
         *
         * @param baseCl the changelist stored in the mapping
         * @param headCl the workspace head changelist
         * @return the range, or {@code null} when the head is at the stored changelist
         */
        static ChangelistRange between(final String baseCl, final String headCl) {
            int base = Integer.parseInt(baseCl);
            int head = Integer.parseInt(headCl);
            if (base == head) {
                return null;
            }
            return base < head
                    ? new ChangelistRange(base + 1, head, false)
                    : new ChangelistRange(head + 1, base, true);
        }

        /** @return the first changelist in the range, inclusive */
        int getFrom() {
            return from;
        }

        /** @return the last changelist in the range, inclusive */
        int getTo() {
            return to;
        }

        /** @return true when the head is behind the stored changelist */
        boolean isReversed() {
            return reversed;
        }

        /** @return the range as a Perforce revision range, {@code <from>,<to>} */
        String toRevisionRange() {
            return from + "," + to;
        }
    }

    /**
     * Query Perforce for every file changed between the stored changelist and the workspace
     * head, in either direction (see {@link ChangelistRange}). Mirrors the submit-range query in
     * {@link #getSourceFilesImpactedFromPreviousSubmit} but applies no file-type or source-dir
     * filter. Returns an empty list when the workspace head is already at {@code baseCl}.
     *
     * <p>The range is queried in client syntax ({@code //<client>/...}) rather than stream
     * syntax, so the server expands the whole client view - including stream
     * {@code import}/overlay paths whose depot location lives outside the stream. A
     * stream-scoped query would silently omit submitted changes to those files.
     *
     * @param p4Connection the Perforce connection.
     * @param baseCl the previously stored changelist value.
     * @param headCl the current head changelist value.
     * @return list of changed file specs (may contain duplicate depot paths for files changed
     *         in multiple CLs in the range; the caller deduplicates via {@link java.util.Set}).
     * @throws P4JavaException if the underlying P4 call fails.
     */
    private List<IFileSpec> getRangeChangedFileSpecs(final P4Connection p4Connection,
                                                     final String baseCl, final String headCl)
            throws P4JavaException {
        ChangelistRange range = ChangelistRange.between(baseCl, headCl);
        if (range == null) {
            return Collections.emptyList();
        }
        String clientName = p4Connection.getClient().getName();
        String filePaths = "//" + clientName + "/...@" + range.toRevisionRange();
        List<IFileSpec> changedFiles = p4Connection.getServer().getDepotFiles(
                FileSpecBuilder.makeFileSpecList(filePaths), true);
        return (changedFiles != null) ? changedFiles : Collections.emptyList();
    }

    /**
     * Query Perforce for every file currently opened in the client's workspace. Mirrors the
     * local-changes query in {@link #getSourceFilesImpactedFromLocalChanges} but applies no
     * file-type or source-dir filter.
     *
     * @param p4Connection the Perforce connection.
     * @return list of opened file specs (extended file specs; depot path read via
     *         {@link IFileSpec#getDepotPathString()}).
     * @throws P4JavaException if the underlying P4 call fails.
     */
    private List<IExtendedFileSpec> getLocalChangedFileSpecs(final P4Connection p4Connection)
            throws P4JavaException {
        GetExtendedFilesOptions options = new GetExtendedFilesOptions();
        FileStatOutputOptions fstatOutputOptions = new FileStatOutputOptions();
        fstatOutputOptions.setOpenedFiles(true);
        options.setOutputOptions(fstatOutputOptions);
        List<IExtendedFileSpec> opened = p4Connection.getServer().getExtendedFiles(
                FileSpecBuilder.makeFileSpecList("//..."), options);
        return (opened != null) ? opened : Collections.emptyList();
    }

    /**
     * Find the P4 file spec for each source and test file directory. This gives us both the depot path and local path.
     * <p>{@code p4 where} returns one entry per client-view line that touches each queried path.
     * A path covered by overlapping view lines (a broad mapping re-sourced by a later, more
     * specific line) comes back with the overridden line flagged as unmapped - a leading {@code -}
     * in the CLI - which p4java represents with a {@code null} depot path. Layered client views
     * therefore routinely return a null-depot entry alongside the real winning mapping, so those
     * null entries must be filtered out before the downstream depot-path matching in
     * {@code isFileInSourceOrTestDir} and {@code convertDepotPathToTiaPath} dereferences them.
     *
     * <p>The entries are grouped by their resolved client-side path so the filtering can classify
     * each queried directory into one of three buckets:
     * <ul>
     *   <li>it has a valid winning mapping and is present in this workspace - keep it (silently
     *       dropping any override entries);</li>
     *   <li>it resolved to no valid mapping at all (not in the client view) - skip it and log a
     *       WARN, because this usually indicates a client-view or configuration problem worth
     *       fixing;</li>
     *   <li>it is mapped in the client view but not present in this workspace - skip it and log a
     *       WARN, because its content can't be read to diff. This happens either because the
     *       directory isn't synced (for example a restricted library the machine has lost access
     *       to) or because the configured sub-directory doesn't exist for that project (for
     *       example a DB project whose sources live under {@code src/main/resources} and which has
     *       no {@code src/main/java}).</li>
     * </ul>
     * Each skipped bucket is logged once naming every affected directory, rather than once per
     * directory, to keep the output readable when many libraries are unavailable.
     *
     * <p>Trailing path separators are trimmed from each queried directory before it is handed to
     * {@code p4 where}. A trailing {@code /} or {@code \} makes p4java's path parsing fail with a
     * "Null directory (//) not allowed" error, turning an otherwise resolvable directory into an
     * error spec (and emitting p4java's own error line). The tracked-library directories in
     * particular arrive with a trailing slash from their configured coordinates.
     *
     * @param p4Connection the Perforce connection being used for the analysis.
     * @param sourceAndTestFiles the list of source and test directories for the source project being analysed
     * @return list of p4 file specs representing the source and test directories, each with a non-null depot path
     */
    private List<IFileSpec> getSourceAndTestFilesSpecs(final P4Connection p4Connection, final List<String> sourceAndTestFiles){
        List<String> sanitizedPaths = new ArrayList<>();
        for (String path : sourceAndTestFiles){
            if (path == null){
                continue;
            }
            String trimmed = path.trim();
            while (trimmed.length() > 1 && (trimmed.endsWith("/") || trimmed.endsWith("\\"))){
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            if (!trimmed.isEmpty()){
                sanitizedPaths.add(trimmed);
            }
        }

        List<IFileSpec> fileSpecs;
        try {
            fileSpecs = p4Connection.getClient().where(FileSpecBuilder.makeFileSpecList(sanitizedPaths));
        } catch (ConnectionException | AccessException e) {
            throw new VCSAnalyzerException(e);
        }

        // Group by the resolved client-side path so overlapping-view override entries (null depot)
        // are collapsed with their winning mapping for the same directory. preserve iteration order.
        Map<String, List<IFileSpec>> specsByPath = fileSpecs.stream()
                .collect(Collectors.groupingBy(P4DiffAnalyzer::whereResultKey, LinkedHashMap::new, Collectors.toList()));

        List<IFileSpec> mappedSpecs = new ArrayList<>();
        List<String> notMappedDirs = new ArrayList<>();
        List<String> notSyncedDirs = new ArrayList<>();

        for (Map.Entry<String, List<IFileSpec>> entry : specsByPath.entrySet()){
            List<IFileSpec> validSpecs = entry.getValue().stream()
                    .filter(fileSpec -> fileSpec.getDepotPathString() != null)
                    .collect(Collectors.toList());

            if (validSpecs.isEmpty()){
                // No client-view line maps this directory to a depot path - it's not in the client view.
                notMappedDirs.add(entry.getKey());
            } else if (!isMappedDirSyncedLocally(validSpecs)){
                // Mapped in the client view but absent from the local workspace (not synced). Its
                // content can't be read to diff, so drop it rather than fail downstream.
                notSyncedDirs.add(entry.getKey());
            } else {
                mappedSpecs.addAll(validSpecs);
            }
        }

        if (!notMappedDirs.isEmpty()){
            log.warn("Skipping {} configured source/test/library director(y/ies) not mapped in the P4 client " +
                    "view so their changes won't be tracked by Tia: {}", notMappedDirs.size(), notMappedDirs);
        }
        if (!notSyncedDirs.isEmpty()){
            // These directories ARE mapped in the client view but aren't present in the local
            // workspace, so their content can't be read to diff and they're skipped. This happens
            // when a directory isn't synced (e.g. a restricted library the machine has lost access
            // to - worth surfacing on a build machine) or when the configured sub-directory simply
            // doesn't exist for that project (e.g. a DB project whose sources are SQL under
            // src/main/resources and which has no src/main/java - a likely config issue). Both are
            // worth a warning; it's grouped into a single line to avoid one message per directory.
            log.warn("Skipping {} configured source/test/library director(y/ies) mapped in the P4 client view " +
                    "but not present in the local workspace (not synced, or the configured directory doesn't " +
                    "exist) so their changes won't be tracked by Tia: {}", notSyncedDirs.size(), notSyncedDirs);
        }

        return mappedSpecs;
    }

    /**
     * Decide whether a directory that has a valid client-view mapping is actually synced into the
     * local workspace, so that mapped-but-unavailable directories (for example restricted
     * libraries the user has no access to on this machine) can be skipped instead of failing when
     * their content is later read for diffing.
     *
     * <p>{@code p4 where} reports the workspace local path from the client view regardless of sync
     * state, so the on-disk presence of that local path is used as the signal. If a valid spec
     * reports a local path that exists on disk the directory is treated as synced. If local paths
     * are reported but none exist the directory is treated as not synced. If no local path is
     * reported at all the sync state can't be determined, so it is kept (treated as synced) to
     * avoid dropping a directory on incomplete information.
     *
     * @param validSpecs the {@code p4 where} specs for a directory that all have a non-null depot path
     * @return true if the directory is synced locally (or its sync state can't be determined), false if it is mapped but not synced
     */
    private static boolean isMappedDirSyncedLocally(final List<IFileSpec> validSpecs){
        boolean anyLocalPath = false;
        for (IFileSpec spec : validSpecs){
            String localPath = spec.getLocalPathString();
            if (localPath != null){
                anyLocalPath = true;
                if (new File(localPath).exists()){
                    return true;
                }
            }
        }
        return !anyLocalPath;
    }

    /**
     * Derive a stable grouping key for a {@code p4 where} result so all entries resolving to the
     * same workspace directory (the winning mapping plus any overridden/unmapped entries) are
     * grouped together, and so the WARN for a fully-unmapped directory names the directory.
     *
     * <p>Prefers the local path, then the client path, then the original queried path, then the
     * depot path. When {@code p4 where} can't resolve a directory at all (not under the client
     * root, or not in the client view) p4java returns an error/info spec with every path field
     * null but a descriptive {@link IFileSpec#getStatusMessage() status message} that names the
     * offending path - so that is used as the final fallback before {@code <unknown>}. Never
     * returns null so it is safe as a grouping classifier.
     *
     * @param fileSpec the {@code p4 where} result spec
     * @return a non-null key identifying the queried directory the spec resolves to
     */
    static String whereResultKey(IFileSpec fileSpec){
        if (fileSpec.getLocalPathString() != null){
            return fileSpec.getLocalPathString();
        }
        if (fileSpec.getClientPathString() != null){
            return fileSpec.getClientPathString();
        }
        if (fileSpec.getOriginalPathString() != null){
            return fileSpec.getOriginalPathString();
        }
        if (fileSpec.getDepotPathString() != null){
            return fileSpec.getDepotPathString();
        }
        if (fileSpec.getStatusMessage() != null && !fileSpec.getStatusMessage().trim().isEmpty()){
            return fileSpec.getStatusMessage().trim();
        }
        return "<unknown>";
    }

    /**
     * Find all the source code files that differ between the changelist stored in the mapping and
     * the workspace head. Normally the head is ahead and the changelists {@code baseCl+1..clTo}
     * are analysed. When the head is behind the stored changelist (an older build rebuilt, for
     * example) the changelists {@code clTo+1..baseCl} are analysed in reverse, so the result is
     * still the change from the stored version to the head - see {@link ChangelistRange}.
     *
     * @param p4Context object used to hold data about a Perforce server being analysed by Tia.
     * @param baseCl the current changelist stored in the mapping
     * @param clTo the workspace head changelist
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the source project being analysed
     * @return map keyed by the old file path (or new path for new files) and the value being the SourceFileDiffContext
     */
    private Set<SourceFileDiffContext> getChangesSinceLastRunCL(P4Context p4Context, String baseCl, String clTo,
                                                                List<IFileSpec> sourceAndTestFilesSpecs){
        Map<String, SourceFileDiffContext> sourceFileDiffContexts;

        ChangelistRange range = ChangelistRange.between(baseCl, clTo);
        if (range == null){
            log.info("Workspace Head is at the same version tracked by Tia, no submitted differences to check for.");
            return new HashSet<>();
        }
        if (range.isReversed()) {
            log.info("The workspace head {} is behind the stored changelist {}: diffing the stored version "
                    + "against the head over the changelists in between.", clTo, baseCl);
        }

        sourceFileDiffContexts = getSourceFilesImpactedFromPreviousSubmit(p4Context.getP4Connection(),
                Integer.toString(range.getFrom()), Integer.toString(range.getTo()), sourceAndTestFilesSpecs,
                range.isReversed());
        boolean caseSensitive = p4Context.getP4Connection().getServer().isCaseSensitive();
        log.info("Source files found in the commit range: {}", sourceFileDiffContexts.keySet().stream().map( key ->
                convertDepotPathToTiaPath(key, sourceAndTestFilesSpecs, caseSensitive)).collect(Collectors.toList()));

        // Content is loaded by the caller (loadContentForDiffContexts) so it can be deferred to a
        // chosen subset; this method returns the diff list only.
        return new HashSet<>(sourceFileDiffContexts.values());
    }

    /**
     * Find every file changed in the changelist range {@code clFrom..clTo} and build the
     * corresponding {@link SourceFileDiffContext} entries.
     *
     * <p>Resolves the file changes in a single {@code p4 files -a //<client>/...@clFrom,clTo}
     * round-trip via {@link com.perforce.p4java.server.IOptionsServer#getDepotFiles} with
     * {@code allRevs=true}. The {@code allRevs} flag tells Perforce to return <em>every</em>
     * revision of each file <strong>within the CL range</strong> (not every revision ever) -
     * so a file that was added and then edited in the range appears twice in the result, once
     * for the ADD CL and once for the EDIT CL. {@code sortFileChanges} (called inside
     * {@link #buildDiffContextsForFileSpecs}) orders these per-CL entries oldest-first so the
     * action-override logic in {@code buildDiffContext} can collapse ADD-then-EDIT to ADD
     * correctly. For a reversed range they're ordered newest first and each action is inverted
     * instead, so the collapse gives the change from the stored version back to the head.
     *
     * <p>The earlier {@code allRevs=false} form returned only the highest revision in the
     * range per file - so an ADD-then-EDIT file came back with action=EDIT alone and was
     * mis-classified as MODIFY. The forOriginal=true pass then tried to fetch the file at
     * baseCl where it didn't exist, producing "No file found in P4" log lines.
     *
     * @param p4Connection the Perforce connection being used for the analysis.
     * @param clFrom the oldest changelist number in the range being analysed
     * @param clTo the newest changelist number in the range being analysed
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the
     *                                source project being analysed
     * @param reversed whether the range runs from the head up to a stored changelist above it; the
     *                 changes are then walked newest first with each action inverted
     * @return map keyed by depot path with the value being the matching {@link SourceFileDiffContext}
     */
    Map<String, SourceFileDiffContext> getSourceFilesImpactedFromPreviousSubmit(P4Connection p4Connection,
                                                                                        String clFrom, String clTo,
                                                                                        List<IFileSpec> sourceAndTestFilesSpecs,
                                                                                        boolean reversed){
        Map<String, SourceFileDiffContext> sourceFileDiffContexts = new HashMap<>();
        log.info("Finding the impacted sources code files in P4 for the changelist range from {} to {}", clFrom, clTo);

        // Query in client syntax (not stream syntax) so the server expands the whole client
        // view - including stream import/overlay paths whose depot location lives outside the
        // stream. A stream-scoped query silently omits submitted changes to imported source
        // files, so no tests would be selected for them. The downstream source-dir filter
        // (isFileInSourceOrTestDir) already supports imported files: it compares against the
        // configured source dirs resolved through the client view via p4 where.
        String clientName = p4Connection.getClient().getName();
        String filePaths = "//" + clientName + "/...@" + clFrom + "," + clTo;

        try {
            // allRevs=true so files changed in multiple CLs in the range come back one entry
            // per (file, CL) - required for the action-override semantics in buildDiffContext
            // (ADD-then-EDIT in the range collapses to ADD).
            List<IFileSpec> changedFiles = p4Connection.getServer().getDepotFiles(
                    FileSpecBuilder.makeFileSpecList(filePaths), true);

            if (changedFiles == null || changedFiles.isEmpty()){
                log.warn("Couldn't find any file changes for the P4 file paths {}", filePaths);
                return sourceFileDiffContexts;
            }

            buildDiffContextsForFileSpecs(p4Connection, changedFiles, sourceFileDiffContexts, sourceAndTestFilesSpecs,
                    reversed);
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }

        return sourceFileDiffContexts;
    }

    /**
     * Find all the source code files that have been changed locally compared to HEAD.
     * For each impacted source code file, load the file content from the starting revision and the head revision.
     *
     * @param p4Context object used to hold data about a Perforce server being analysed by Tia.
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the source project being analysed
     * @return map keyed by the old file path (or new path for new files) and the value being the SourceFileDiffContext
     */
    private Set<SourceFileDiffContext> getLocalChanges(P4Context p4Context, List<IFileSpec> sourceAndTestFilesSpecs){
        Map<String, SourceFileDiffContext> sourceFileDiffContexts = new HashMap<>();
        List<IExtendedFileSpec> changedLocalFiles = getSourceFilesImpactedFromLocalChanges(p4Context.getP4Connection(),
                sourceFileDiffContexts, sourceAndTestFilesSpecs);

        boolean caseSensitive = p4Context.getP4Connection().getServer().isCaseSensitive();
        log.info("Source files found with local changes: {}", sourceFileDiffContexts.keySet().stream().map( key ->
                convertDepotPathToTiaPath(key, sourceAndTestFilesSpecs, caseSensitive)).collect(Collectors.toList()));

        // Capture each changed file's local workspace path on its diff context so the deferred
        // content load can read the working-copy "new" content without needing the live
        // IExtendedFileSpec.
        for (IExtendedFileSpec changedLocalFile : changedLocalFiles) {
            SourceFileDiffContext diffContext = sourceFileDiffContexts.get(changedLocalFile.getDepotPathString());
            if (diffContext != null) {
                diffContext.setLocalContentPath(changedLocalFile.getOriginalPathString());
            }
        }

        // Content is loaded by the caller (loadContentForDiffContexts); this method returns the
        // diff list only.
        return new HashSet<>(sourceFileDiffContexts.values());
    }

    /**
     * Get all source files impacted by local submitted changes compareD.
     *
     * @param p4Connection the Perforce connection being used for the analysis.
     * @param sourceFileDiffContexts the map of source files that were impacted in the diff range
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the source project being analysed
     * @return list of files that have been changes in the local workspace.
     */
    private List<IExtendedFileSpec> getSourceFilesImpactedFromLocalChanges(P4Connection p4Connection,
                                                                           Map<String, SourceFileDiffContext> sourceFileDiffContexts,
                                                                           List<IFileSpec> sourceAndTestFilesSpecs){
        log.info("Finding the impacted sources code files in P4 for local changes compared to HEAD");
        List<IExtendedFileSpec> sourceCodeFiles = new ArrayList<>();

        try {
            GetExtendedFilesOptions options = new GetExtendedFilesOptions();
            FileStatOutputOptions fstatOutputOptions = new FileStatOutputOptions();
            fstatOutputOptions.setOpenedFiles(true);
            options.setOutputOptions(fstatOutputOptions);
            List<IExtendedFileSpec> openedFiles = p4Connection.getServer().getExtendedFiles(FileSpecBuilder.makeFileSpecList("//..."), options);

            if (openedFiles == null || openedFiles.isEmpty()){
                log.info("No local workspace changes found");
            } else {
                sourceCodeFiles = buildDiffContextsForFileSpecs(p4Connection, openedFiles, sourceFileDiffContexts,
                        sourceAndTestFilesSpecs, false);
            }

        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }

        return sourceCodeFiles;
    }

    /**
     * Build a diff context for each source or test file in a list of Perforce file changes. The
     * changes are filtered to tracked source and test files, resolved to local paths with one
     * {@code p4 where} call, and collapsed per file by {@code buildDiffContext}, so a file
     * changed in several changelists ends up with a single context describing the overall change.
     *
     * <p>Depot paths from the changes (stored case) are matched against those from {@code p4 where}
     * (the client view's case) by the server's case rule. A changed file {@code p4 where} doesn't
     * map can't be located in the workspace, so it is skipped and named in one WARN. See the
     * "Perforce depot paths" chapter in {@code WIKI.md}.
     *
     * @param p4Connection the Perforce connection being used for the analysis.
     * @param fileSpecs the file changes, one entry per (file, changelist) for a submitted range
     * @param sourceFileDiffContexts the map the contexts are added to, keyed by depot path
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the
     *                                source project being analysed
     * @param reversed whether the changes come from a range running from the head up to a stored
     *                 changelist above it; they're then walked newest first with each action inverted
     * @param <T> the file spec type
     * @return the source and test file entries from {@code fileSpecs}
     */
    private <T extends IFileSpec> List<T> buildDiffContextsForFileSpecs(P4Connection p4Connection,
                                                                        List<T> fileSpecs,
                                                                        Map<String, SourceFileDiffContext> sourceFileDiffContexts,
                                                                        List<IFileSpec> sourceAndTestFilesSpecs,
                                                                        boolean reversed){
        boolean caseSensitive = p4Connection.getServer().isCaseSensitive();
        List<T> sourceCodeFiles = filterValidSourceOrTestFiles(fileSpecs, sourceAndTestFilesSpecs, caseSensitive);

        // Deduplicate depot paths for the `where` call. With allRevs=true on the upstream
        // range query, a file changed in multiple CLs returns one IFileSpec entry per (file, CL)
        // - so sourceCodeFiles can contain several specs sharing the same depot path. The
        // `where` resolution from depot path to local path is identical regardless of CL, so
        // we ask Perforce once per unique path and key the result map by depot path.
        // The downstream iteration over sourceCodeFiles still sees all per-CL entries (needed
        // for the action-override semantics in buildDiffContext).
        List<String> uniqueDepotPaths = sourceCodeFiles.stream()
                .map(IFileSpec::getDepotPathString)
                .distinct()
                .collect(Collectors.toList());
        Map<String, IFileSpec> localFileSpecs;

        try {
            // use P4 where command to find out the local paths for the changed files (local or submitted)
            List<IFileSpec> whereFileSpecs = p4Connection.getClient().where(FileSpecBuilder.makeFileSpecList(uniqueDepotPaths));
            // Overlapping-view lines come back with no depot path next to the winning mapping; drop
            // them before keying. Key by the server's case rule: where answers in the client view's
            // case, which on a case-insensitive server can differ from the stored case p4 files uses.
            // (existing, replacement) -> existing : where-results for the same depot path are
            // equivalent regardless of CL; pick the first to avoid throwing if p4 ever returns
            // duplicates on its own.
            localFileSpecs = whereFileSpecs.stream()
                    .filter(whereFileSpec -> whereFileSpec.getDepotPathString() != null)
                    .collect(Collectors.toMap(whereFileSpec -> depotPathKey(whereFileSpec.getDepotPathString(), caseSensitive),
                            Function.identity(), (existing, replacement) -> existing));
        } catch (ConnectionException | AccessException e) {
            throw new VCSAnalyzerException(e);
        }

        sortFileChanges(sourceCodeFiles, reversed);
        Set<String> unmappedDepotPaths = new LinkedHashSet<>();
        for (T fileSpec: sourceCodeFiles){
            String depotPath = fileSpec.getDepotPathString();
            IFileSpec whereFileSpec = localFileSpecs.get(depotPathKey(depotPath, caseSensitive));
            if (whereFileSpec == null || whereFileSpec.getLocalPathString() == null) {
                unmappedDepotPaths.add(depotPath);
                continue;
            }
            String localPath = whereFileSpec.getLocalPathString();
            ChangeType changeType = convertP4ChangeType(fileSpec.getAction());
            if (reversed) {
                changeType = invert(changeType);
            }

            if (changeType == ChangeType.ADD){
                // the file doesn't exist on the "before" side, so it only has a new path
                addDiffContext(null, localPath, changeType, sourceFileDiffContexts, depotPath);
            } else {
                // file has been modified or deleted
                addDiffContext(localPath, null, changeType, sourceFileDiffContexts, depotPath);
            }
        }

        if (!unmappedDepotPaths.isEmpty()) {
            log.warn("Skipping {} changed file(s) that p4 where doesn't map in the client view, so tests for "
                    + "their changes won't be selected: {}", unmappedDepotPaths.size(), unmappedDepotPaths);
        }

        return sourceCodeFiles;
    }

    /**
     * Filter out any files that have changed that aren't source or test files.
     * We only track an analyze source and test files in Tia. Entries with no depot path are
     * skipped: they're info or warning entries rather than files, for example the single
     * "no such file(s)" entry Perforce returns for a range with no matching revisions.
     *
     * @param allFileSpecs the file changes returned by Perforce
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the source project being analysed
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @param <T> the file spec type
     * @return the entries that are source or test files in a tracked directory
     */
    private <T extends IFileSpec> List<T> filterValidSourceOrTestFiles(List<T> allFileSpecs, List<IFileSpec> sourceAndTestFilesSpecs,
                                                                       boolean caseSensitive){
        List<T> validSourceOrTestFiles = new ArrayList<>();

        for (T fileSpec: allFileSpecs) {
            String depotPath = fileSpec.getDepotPathString();

            if (depotPath == null) {
                log.debug("Skipping a Perforce result with no depot path: {}", fileSpec.getStatusMessage());
                continue;
            }

            if (isFileSourceCode(depotPath) && isFileInSourceOrTestDir(depotPath, sourceAndTestFilesSpecs, caseSensitive)){
                validSourceOrTestFiles.add(fileSpec);
            }
        }

        return validSourceOrTestFiles;
    }

    /**
     * When we retrieve the list of changes from between points, it will return all the individual CLs.
     * To process the CL's and understand the file changes correctly, we need to process the files in the order the
     * diff walks them. This allows us to understand the state of the file at the beginning of the walk, and at the end.
     *
     * For a forward range the walk is oldest first: if a file was added and then edited, the change type for this
     * file for processing within Tia should be added (not edited). For a reversed range the walk goes from the stored
     * version back to the head, so it's newest first.
     *
     * @param sourceCodeFiles the entries to sort in place
     * @param newestFirst whether to sort newest first
     */
    private void sortFileChanges(List<? extends IFileSpec> sourceCodeFiles, boolean newestFirst){
        Comparator<IFileSpec> byChangelist = Comparator.comparing(IFileSpec::getChangelistId);
        sourceCodeFiles.sort(newestFirst ? byChangelist.reversed() : byChangelist);
    }

    /**
     * Find a depot directory inside a depot path by the server's case rule. Depot paths reach Tia
     * from two places that can spell them differently on a case-insensitive server: {@code p4 files}
     * and {@code fstat} report the case the file was stored in, while {@code p4 where} reports the
     * client view's case for the mapped prefix. See the "Perforce depot paths" chapter in
     * {@code WIKI.md}.
     *
     * @param path the depot path to search
     * @param dirDepotPath the depot directory to find
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @return the index of {@code dirDepotPath} in {@code path}, or -1 if it isn't there
     */
    static int indexOfDepotPath(final String path, final String dirDepotPath, final boolean caseSensitive) {
        if (caseSensitive) {
            return path.indexOf(dirDepotPath);
        }
        for (int i = 0; i + dirDepotPath.length() <= path.length(); i++) {
            if (path.regionMatches(true, i, dirDepotPath, 0, dirDepotPath.length())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Key a depot path for a map lookup by the server's case rule, so a path from {@code p4 where}
     * and the same path from {@code p4 files} share a key on a case-insensitive server.
     *
     * @param depotPath the depot path
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @return {@code depotPath} unchanged on a case-sensitive server, else in lower case
     */
    static String depotPathKey(final String depotPath, final boolean caseSensitive) {
        return caseSensitive ? depotPath : depotPath.toLowerCase(Locale.ROOT);
    }

    /**
     * Check if the file exists in one of the source code or test file directories. If not, we don't want to proces
     * the file. The file might below to another application outside the project being analyzed. The directories'
     * depot paths come from {@code p4 where} (client view case), so they're matched by the server's case rule.
     *
     * @param depotPath the depot path of the file
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the source project being analysed
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @return does the file exist in one of the source code or test directories being analysed
     */
    private boolean isFileInSourceOrTestDir(String depotPath, List<IFileSpec> sourceAndTestFilesSpecs, boolean caseSensitive){
        for (IFileSpec sourceAndTestFilesSpec: sourceAndTestFilesSpecs){
            if (indexOfDepotPath(depotPath, sourceAndTestFilesSpec.getDepotPathString(), caseSensitive) >= 0){
                return true;
            }
        }
        log.trace("Skipping file not found in a source or test directory being analysed: {}", depotPath);
        return false;
    }

    /**
     * Convert the P4 depot path to the format needed for Tia mappings. Strip away the depot up to the src folder.
     * i.e. From:
     * //apps/example/tia-test-project/src/main/java/com/example/Car.java
     * to
     * src/main/java/com/example/Car.java
     *
     * @param depotPath the depot path of the file, or null
     * @param sourceAndTestFilesSpecs the list of source and test directory file specs for the source project being analysed
     * @param caseSensitive whether the server treats paths differing only in case as different files
     * @return the path below the first matching source or test directory, or {@code depotPath} unchanged when none matches
     */
    private String convertDepotPathToTiaPath(String depotPath, List<IFileSpec> sourceAndTestFilesSpecs,
                                             boolean caseSensitive){
        String tiaMappingPath = depotPath;

        if (tiaMappingPath != null){
            for (IFileSpec sourceAndTestFilesSpec : sourceAndTestFilesSpecs){
                String dir = sourceAndTestFilesSpec.getDepotPathString();
                int index = indexOfDepotPath(tiaMappingPath, dir, caseSensitive);
                if (index >= 0){
                    // use +1 to remove the leading '/'
                    tiaMappingPath = tiaMappingPath.substring(index + dir.length() + 1);
                    break;
                }
            }
        }

        return tiaMappingPath;
    }

    /**
     * Build the diff context for one file change, collapsed with any earlier change to the same
     * file in the walk, and record it in the map. When the collapse drops the file - it was added
     * and then deleted, so it exists at neither end of the walk - the earlier entry is removed
     * rather than left in place as an add.
     *
     * @param diffOldPath the local path on the "before" side, or null when the file doesn't exist there
     * @param diffNewPath the local path on the "after" side, or null for a modify or delete
     * @param changeType the change, already inverted for a reversed range
     * @param sourceFileDiffContexts the map of diff contexts keyed by depot path
     * @param pathForTracking the depot path of the file
     */
    private void addDiffContext(String diffOldPath, String diffNewPath, ChangeType changeType,
                                Map<String, SourceFileDiffContext> sourceFileDiffContexts, String pathForTracking) {
        SourceFileDiffContext diffContext = buildDiffContext(diffOldPath, diffNewPath, changeType,
                sourceFileDiffContexts, pathForTracking);

        if (diffContext == null){
            sourceFileDiffContexts.remove(pathForTracking);
            return;
        }

        // The depot path is the handle the content readers fetch by; record it so content can
        // be loaded in a later step keyed off the context alone.
        diffContext.setVcsFetchKey(pathForTracking);
        sourceFileDiffContexts.put(pathForTracking, diffContext);
    }

    /**
     * Build the diff context for a source file that has changed. The diff context will be used to load the before and
     * after file content used to perform the diff and understand which methods have changed, and which tests to run.
     *
     * In some scenarios the change action is overridden. For Perforce we load all the individual CL's from the start of
     * the range to the end and then iterate over them sequentially from oldest to newest. In some cases a file can be
     * changed multiple times within the CL range. i.e. when Tia hasn't run for a while. If Tia is run after every commit
     * this situation shouldn't happen.
     *
     * We want the end change action to reflect the over change from the beginning as we only keep 1 diff context for the file.
     * i.e. if a file was added then edited in the CL range, we want the final action type for the diff context to be
     * 'added' as that's the final state when compared to the state at the beginning of the CL range.
     *
     * Override mapping:
     * 1st commit -> 2nd commit = overridden action
     * add -> edit = add
     * add -> delete = no diff context (the file exists at neither end; the caller removes it)
     * edit -> edit = edit
     * edit -> delete = delete
     * delete -> add = edit
     *
     * @param diffOldPath the local path on the "before" side, or null when the file doesn't exist there
     * @param diffNewPath the local path on the "after" side, or null for a modify or delete
     * @param currentChangeType the change being added to the walk
     * @param sourceFileDiffContexts the map of diff contexts keyed by depot path, holding the file's
     *                               previous context if it changed earlier in the walk
     * @param pathForTracking the depot path of the file
     * @return the SourceFileDiffContext for the file change, or null if the file change should not be processed by Tia for selection.
     */
    private SourceFileDiffContext buildDiffContext(String diffOldPath, String diffNewPath, ChangeType currentChangeType,
                                                   Map<String, SourceFileDiffContext> sourceFileDiffContexts,
                                                   String pathForTracking){

        SourceFileDiffContext newDiffContext = new SourceFileDiffContext(diffOldPath, diffNewPath, currentChangeType);
        SourceFileDiffContext previousDiffContext = sourceFileDiffContexts.get(pathForTracking);

        if (previousDiffContext != null){
            ChangeType previousChangeType = previousDiffContext.getChangeType();

            // if a file is both added and edited in the CL range, keep the action as add
            if (previousChangeType == ChangeType.ADD && currentChangeType == ChangeType.MODIFY){
                log.debug("Converting change type from MODIFY back to ADD given the file didn't exist at the beginning of the CL range: {}", pathForTracking);
                newDiffContext = previousDiffContext;
            }

            // if a file existed before, and was deleted and then added back in the CL range, treat the action as edit
            if (previousChangeType == ChangeType.DELETE && currentChangeType == ChangeType.ADD){
                log.debug("Converting change type from ADD back to MODIFY as the file previously existed at the start of the CL range: {}", pathForTracking);
                previousDiffContext.setChangeType(ChangeType.MODIFY);
                newDiffContext = previousDiffContext;
            }

            // delete file from list (never existed previously, doesn't exist now, no Tia tests to run)
            if (previousChangeType == ChangeType.ADD && currentChangeType == ChangeType.DELETE){
                log.debug("Not adding a file to the tracked source file diffs due to it being added and deleted in the CL range: {}", pathForTracking);
                newDiffContext = null;
            }
        }

        return newDiffContext;
    }

    /**
     * Read the content of a list of source files at a given version.
     * Read the content for each of the given source files and load it into a map to be used later for diffing.
     *
     * @param p4Connection the Perforce connection being used for the analysis.
     * @param revision the revision specifier appended to each depot path, e.g. {@code @1234}
     *                 or {@link #HAVE_REVISION}
     * @param forOriginal is the file content being read used as the 'before' in the diff?
     * @param sourceFileDiffContexts the map of source files that were impacted in the diff range
     */
    private void readFileContentForVersion(P4Connection p4Connection, String revision, boolean forOriginal,
                                           Map<String, SourceFileDiffContext> sourceFileDiffContexts) {
        try {
            List<String> filePaths = new ArrayList<>();
            sourceFileDiffContexts.forEach((depotPath, sourceFileDiffContext) -> {
                // don't try read the original content for files that were added
                if (forOriginal && sourceFileDiffContext.getChangeType() != ChangeType.ADD){
                    filePaths.add(depotPath + revision);
                }

                // don't try read the new content for files that were deleted
                if (!forOriginal && sourceFileDiffContext.getChangeType() != ChangeType.DELETE){
                    filePaths.add(depotPath + revision);
                }
            });

            List<IFileSpec> searchFileSpecs = FileSpecBuilder.makeFileSpecList(filePaths);
            List<IFileSpec> revisionFileSpecs = p4Connection.getServer().getDepotFiles(searchFileSpecs, false);

            if (revisionFileSpecs == null || revisionFileSpecs.isEmpty()){
                throw new VCSAnalyzerException("Couldn't find the source files in Perforce for revision " + revision);
            }

            loadFileSpecsContentIntoDiffContext(p4Connection, revisionFileSpecs, sourceFileDiffContexts, forOriginal, revision);
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }
    }

    /**
     * Read each diff's working-copy content from disk (via its
     * {@link SourceFileDiffContext#getLocalContentPath() local content path}) and set it as the
     * original or new content. Used for the local-changes flow where the workspace files are the
     * "after" side of the diff. Diffs with no local content path (e.g. nothing opened on disk)
     * are skipped.
     *
     * @param diffs the diff contexts to populate
     * @param forOriginal {@code true} to set the content as the "before" side, {@code false} for "after"
     */
    private void loadLocalContentFromDisk(Collection<SourceFileDiffContext> diffs, boolean forOriginal){
        for (SourceFileDiffContext diff : diffs){
            String localContentPath = diff.getLocalContentPath();
            if (localContentPath == null){
                continue;
            }
            File file = new File(localContentPath);
            try {
                String fileContent = FileUtils.readFileToString(file, "UTF-8");
                if (forOriginal){
                    diff.setSourceContentOriginal(fileContent);
                } else {
                    diff.setSourceContentNew(fileContent);
                }
            } catch (IOException e) {
                throw new VCSAnalyzerException(e);
            }
        }
    }

    /**
     * Load content for every file in {@code revisionFileSpecs} at the given revision into
     * the matching {@link SourceFileDiffContext}. Fetches all files in a single
     * {@code p4 print} round-trip per version - replaces the older per-file loop that made
     * one round-trip per file.
     *
     * <p>Implementation: call {@code IServer.execStreamCmd("print", argv)} directly with
     * a {@code String[]} of {@code //depot/path@<CL>} arguments. The higher-level
     * {@code getFileContents(List<IFileSpec>, opts)} API can't be used here because p4java's
     * internal {@code IFileSpec -> wire args} conversion drops the revision (it reads
     * {@code IFileSpec.getDepotPathString()}, which is {@code null} for specs constructed
     * from a {@code "//path#rev"} string) so the server always returns head. Going through
     * {@code execStreamCmd} with explicit argv puts the annotation on the wire verbatim -
     * the exact equivalent of running {@code p4 print //path1@1234 //path2@1234} from the
     * command line.
     *
     * <p>The {@code @CL} annotation (rather than {@code #rev}) is used because the file
     * specs returned by {@code getDepotFiles(...@CL, false)} don't reliably populate a
     * revision-number field across p4java versions and file-action types. The exact field
     * (e.g. {@code endRevision} vs {@code headRev}) that carries the resolved revision
     * varies, and for newly-added files at their first revision the populated field can be
     * {@code -1} or {@code 0} - both of which produce a bogus {@code #rev} suffix that
     * {@code p4 print} can't parse, dropping that file silently from the batched response.
     * Using {@code @CL} sidesteps the ambiguity entirely: Perforce resolves the per-file
     * revision at that CL on the server side, the same way {@code getDepotFiles} originally
     * resolved it.
     *
     * <p>The returned stream is the concatenation of every file's {@code p4 print} output:
     * each file is prefixed by a header line of the form
     * {@code //depot/path#rev - <action> change <CL> (<type>)} and a blank separator line,
     * followed by the raw file content bytes. {@link #parseBatchedPrintStream} locates the header line positions in
     * the byte buffer and slices the content for each file as the bytes between two
     * consecutive header lines (preserving line endings, leading blank lines and trailing
     * newlines verbatim - important for line-level diff accuracy).
     *
     * @param p4Connection the Perforce connection used to call {@code execStreamCmd}
     * @param revisionFileSpecs the file specs returned by {@code getDepotFiles} - each carries
     *                          a depot path for the file at the requested CL; specs with a
     *                          null depot path (file missing at this revision) are skipped
     * @param sourceFileDiffContexts the diff-context map keyed by depot path; each context's
     *                               {@code sourceContentOriginal} or {@code sourceContentNew}
     *                               is populated based on {@code forOriginal}
     * @param forOriginal {@code true} when fetching the "before" version, {@code false} for
     *                    the "after" version
     * @param revision the revision specifier appended to each depot path in the argv, e.g.
     *                 {@code @1234} or {@link #HAVE_REVISION} (the same specifier that was passed
     *                 to {@code getDepotFiles} to resolve the specs)
     */
    private void loadFileSpecsContentIntoDiffContext(P4Connection p4Connection,
                                                     List<IFileSpec> revisionFileSpecs,
                                                     Map<String, SourceFileDiffContext> sourceFileDiffContexts,
                                                     boolean forOriginal,
                                                     String revision) {
        List<String> expectedDepotPaths = new ArrayList<>(revisionFileSpecs.size());
        for (IFileSpec fileSpec : revisionFileSpecs) {
            String depotPath = fileSpec.getDepotPathString();
            if (depotPath == null) {
                // The file doesn't exist in the CL. With allRevs=true on the range query in
                // getSourceFilesImpactedFromPreviousSubmit, this should be rare - the
                // action-override semantics in buildDiffContext correctly classify
                // ADD-then-EDIT-in-range as ADD, so the forOriginal=true pass skips it via
                // the changeType filter rather than reaching this branch. The remaining
                // legitimate case is merge-of-delete (file deleted in both the original CL
                // and the new CL).
                log.info("No file found in P4 for the CL {} (forOriginal={})",
                        fileSpec.getChangelistId(), forOriginal);
                continue;
            }
            expectedDepotPaths.add(depotPath);
        }
        if (expectedDepotPaths.isEmpty()) {
            return;
        }

        Map<String, String> contentByDepotPath = printDepotFilesAtRevision(p4Connection, expectedDepotPaths, revision,
                "forOriginal=" + forOriginal);
        for (String depotPath : expectedDepotPaths) {
            loadFileContentIntoDiffContext(sourceFileDiffContexts, forOriginal, depotPath,
                    contentByDepotPath.get(depotPath));
        }
    }

    /**
     * Fetch the content of every given depot path at the given revision in a single batched
     * {@code p4 print} round-trip and return it keyed by depot path. See
     * {@link #loadFileSpecsContentIntoDiffContext} for why the argv is built by hand with a
     * revision annotation and how the concatenated output is split per file. Every requested
     * path must exist at the revision: a path whose header is missing from the response fails
     * fast rather than being returned without content, because silently missing content would
     * mis-select tests.
     *
     * @param p4Connection the Perforce connection used to call {@code execStreamCmd}.
     * @param depotPaths the depot paths to print; must be non-empty and exist at {@code revision}.
     * @param revision the revision specifier appended to each depot path, e.g. {@code @1234}
     *                 or {@link #HAVE_REVISION}.
     * @param requestLabel a short description of the request, included in error messages.
     * @return the content of every requested depot path, keyed by depot path.
     */
    private Map<String, String> printDepotFilesAtRevision(final P4Connection p4Connection,
                                                          final List<String> depotPaths,
                                                          final String revision,
                                                          final String requestLabel) {
        List<String> argvList = new ArrayList<>(depotPaths.size());
        for (String depotPath : depotPaths) {
            argvList.add(depotPath + revision);
        }

        byte[] streamBytes;
        try {
            InputStream stream = p4Connection.getServer().execStreamCmd("print",
                    argvList.toArray(new String[0]));
            if (stream == null) {
                throw new VCSAnalyzerException("Batched p4 print returned a null stream for "
                        + argvList.size() + " files (" + requestLabel + ")");
            }
            try {
                streamBytes = readAllBytes(stream);
            } finally {
                stream.close();
            }
        } catch (P4JavaException | IOException e) {
            throw new VCSAnalyzerException(e);
        }

        Map<String, String> contentByDepotPath = parseBatchedPrintStream(streamBytes, depotPaths);
        for (String depotPath : depotPaths) {
            if (!contentByDepotPath.containsKey(depotPath)) {
                // We asked p4 print for this depot path but no header for it appeared in the
                // response. Either p4java returned a partial stream or the demux missed a
                // header - either way, silently leaving the content null would mis-select
                // tests, so fail fast.
                throw new VCSAnalyzerException("Batched p4 print returned no content for depot path "
                        + depotPath + " (" + requestLabel + ")");
            }
        }
        return contentByDepotPath;
    }

    /**
     * Read every byte of {@code stream} into an in-memory byte array. The batched
     * {@code p4 print} output is bounded by the total size of the changed source files in
     * the range - kilobytes to a few megabytes in normal use - so buffering in memory is
     * fine and keeps the parse loop simple.
     *
     * @param stream the input stream to drain (caller closes it)
     * @return the byte contents
     * @throws IOException if the underlying read fails
     */
    private byte[] readAllBytes(InputStream stream) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = stream.read(chunk)) != -1) {
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }

    /**
     * Matches the portion of a p4 print header that comes <em>after</em> {@code <path>#}, up
     * to the end of the header line. Shape: {@code <digits> - <whatever> (<type>)}. The
     * {@code <whatever>} segment varies by action ({@code edit change 1234},
     * {@code integrate change 1234 from //other#3}, etc.) so we don't pin its internal
     * structure; only the bookend digits, the {@code  - }, and the trailing parenthesised
     * file-type segment are load-bearing.
     */
    private static final Pattern P4_PRINT_HEADER_TAIL =
            Pattern.compile("\\d+ - .* \\([^)]+\\)");

    /**
     * Locate each {@code //depot/path#rev - ...} header line in {@code streamBytes} and slice
     * the content for each file as the verbatim bytes between the end of its header and the start
     * of the next header. Slicing by byte position (rather than reading line-by-line and
     * rejoining) preserves line endings, leading blank lines and trailing newlines exactly as the
     * server emitted them - critical so the line-level diff comparison in
     * {@code MethodImpactAnalyzer} sees each file's real line numbers, which the mapping's method
     * ranges are measured in.
     *
     * <p>p4java's {@code execStreamCmd("print", ...)} writes a blank separator line after each
     * header line (the header is an info message followed by a line break), so one {@code \n}
     * directly after the header line is not content and is skipped. Without that, every file
     * would gain a leading blank line: each line number shifted by one, and an XML file such as a
     * POM unparseable because its declaration no longer starts the document. A file that starts
     * with a blank line keeps it - its own {@code \n} follows the separator.
     *
     * @param streamBytes the raw stream contents
     * @param expectedDepotPaths depot paths the caller requested (used to validate header
     *                           candidates - prevents a content line that happens to look
     *                           like a header from being mistaken for one)
     * @return content keyed by depot path; files whose header was not found in the stream
     *         are absent from the map
     */
    private Map<String, String> parseBatchedPrintStream(byte[] streamBytes,
                                                        List<String> expectedDepotPaths) {
        String stream = new String(streamBytes, StandardCharsets.UTF_8);

        // Phase 1: locate every expected file's header by direct substring search and
        // header-shape validation. We do NOT require the header to be preceded by '\n' -
        // a source file whose content lacks a trailing '\n' makes the next file's header
        // physically adjacent to the prior file's content tail in the stream bytes
        // ("<prior content tail>//nextFile#1 - add change 1234 (text)\n"). Java source
        // files commonly omit the trailing newline, so this case must be handled.
        //
        // Instead of a boundary check, we validate the full header-line shape after the
        // path's '#' (digits, ' - ', whatever, ' (<type>)'). The chance of source code
        // accidentally containing this exact substring sequence for one of THIS run's
        // expected depot paths is vanishingly small.
        List<int[]> headerSpans = new ArrayList<>();   // [headerStartIdx, contentStartIdx]
        List<String> headerDepotPaths = new ArrayList<>();
        for (String expectedPath : expectedDepotPaths) {
            String needle = expectedPath + "#";
            int searchFrom = 0;
            while (searchFrom <= stream.length() - needle.length()) {
                int idx = stream.indexOf(needle, searchFrom);
                if (idx < 0) {
                    break;
                }

                int afterHash = idx + needle.length();
                int nlIdx = stream.indexOf('\n', afterHash);
                int lineEnd = (nlIdx == -1) ? stream.length() : nlIdx;
                int lineDataEnd = lineEnd;
                if (lineDataEnd > afterHash && stream.charAt(lineDataEnd - 1) == '\r') {
                    lineDataEnd--; // ignore CR for header-shape validation
                }

                Matcher m = P4_PRINT_HEADER_TAIL.matcher(stream);
                m.region(afterHash, lineDataEnd);
                if (m.matches()) {
                    int contentStart = (nlIdx == -1) ? stream.length() : nlIdx + 1;
                    if (contentStart < stream.length() && stream.charAt(contentStart) == '\n') {
                        contentStart++; // p4java's separator line after the header
                    }
                    headerSpans.add(new int[]{idx, contentStart});
                    headerDepotPaths.add(expectedPath);
                    break;  // first valid header for this path wins; move to next path
                }
                searchFrom = idx + 1;
            }
        }

        // Phase 2: sort header positions in stream order (p4's response order isn't
        // guaranteed to match the order of expectedDepotPaths), then slice content for
        // each file as the bytes between its header's end and the next header's start.
        List<Integer> orderedIndices = new ArrayList<>(headerSpans.size());
        for (int i = 0; i < headerSpans.size(); i++) {
            orderedIndices.add(i);
        }
        orderedIndices.sort((a, b) -> Integer.compare(headerSpans.get(a)[0], headerSpans.get(b)[0]));

        Map<String, String> contentByDepotPath = new HashMap<>();
        for (int i = 0; i < orderedIndices.size(); i++) {
            int spanIdx = orderedIndices.get(i);
            int contentStart = headerSpans.get(spanIdx)[1];
            int contentEnd = (i < orderedIndices.size() - 1)
                    ? headerSpans.get(orderedIndices.get(i + 1))[0]
                    : stream.length();
            contentByDepotPath.put(headerDepotPaths.get(spanIdx), stream.substring(contentStart, contentEnd));
        }
        return contentByDepotPath;
    }

    private void loadFileContentIntoDiffContext(Map<String, SourceFileDiffContext> sourceFileDiffContexts, boolean forOriginal,
                                                String depotPath, String fileContent) {
        if (forOriginal) {
            sourceFileDiffContexts.get(depotPath).setSourceContentOriginal(fileContent);
        } else {
            sourceFileDiffContexts.get(depotPath).setSourceContentNew(fileContent);
        }
    }

    /**
     * Invert a change for a range walked from the stored version back to the head: a file added in
     * the range exists on the stored side only, so seen from there it was deleted, and the reverse
     * for a delete. A modify stays a modify.
     *
     * @param changeType the change as Perforce recorded it, possibly null for an unmapped action
     * @return the change seen from the stored version
     */
    private static ChangeType invert(final ChangeType changeType) {
        if (changeType == ChangeType.ADD) {
            return ChangeType.DELETE;
        }
        if (changeType == ChangeType.DELETE) {
            return ChangeType.ADD;
        }
        return changeType;
    }

    private ChangeType convertP4ChangeType(FileAction p4ChangeType){
        switch(p4ChangeType){
            case ADD:
            case MOVE_ADD:
            case ADDED:
            case BRANCH:
                return ChangeType.ADD;
            case EDIT:
            case INTEGRATE:
            case EDIT_FROM:
            case EDIT_IGNORED:
            case UPDATED:
            case REFRESHED:
            case RESOLVED:
            case REPLACED:
                return ChangeType.MODIFY;
            case DELETE:
            case MOVE_DELETE:
            case DELETED:
                return ChangeType.DELETE;
        }

        return null;
    }

    /**
     * One {@code p4 diff2 -q} comparison of two trees, with the changelists it actually ran at.
     */
    static final class TreeComparison {
        private final List<IFileDiff> fileDiffs;
        private final String baseCl;
        private final String currentCl;

        /**
         * Hold one comparison.
         *
         * @param fileDiffs the differing files, never null
         * @param baseCl the changelist the base tree was compared at
         * @param currentCl the changelist the current tree was compared at
         */
        TreeComparison(final List<IFileDiff> fileDiffs, final String baseCl, final String currentCl) {
            this.fileDiffs = fileDiffs;
            this.baseCl = baseCl;
            this.currentCl = currentCl;
        }
    }

    /**
     * Check if a file is a source code file.
     * i.e. Is it a Java  or Groovy file.
     *
     * @param fileName
     * @return
     */
    private boolean isFileSourceCode(String fileName) {
        return fileName.toLowerCase().endsWith("." + JAVA_FILE_EXT) ||
                fileName.toLowerCase().endsWith("." + GROOVY_FILE_EXT);
    }
}
