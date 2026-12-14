package org.tiatesting.vcs.perforce;

import com.perforce.p4java.client.IClient;
import com.perforce.p4java.core.IFileDiff;
import com.perforce.p4java.core.file.FileAction;
import com.perforce.p4java.core.file.IFileSpec;
import com.perforce.p4java.exception.RequestException;
import com.perforce.p4java.core.file.FileSpecOpStatus;
import com.perforce.p4java.option.server.GetDepotFilesOptions;
import com.perforce.p4java.option.server.GetFileDiffsOptions;
import com.perforce.p4java.server.IOptionsServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.tiatesting.core.diff.ChangeType;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.vcs.perforce.connection.P4Connection;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies {@link P4DiffAnalyzer#getDiffFilesFromLine}: the publish diff of a library released
 * from a new depot location (a per-version release branch) against the location its baseline
 * build was published from, by content with {@code p4 diff2 -q}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class P4DiffAnalyzerCrossPathDiffTest {

    private static final String BASE_ROOT = "//depot/libs/libA/releases/1.4.0/src/main/java";
    private static final String HEAD_ROOT = "//depot/libs/libA/releases/1.4.1/src/main/java";
    private static final String BASE_KOTLIN = "//depot/libs/libA/releases/1.4.0/src/main/kotlin";
    private static final String HEAD_KOTLIN = "//depot/libs/libA/releases/1.4.1/src/main/kotlin";

    @TempDir
    File workspace;

    @Mock private P4Connection p4Connection;
    @Mock private IOptionsServer server;
    @Mock private IClient client;

    private P4DiffAnalyzer analyzer;
    private P4Context p4Context;
    private File javaDir;
    private File kotlinDir;

    @BeforeEach
    void setUp() {
        when(p4Connection.getServer()).thenReturn(server);
        when(p4Connection.getClient()).thenReturn(client);
        when(server.isCaseSensitive()).thenReturn(true);
        javaDir = new File(workspace, "src/main/java");
        kotlinDir = new File(workspace, "src/main/kotlin");
        assertTrue(javaDir.mkdirs());
        assertTrue(kotlinDir.mkdirs());
        analyzer = new P4DiffAnalyzer();
        p4Context = new P4Context(p4Connection, "rel-1.4.1", "121");
    }

    /**
     * A modified file reads its "before" from the base location and its "after" from the current
     * one, both mapped to the local path under the current root; an added file and a deleted file
     * get only the side they exist on; a non-source file is skipped.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void mapsModifiedAddedAndDeletedFilesAcrossLocations() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> fileDiffs = Arrays.asList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_ROOT + "/a/Foo.java", HEAD_ROOT + "/a/Foo.java"),
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/New.java"),
                fileDiff(IFileDiff.Status.LEFT_ONLY, BASE_ROOT + "/a/Gone.java", null),
                fileDiff(IFileDiff.Status.CONTENT, BASE_ROOT + "/a/notes.txt", HEAD_ROOT + "/a/notes.txt"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNotNull(diffs);
        Map<ChangeType, SourceFileDiffContext> byType = diffs.stream()
                .collect(Collectors.toMap(SourceFileDiffContext::getChangeType, Function.identity()));
        assertEquals(3, diffs.size());

        SourceFileDiffContext foo = byType.get(ChangeType.MODIFY);
        assertEquals(new File(javaDir, "a/Foo.java").getPath(), foo.getOldFilePath());
        assertEquals(HEAD_ROOT + "/a/Foo.java", foo.getVcsFetchKey());
        assertEquals(BASE_ROOT + "/a/Foo.java", foo.getOriginalVcsFetchKey());

        SourceFileDiffContext added = byType.get(ChangeType.ADD);
        assertNull(added.getOldFilePath());
        assertEquals(new File(javaDir, "a/New.java").getPath(), added.getNewFilePath());
        assertEquals(HEAD_ROOT + "/a/New.java", added.getVcsFetchKey());

        SourceFileDiffContext deleted = byType.get(ChangeType.DELETE);
        assertEquals(new File(javaDir, "a/Gone.java").getPath(), deleted.getOldFilePath());
        assertEquals(BASE_ROOT + "/a/Gone.java", deleted.getOriginalVcsFetchKey());
    }

    /**
     * Each current root is compared with the base root in the same sorted position, at the base
     * changelist on the left and the head changelist on the right, quietly. Trees that held files
     * there and do not differ report nothing changed, with no re-pinning.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void pairsRootsInSortedOrderAtTheBaseAndHeadChangelists() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_KOTLIN, kotlinDir), rootSpec(HEAD_ROOT, javaDir));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(Collections.<IFileDiff>emptyList());
        treesHoldFiles(true);

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_KOTLIN + "," + BASE_ROOT,
                "100", Arrays.asList(kotlinDir.getPath(), javaDir.getPath()));

        // then
        assertNotNull(diffs);
        assertTrue(diffs.isEmpty());
        ArgumentCaptor<IFileSpec> left = ArgumentCaptor.forClass(IFileSpec.class);
        ArgumentCaptor<IFileSpec> right = ArgumentCaptor.forClass(IFileSpec.class);
        ArgumentCaptor<GetFileDiffsOptions> options = ArgumentCaptor.forClass(GetFileDiffsOptions.class);
        verify(server, org.mockito.Mockito.times(2)).getFileDiffs(left.capture(), right.capture(), isNull(),
                options.capture());
        assertEquals(Arrays.asList(BASE_ROOT + "/...@100", BASE_KOTLIN + "/...@100"), annotated(left.getAllValues()));
        assertEquals(Arrays.asList(HEAD_ROOT + "/...@121", HEAD_KOTLIN + "/...@121"), annotated(right.getAllValues()));
        assertTrue(options.getAllValues().stream().allMatch(GetFileDiffsOptions::isQuiet));
        verify(server, never()).execMapCmdList(eq("changes"), any(String[].class), isNull());
    }

    /**
     * A base line with a different number of roots than the current module cannot be paired, so
     * no comparison runs and the caller is told to fall back.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void unequalRootCountsCannotBePaired() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_KOTLIN + "," + BASE_ROOT,
                "100", Collections.singletonList(javaDir.getPath()));

        // then
        assertNull(diffs);
        verify(server, never()).getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), any(), any(GetFileDiffsOptions.class));
    }

    /**
     * When every differing file exists on the current side only and the base location held no
     * file at the baseline changelist nor has any change after it (a wrong or obliterated path),
     * the result is not trusted.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void currentSideOnlyResultAgainstABaseThatNeverExistedIsNotTrusted() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> fileDiffs = Arrays.asList(
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/Foo.java"),
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/Bar.java"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);
        treesHoldFiles(false);
        firstChangesAfter(Collections.<String, String>emptyMap());

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNull(diffs);
    }

    /**
     * {@code p4 diff2 -q} lists only files that differ, so a release that only added classes
     * reports nothing but current-side files. The base location held files at the baseline
     * changelist, so the locations are related and the added files are the diff.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void releaseThatOnlyAddsClassesIsTrusted() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> fileDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/New.java"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);
        treesHoldFiles(true);

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNotNull(diffs);
        assertEquals(1, diffs.size());
        assertEquals(ChangeType.ADD, diffs.iterator().next().getChangeType());
    }

    /**
     * A failing {@code p4 diff2} does not fail the publish: the caller is told to fall back.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void failedComparisonFallsBack() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenThrow(new RequestException("no such file(s)"));

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNull(diffs);
    }

    /**
     * On a case-insensitive server the recorded line is lower-cased, and depot files can come back
     * in their stored case; they still pair and map below the current root.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void caseInsensitiveServerMatchesRootsInAnyCase() throws Exception {
        // given
        when(server.isCaseSensitive()).thenReturn(false);
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> fileDiffs = Collections.singletonList(fileDiff(IFileDiff.Status.CONTENT,
                "//Depot/libs/libA/releases/1.4.0/src/main/java/a/Foo.java",
                "//Depot/libs/libA/releases/1.4.1/src/main/java/a/Foo.java"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT.toLowerCase(), "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNotNull(diffs);
        assertEquals(1, diffs.size());
        assertEquals(new File(javaDir, "a/Foo.java").getPath(), diffs.iterator().next().getOldFilePath());
    }

    /**
     * Both trees were created after the changelists they are recorded at (a release published
     * from the workspace head just before its branch was created, compared with a baseline
     * published the same way). Compared there, both sides are empty and nothing would differ, so
     * each tree is compared at its first change after its changelist instead, and the real
     * differences are found.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void treesEmptyAtTheirChangelistsAreComparedAtTheirFirstChanges() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> pinnedDiffs = Arrays.asList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_ROOT + "/a/Foo.java", HEAD_ROOT + "/a/Foo.java"),
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/New.java"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(Collections.<IFileDiff>emptyList())
                .thenReturn(pinnedDiffs);
        treesHoldFiles(false);
        Map<String, String> firstChanges = change(BASE_ROOT, "104");
        firstChanges.put(HEAD_ROOT, "127");
        firstChangesAfter(firstChanges);

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNotNull(diffs);
        assertEquals(2, diffs.size());
        ArgumentCaptor<IFileSpec> left = ArgumentCaptor.forClass(IFileSpec.class);
        ArgumentCaptor<IFileSpec> right = ArgumentCaptor.forClass(IFileSpec.class);
        verify(server, times(2)).getFileDiffs(left.capture(), right.capture(), isNull(), any(GetFileDiffsOptions.class));
        assertEquals(Arrays.asList(BASE_ROOT + "/...@100", BASE_ROOT + "/...@104"), annotated(left.getAllValues()));
        assertEquals(Arrays.asList(HEAD_ROOT + "/...@121", HEAD_ROOT + "/...@127"), annotated(right.getAllValues()));
        SourceFileDiffContext foo = diffs.stream().filter(d -> d.getChangeType() == ChangeType.MODIFY)
                .findFirst().get();
        assertEquals("104", foo.getOriginalVcsFetchCommit());
        assertEquals("127", foo.getVcsFetchCommit());
        ArgumentCaptor<String[]> argv = ArgumentCaptor.forClass(String[].class);
        verify(server, times(2)).execMapCmdList(eq("changes"), argv.capture(), isNull());
        assertEquals(Arrays.asList("-s", "submitted", "-r", "-m1", BASE_ROOT + "/...@>100,#head"),
                Arrays.asList(argv.getAllValues().get(0)));
    }

    /**
     * Both trees are empty at their changelists and one has no change after it either, so the
     * trees cannot be compared and the caller is told to fall back. An empty set would read as
     * "nothing changed".
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void emptyTreeWithNoLaterChangeCannotBeCompared() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(Collections.<IFileDiff>emptyList());
        treesHoldFiles(false);
        firstChangesAfter(change(HEAD_ROOT, "127"));

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNull(diffs);
        verify(server, times(1)).getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(),
                any(GetFileDiffsOptions.class));
    }

    /**
     * The baseline tree was created after the baseline changelist, so every current file first
     * reads as new. The baseline tree is compared at its first change instead, and only the file
     * that really changed is reported.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void baseTreeCreatedAfterTheBaselineIsComparedAtItsFirstChange() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> recordedDiffs = Arrays.asList(
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/Foo.java"),
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/Bar.java"));
        List<IFileDiff> pinnedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_ROOT + "/a/Foo.java", HEAD_ROOT + "/a/Foo.java"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(recordedDiffs)
                .thenReturn(pinnedDiffs);
        treesHoldFiles(false);
        firstChangesAfter(change(BASE_ROOT, "104"));

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNotNull(diffs);
        assertEquals(1, diffs.size());
        SourceFileDiffContext foo = diffs.iterator().next();
        assertEquals(ChangeType.MODIFY, foo.getChangeType());
        assertEquals("104", foo.getOriginalVcsFetchCommit());
        assertEquals("121", foo.getVcsFetchCommit());
    }

    /**
     * The current tree was created after the workspace head changelist, so every baseline file
     * first reads as deleted. The current tree is compared at its first change instead.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void currentTreeCreatedAfterTheHeadIsComparedAtItsFirstChange() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> recordedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.LEFT_ONLY, BASE_ROOT + "/a/Foo.java", null));
        List<IFileDiff> pinnedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_ROOT + "/a/Foo.java", HEAD_ROOT + "/a/Foo.java"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(recordedDiffs)
                .thenReturn(pinnedDiffs);
        treesHoldFiles(false);
        firstChangesAfter(change(HEAD_ROOT, "127"));

        // when
        Set<SourceFileDiffContext> diffs = analyzer.getDiffFilesFromLine(p4Context, BASE_ROOT, "100",
                Collections.singletonList(javaDir.getPath()));

        // then
        assertNotNull(diffs);
        assertEquals(1, diffs.size());
        SourceFileDiffContext foo = diffs.iterator().next();
        assertEquals(ChangeType.MODIFY, foo.getChangeType());
        assertEquals("100", foo.getOriginalVcsFetchCommit());
        assertEquals("127", foo.getVcsFetchCommit());
    }

    /**
     * Content is read at the changelists each side was compared at, in one batched print per
     * revision.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void contentIsReadAtTheChangelistsEachSideWasComparedAt() throws Exception {
        // given
        SourceFileDiffContext pinned = new SourceFileDiffContext("a/Foo.java", null, ChangeType.MODIFY);
        pinned.setOriginalVcsFetchKey(BASE_ROOT + "/a/Foo.java");
        pinned.setVcsFetchKey(HEAD_ROOT + "/a/Foo.java");
        pinned.setOriginalVcsFetchCommit("104");
        pinned.setVcsFetchCommit("127");
        List<IFileSpec> atBase = Collections.singletonList(filesSpec(BASE_ROOT + "/a/Foo.java"));
        List<IFileSpec> atHead = Collections.singletonList(filesSpec(HEAD_ROOT + "/a/Foo.java"));
        when(server.getDepotFiles(any(), anyBoolean())).thenReturn(atBase).thenReturn(atHead);
        when(server.execStreamCmd(eq("print"), any(String[].class)))
                .thenReturn(printStream(BASE_ROOT + "/a/Foo.java", "class Foo { int a; }"))
                .thenReturn(printStream(HEAD_ROOT + "/a/Foo.java", "class Foo { int b; }"));

        // when
        analyzer.loadContentForDiffContexts(p4Context, Collections.singletonList(pinned), "100", false);

        // then
        ArgumentCaptor<String[]> argv = ArgumentCaptor.forClass(String[].class);
        verify(server, times(2)).execStreamCmd(eq("print"), argv.capture());
        assertEquals(Collections.singletonList(BASE_ROOT + "/a/Foo.java@104"), Arrays.asList(argv.getAllValues().get(0)));
        assertEquals(Collections.singletonList(HEAD_ROOT + "/a/Foo.java@127"), Arrays.asList(argv.getAllValues().get(1)));
        assertEquals("class Foo { int a; }\n", pinned.getSourceContentOriginal());
        assertEquals("class Foo { int b; }\n", pinned.getSourceContentNew());
    }

    /**
     * Source that held files at the commit a diff starts from is diffed from that commit, with no
     * further query.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void sourceHoldingFilesAtTheCommitIsDiffedFromIt() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        treesHoldFiles(true);

        // when
        String commit = analyzer.resolveSourceCommit(p4Context, "100", Collections.singletonList(javaDir.getPath()));

        // then
        assertEquals("100", commit);
        verify(server, never()).execMapCmdList(eq("changes"), any(String[].class), isNull());
    }

    /**
     * A release branch created after the commit a diff starts from (a same-line publish measured
     * from a ledger commit taken just before the branch existed) is diffed from its first change,
     * so a later edit reads as modified rather than every file reading as added.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void sourceCreatedAfterTheCommitIsDiffedFromItsFirstChange() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        treesHoldFiles(false);
        firstChangesAfter(change(HEAD_ROOT, "104"));

        // when
        String commit = analyzer.resolveSourceCommit(p4Context, "100", Collections.singletonList(javaDir.getPath()));

        // then
        assertEquals("104", commit);
    }

    /**
     * Source whose first change after the commit lies beyond the workspace head is not in this
     * build, so the commit is kept.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void sourceCreatedAfterTheHeadKeepsTheCommit() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        treesHoldFiles(false);
        firstChangesAfter(change(HEAD_ROOT, "127"));

        // when
        String commit = analyzer.resolveSourceCommit(p4Context, "100", Collections.singletonList(javaDir.getPath()));

        // then
        assertEquals("100", commit);
    }

    /**
     * Source with no file at the commit and no change after it, or a failed query, keeps the commit:
     * the diff runs as it did before.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void sourceThatCannotBeResolvedKeepsTheCommit() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        treesHoldFiles(false);
        firstChangesAfter(Collections.<String, String>emptyMap());
        P4DiffAnalyzer failingAnalyzer = new P4DiffAnalyzer();
        IOptionsServer failingServer = mock(IOptionsServer.class);
        P4Connection failingConnection = mock(P4Connection.class);
        when(failingConnection.getServer()).thenReturn(failingServer);
        when(failingConnection.getClient()).thenReturn(client);
        when(failingServer.getDepotFiles(any(), any(GetDepotFilesOptions.class)))
                .thenThrow(new RequestException("connection reset"));

        // when
        String noTree = analyzer.resolveSourceCommit(p4Context, "100", Collections.singletonList(javaDir.getPath()));
        String failed = failingAnalyzer.resolveSourceCommit(new P4Context(failingConnection, "rel-1.4.1", "121"),
                "100", Collections.singletonList(javaDir.getPath()));

        // then
        assertEquals("100", noTree);
        assertEquals("100", failed);
    }

    /**
     * Stub {@code p4 where} to resolve the queried source directories to the given specs.
     *
     * @param specs the specs where returns
     * @throws Exception never; declared by the mocked p4java call
     */
    private void whereResolves(IFileSpec... specs) throws Exception {
        when(client.where(any())).thenReturn(new ArrayList<>(Arrays.asList(specs)));
    }

    /**
     * Mock a {@code p4 where} result for a source root.
     *
     * @param depotRoot the depot root
     * @param localDir the local directory it maps to (exists on disk, so counts as synced)
     * @return the stubbed spec
     */
    private static IFileSpec rootSpec(String depotRoot, File localDir) {
        IFileSpec spec = mock(IFileSpec.class);
        when(spec.getDepotPathString()).thenReturn(depotRoot);
        when(spec.getLocalPathString()).thenReturn(localDir.getPath());
        return spec;
    }

    /**
     * Stub the {@code p4 files -e -m1} existence check of every tree, as the server answers it:
     * one valid spec naming a file when the tree held one, an error spec otherwise.
     *
     * @param held whether the trees held a file at the changelist
     * @throws Exception never; declared by the mocked p4java call
     */
    private void treesHoldFiles(boolean held) throws Exception {
        IFileSpec spec = mock(IFileSpec.class);
        when(spec.getOpStatus()).thenReturn(held ? FileSpecOpStatus.VALID : FileSpecOpStatus.ERROR);
        when(spec.getDepotPathString()).thenReturn(held ? "//depot/some/File.java" : null);
        List<IFileSpec> specs = Collections.singletonList(spec);
        when(server.getDepotFiles(any(), any(GetDepotFilesOptions.class))).thenReturn(specs);
    }

    /**
     * Mock one {@code p4 diff2} result.
     *
     * @param status the comparison status
     * @param left the base-side depot file, or null
     * @param right the current-side depot file, or null
     * @return the stubbed result
     */
    private static IFileDiff fileDiff(IFileDiff.Status status, String left, String right) {
        IFileDiff diff = mock(IFileDiff.class);
        when(diff.getStatus()).thenReturn(status);
        when(diff.getDepotFile1()).thenReturn(left);
        when(diff.getDepotFile2()).thenReturn(right);
        return diff;
    }

    /**
     * Render file specs as path plus revision annotation, as passed to the server.
     *
     * @param specs the specs
     * @return each spec's annotated path
     */
    private static List<String> annotated(List<IFileSpec> specs) {
        return specs.stream().map(spec -> spec.getAnnotatedPreferredPathString()).collect(Collectors.toList());
    }

    /**
     * Stub {@code p4 changes -s submitted -r -m1 <root>/...@>CL,#head} as the server answers it in
     * tagged form: one row with key {@code change} for a root that has a change after the
     * changelist, no rows otherwise.
     *
     * @param firstChangeByRoot the first change after the queried changelist, by depot root
     * @throws Exception never; declared by the mocked p4java call
     */
    private void firstChangesAfter(Map<String, String> firstChangeByRoot) throws Exception {
        when(server.execMapCmdList(eq("changes"), any(String[].class), isNull())).thenAnswer(invocation -> {
            String[] argv = invocation.getArgument(1);
            String spec = argv[argv.length - 1];
            for (Map.Entry<String, String> entry : firstChangeByRoot.entrySet()) {
                if (spec.startsWith(entry.getKey() + "/...@>")) {
                    Map<String, Object> row = new HashMap<>();
                    row.put("change", entry.getValue());
                    row.put("status", "submitted");
                    return Collections.singletonList(row);
                }
            }
            return Collections.emptyList();
        });
    }

    /**
     * Map one depot root to its first change after the queried changelist.
     *
     * @param root the depot root
     * @param change the change number
     * @return a one-entry, modifiable map
     */
    private static Map<String, String> change(String root, String change) {
        Map<String, String> map = new HashMap<>();
        map.put(root, change);
        return map;
    }

    /**
     * Build a stubbed {@code p4 files} result for a file that exists at the queried revision.
     *
     * @param depotPath the depot path
     * @return the stubbed spec
     */
    private static IFileSpec filesSpec(String depotPath) {
        IFileSpec spec = mock(IFileSpec.class);
        when(spec.getDepotPathString()).thenReturn(depotPath);
        when(spec.getAction()).thenReturn(FileAction.EDIT);
        return spec;
    }

    /**
     * Build a {@code p4 print}-shaped stream for alternating depot path / content arguments.
     *
     * @param depotPathsAndContents depot path, content, depot path, content, ...
     * @return the stream of the assembled print output
     */
    private static ByteArrayInputStream printStream(String... depotPathsAndContents) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < depotPathsAndContents.length; i += 2) {
            b.append(depotPathsAndContents[i]).append("#1 - edit change 1 (text)\n");
            b.append(depotPathsAndContents[i + 1]).append('\n');
        }
        return new ByteArrayInputStream(b.toString().getBytes(StandardCharsets.UTF_8));
    }
}
