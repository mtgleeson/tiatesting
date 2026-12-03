package org.tiatesting.vcs.perforce;

import com.perforce.p4java.client.IClient;
import com.perforce.p4java.core.IFileDiff;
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

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
     * changelist on the left and the head changelist on the right, quietly.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void pairsRootsInSortedOrderAtTheBaseAndHeadChangelists() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_KOTLIN, kotlinDir), rootSpec(HEAD_ROOT, javaDir));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(Collections.<IFileDiff>emptyList());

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
     * file at the baseline changelist (a wrong or obliterated path), the result is not trusted.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void currentSideOnlyResultAgainstAnEmptyBaseIsNotTrusted() throws Exception {
        // given
        whereResolves(rootSpec(HEAD_ROOT, javaDir));
        List<IFileDiff> fileDiffs = Arrays.asList(
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/Foo.java"),
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, HEAD_ROOT + "/a/Bar.java"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);
        baseLocationHoldsFiles(false);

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
        baseLocationHoldsFiles(true);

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
     * Stub the {@code p4 files -e -m1} existence check of a base location, as the server answers
     * it: one valid spec naming a file when the location held one, an error spec otherwise.
     *
     * @param held whether the base location held a file at the changelist
     * @throws Exception never; declared by the mocked p4java call
     */
    private void baseLocationHoldsFiles(boolean held) throws Exception {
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
}
