package org.tiatesting.vcs.perforce;

import com.perforce.p4java.core.IChangelistSummary;
import com.perforce.p4java.core.file.FileSpecBuilder;
import com.perforce.p4java.exception.P4JavaException;
import com.perforce.p4java.option.server.GetChangelistsOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.vcs.FileContentPair;
import org.tiatesting.core.vcs.MappingDrift;
import org.tiatesting.core.vcs.VCSAnalyzerException;
import org.tiatesting.core.vcs.VCSReader;
import org.tiatesting.vcs.perforce.connection.P4Connection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class P4Reader implements VCSReader {

    private static final Logger log = LoggerFactory.getLogger(P4Reader.class);

    private final P4DiffAnalyzer p4DiffAnalyzer;
    private final P4Context p4Context;

    public P4Reader(final boolean enabled, final String serverUri, final String userName,
                    final String password, final String clientName) {
        if (enabled){
            P4Connection p4Connection = initializeConnection(serverUri, userName, password, clientName);
            p4Context = new P4Context(p4Connection, readBranchName(p4Connection), readHeadCL(p4Connection));
            p4DiffAnalyzer = new P4DiffAnalyzer();
        }else{
            p4Context = null;
            p4DiffAnalyzer = null;
        }
    }

    private P4Connection initializeConnection(final String serverUri, final String userName, final String password, final String clientName){
        P4Connection p4Connection = P4Connection.getInstance();
        p4Connection.setP4Settings(serverUri, userName, password, clientName);
        p4Connection.start();
        log.info("Successfully initialized P4 connection to {} with user name {} and client {}", p4Connection.getServerUri(),
                p4Connection.getUserName(), p4Connection.getClientName());
        return p4Connection;
    }

    @Override
    public Set<SourceFileDiffContext> getDiffFiles(final String baseChangeNum, final List<String> sourceFilesDirs,
                                                   final List<String> testFilesDirs, final boolean checkLocalChanges) {
        List<String> sourceAndTestFilesDir = new ArrayList<>(sourceFilesDirs);
        sourceAndTestFilesDir.addAll(testFilesDirs);
        return p4DiffAnalyzer.getDiffFiles(p4Context, baseChangeNum, sourceAndTestFilesDir, checkLocalChanges);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Compares the baseline build's depot roots with the current ones by content
     * ({@code p4 diff2 -q}, one call per source root): a release branch created after the baseline
     * has no history at the baseline changelist, so the changelist-range diff would report every
     * file as added.
     *
     * @param baseLine the source line the baseline build was published from
     * @param baseCommit the changelist the baseline build was published at
     * @param sourceFilesDirs the publishing module's source directories
     * @return the differing files without content, or null when the locations cannot be paired
     */
    @Override
    public Set<SourceFileDiffContext> getDiffFilesFromLine(final String baseLine, final String baseCommit,
                                                           final List<String> sourceFilesDirs) {
        return p4DiffAnalyzer.getDiffFilesFromLine(p4Context, baseLine, baseCommit, sourceFilesDirs);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Checks each source root at the commit ({@code p4 files -e -m1}) and, for a root that held
     * no file there, finds its first change after it ({@code p4 changes -r -m1}).
     *
     * @param commit the changelist the diff would start from
     * @param sourceDirs the source directories the diff is restricted to
     * @return {@code commit}, or the latest first change of a root created after it, up to the
     *         workspace head
     */
    @Override
    public String resolveSourceCommit(final String commit, final List<String> sourceDirs) {
        return p4DiffAnalyzer.resolveSourceCommit(p4Context, commit, sourceDirs);
    }

    @Override
    public void loadContentForDiffs(final Collection<SourceFileDiffContext> diffs, final String baseChangeNum,
                                    final boolean checkLocalChanges) {
        p4DiffAnalyzer.loadContentForDiffContexts(p4Context, diffs, baseChangeNum, checkLocalChanges);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Walks the P4 file specs returned by either the submit-range query
     * ({@code getDepotFiles(...@from,to)} with {@code allRevs=true}) or the local-changes query
     * ({@code getExtendedFiles(//...)} with opened-files=true) and returns each path resolved
     * through the client view ({@code p4 where}) and relativized against the client root, so
     * the result is workspace-root-relative and forward-slash.
     */
    @Override
    public Set<String> getChangedFilePaths(final String baseChangeNum, final boolean checkLocalChanges) {
        return p4DiffAnalyzer.getChangedFilePaths(p4Context, baseChangeNum, checkLocalChanges);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Map<String, FileContentPair> loadFileContents(final Set<String> paths, final String baseChangeNum,
                                                         final boolean checkLocalChanges) {
        return p4DiffAnalyzer.loadFileContents(p4Context, paths, baseChangeNum, checkLocalChanges);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The client root, which {@link #getChangedFilePaths} relativizes every local path
     * against. Read from the client spec already loaded on connect.
     *
     * @return the client root directory, or null when the client has none
     */
    @Override
    public String getWorkspaceRoot() {
        return p4DiffAnalyzer.getWorkspaceRoot(p4Context);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Checked per file with one batched {@code p4 files -a} query over two ranges per file:
     * {@code #>have,@<baseCl>} (revisions the stored changelist has after the synced one, behind)
     * and {@code @>baseCl,#have} (synced revisions after the stored changelist, ahead). The check
     * is per file, so it also catches a single file synced to a different revision than the rest
     * of the workspace.
     */
    @Override
    public MappingDrift findMappingDrift(final String baseChangeNum,
                                         final Collection<SourceFileDiffContext> localDiffs) {
        return p4DiffAnalyzer.findMappingDrift(p4Context, baseChangeNum, localDiffs);
    }

    /**
     * {@inheritDoc}
     *
     * <p>On Perforce the line is the depot location of the source directories, resolved through
     * the client view with one {@code p4 where}. The workspace branch is not used: a stream or
     * client name says which view the source was seen through, not where it lives, so two views
     * of one library would otherwise be two lines.
     *
     * @param sourceDirs {@inheritDoc}
     * @param workspaceBranch ignored
     * @return the depot paths as a line, or null when no directory resolves through the client view
     */
    @Override
    public String getSourceLine(final List<String> sourceDirs, final String workspaceBranch) {
        return p4DiffAnalyzer.resolveSourceLine(p4Context, sourceDirs);
    }

    /**
     * {@inheritDoc}
     *
     * <p>On Perforce the module's depot path, resolved through the client view with one
     * {@code p4 where}.
     *
     * @param moduleDir {@inheritDoc}
     * @return the depot path, or null when the directory is not mapped in the client view
     */
    @Override
    public String getModuleLocation(final String moduleDir) {
        return p4DiffAnalyzer.resolveModuleLocation(p4Context, moduleDir);
    }

    /**
     * {@inheritDoc}
     *
     * <p>One {@code p4 diff2 -q} between the two depot locations, all file types, and one
     * {@code p4 where} to tell which range paths lie outside the current tree and the other trees.
     *
     * @param rangePaths {@inheritDoc}
     * @param baseLocation {@inheritDoc}
     * @param baseCommit {@inheritDoc}
     * @param currentLocation {@inheritDoc}
     * @param otherLocations {@inheritDoc}
     * @return {@inheritDoc}
     */
    @Override
    public Set<String> relocateChangedFilePaths(final Set<String> rangePaths, final String baseLocation,
                                                final String baseCommit, final String currentLocation,
                                                final Set<String> otherLocations) {
        return p4DiffAnalyzer.relocateChangedFilePaths(p4Context, rangePaths, baseLocation, baseCommit,
                currentLocation, otherLocations);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The "before" side is printed by depot path, so the baseline location need not be in the
     * client view.
     *
     * @param paths {@inheritDoc}
     * @param baseLocation {@inheritDoc}
     * @param baseCommit {@inheritDoc}
     * @param currentLocation {@inheritDoc}
     * @return {@inheritDoc}
     */
    @Override
    public Map<String, FileContentPair> loadFileContentsFromLocation(final Set<String> paths,
                                                                     final String baseLocation,
                                                                     final String baseCommit,
                                                                     final String currentLocation) {
        return p4DiffAnalyzer.loadFileContentsFromLocation(p4Context, paths, baseLocation, baseCommit,
                currentLocation);
    }

    @Override
    public void close() {
        log.debug("Closing the P4 connection resource");
        p4Context.getP4Connection().stop();
    }

    @Override
    public String getHeadCommit(){
        return p4Context.getHeadCL();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Changelist numbers are ordered, so this compares the head changelist Tia already read
     * with the given one and makes no server call.
     *
     * @param commit {@inheritDoc}
     * @return {@inheritDoc}
     */
    @Override
    public boolean isHeadBehind(final String commit) {
        return isChangelistBehind(getHeadCommit(), commit);
    }

    /**
     * Compare two changelist numbers.
     *
     * @param headCl the workspace head changelist
     * @param commit the changelist to compare it with
     * @return true when {@code headCl} is lower than {@code commit}
     */
    static boolean isChangelistBehind(final String headCl, final String commit) {
        return Integer.parseInt(headCl) < Integer.parseInt(commit);
    }

    @Override
    public String getBranchName(){
        return p4Context.getBranchName();
    }

    /**
     * Derive the branch name Tia stores its data under from the workspace's client.
     *
     * <p>For a stream client the stream path is used, with the leading {@code //} removed and the
     * remaining {@code /} separators replaced by {@code -} (e.g. {@code //apps/main} becomes
     * {@code apps-main}). A classic (non-stream) client has no stream, so the client name is used
     * instead.
     *
     * @param p4Connection the Perforce connection whose current client is read.
     * @return the branch name for the workspace.
     */
    static String readBranchName(final P4Connection p4Connection) {
        String streamName = p4Connection.getClient().getStream();
        if (streamName == null || streamName.isEmpty()) {
            String clientName = p4Connection.getClient().getName();
            log.debug("Client {} has no stream, using the client name as the branch name", clientName);
            return clientName;
        }
        streamName = streamName.replace("//", "");
        streamName = streamName.replace("/", "-");
        return streamName;
    }

    /**
     * Find the most recent changelist the workspace is synced to ({@code p4 changes -m1 //<client>/...#have}).
     *
     * <p>The query uses client syntax rather than stream syntax so the server expands the client
     * view to the real depot paths in the have list. A stream-scoped query matches nothing for
     * virtual streams (which own no files and map the parent stream's paths), for streams whose
     * files come in via {@code import} paths, and for classic clients that have no stream.
     *
     * @param p4Connection the Perforce connection whose current client is queried.
     * @return the id of the workspace head changelist.
     * @throws VCSAnalyzerException if no changelist is found or the Perforce query fails.
     */
    static String readHeadCL(final P4Connection p4Connection) {
        GetChangelistsOptions options = new GetChangelistsOptions();
        options.setMaxMostRecent(1);
        String workspaceHeadCL;
        String clientName = p4Connection.getClient().getName();
        String workspacePath = "//" + clientName + "/...#have";

        try {
            List<IChangelistSummary> changeLists = p4Connection.getServer().getChangelists(
                    FileSpecBuilder.makeFileSpecList(workspacePath), options);
            if (changeLists.isEmpty()){
                throw new VCSAnalyzerException("Couldn't find the head changelist for the workspace of client "
                        + clientName + " using " + workspacePath);
            }
            workspaceHeadCL = String.valueOf(changeLists.get(0).getId());
            log.debug("Head changelist id for the workspace of client {} is : {}", clientName, workspaceHeadCL);
        } catch (P4JavaException e) {
            throw new VCSAnalyzerException(e);
        }
        return workspaceHeadCL;
    }

}
