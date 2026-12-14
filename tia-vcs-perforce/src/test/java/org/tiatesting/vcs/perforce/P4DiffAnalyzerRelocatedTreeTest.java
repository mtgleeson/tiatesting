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
import org.tiatesting.core.vcs.FileContentPair;
import org.tiatesting.vcs.perforce.connection.P4Connection;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the Perforce support for a library released from a relocated tree (a per-version
 * release branch): resolving the publishing module's depot location, rebuilding a release's first
 * forced-selection window by content ({@code p4 diff2 -q}) instead of the changelist range that
 * lists every branched file, and reading a relocated file's "before" content from the baseline tree.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class P4DiffAnalyzerRelocatedTreeTest {

    private static final String WORKSPACE_ROOT = "/ws";
    private static final String BASE_TREE = "//depot/libs/billing/releases/1.4.0";
    private static final String CURRENT_TREE = "//depot/libs/billing/releases/1.4.1";
    private static final String SKIPPED_TREE = "//depot/libs/billing/releases/1.4.0.1";

    @TempDir
    File workspace;

    @Mock private P4Connection p4Connection;
    @Mock private IOptionsServer server;
    @Mock private IClient client;

    private P4DiffAnalyzer analyzer;
    private P4Context p4Context;

    /**
     * Wire the mocked connection, server and client, with head at CL 121.
     */
    @BeforeEach
    void setUp() {
        when(p4Connection.getServer()).thenReturn(server);
        when(p4Connection.getClient()).thenReturn(client);
        when(client.getRoot()).thenReturn(WORKSPACE_ROOT);
        when(server.isCaseSensitive()).thenReturn(true);
        analyzer = new P4DiffAnalyzer();
        p4Context = new P4Context(p4Connection, "main", "121");
    }

    /**
     * The publishing module's directory resolves to its depot path, without the recursive wildcard.
     *
     * @throws Exception never; declared by the mocked p4java call
     */
    @Test
    void moduleDirectoryResolvesToItsDepotPath() throws Exception {
        // given
        File moduleDir = new File(workspace, "billing-core");
        assertTrue(moduleDir.mkdirs());
        List<IFileSpec> resolved = Collections.singletonList(
                whereSpec(CURRENT_TREE + "/billing-core/...", moduleDir.getPath()));
        when(client.where(any())).thenReturn(resolved);

        // when
        String location = analyzer.resolveModuleLocation(p4Context, moduleDir.getPath());

        // then
        assertEquals(CURRENT_TREE + "/billing-core", location);
    }

    /**
     * A module directory the client view does not map has no location.
     *
     * @throws Exception never; declared by the mocked p4java call
     */
    @Test
    void unmappedModuleDirectoryHasNoLocation() throws Exception {
        // given
        File moduleDir = new File(workspace, "billing-core");
        assertTrue(moduleDir.mkdirs());
        List<IFileSpec> unmapped = Collections.singletonList(whereSpec(null, moduleDir.getPath()));
        when(client.where(any())).thenReturn(unmapped);

        // when
        String location = analyzer.resolveModuleLocation(p4Context, moduleDir.getPath());

        // then
        assertNull(location);
    }

    /**
     * Under the release tree only the files that differ from the baseline tree count as changed -
     * an edited file, a new file and a removed file (at the path it would have), of any type -
     * while files the release branch copied unchanged do not. A range path outside the tree is
     * kept, unless it lies under another tree of the library: a skipped release's edit, or a change
     * to the baseline tree after the baseline build.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void releaseWindowListsOnlyFilesThatDifferFromTheBaselineTree() throws Exception {
        // given
        List<IFileDiff> fileDiffs = Arrays.asList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_TREE + "/db/V2.sql", CURRENT_TREE + "/db/V2.sql"),
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, CURRENT_TREE + "/db/V3.sql"),
                fileDiff(IFileDiff.Status.LEFT_ONLY, BASE_TREE + "/db/Old.sql", null));
        List<IFileSpec> differingResolved = Arrays.asList(
                whereSpec(CURRENT_TREE + "/db/V2.sql", WORKSPACE_ROOT + "/rel/db/V2.sql"),
                whereSpec(CURRENT_TREE + "/db/V3.sql", WORKSPACE_ROOT + "/rel/db/V3.sql"),
                whereSpec(CURRENT_TREE + "/db/Old.sql", WORKSPACE_ROOT + "/rel/db/Old.sql"));
        List<IFileSpec> rangeResolved = Arrays.asList(
                whereSpec(CURRENT_TREE + "/db/V1.sql", WORKSPACE_ROOT + "/rel/db/V1.sql"),
                whereSpec(CURRENT_TREE + "/db/V2.sql", WORKSPACE_ROOT + "/rel/db/V2.sql"),
                whereSpec(CURRENT_TREE + "/pom.xml", WORKSPACE_ROOT + "/rel/pom.xml"),
                whereSpec("//depot/apps/shop/db/Shop.sql", WORKSPACE_ROOT + "/shop/db/Shop.sql"),
                whereSpec(SKIPPED_TREE + "/db/V2.sql", WORKSPACE_ROOT + "/skipped/db/V2.sql"),
                whereSpec(BASE_TREE + "/db/V9.sql", WORKSPACE_ROOT + "/base/db/V9.sql"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);
        when(client.where(any())).thenReturn(differingResolved).thenReturn(rangeResolved);
        Set<String> rangePaths = new HashSet<>(Arrays.asList(
                "rel/db/V1.sql", "rel/db/V2.sql", "rel/pom.xml", "shop/db/Shop.sql", "skipped/db/V2.sql",
                "base/db/V9.sql"));

        // when
        Set<String> window = analyzer.relocateChangedFilePaths(p4Context, rangePaths, BASE_TREE, "100", CURRENT_TREE,
                new HashSet<>(Arrays.asList(BASE_TREE, SKIPPED_TREE)));

        // then
        assertEquals(new HashSet<>(Arrays.asList("rel/db/V2.sql", "rel/db/V3.sql", "rel/db/Old.sql",
                "shop/db/Shop.sql")), window);
    }

    /**
     * A baseline tree that held no file at the baseline changelist and has no change after it is
     * unrelated: every file reads as new, and the window cannot be rebuilt.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void baselineTreeThatNeverExistedCannotBeCompared() throws Exception {
        // given
        List<IFileDiff> fileDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, CURRENT_TREE + "/pom.xml"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);
        treesHoldFiles(false);
        firstChangesAfter(Collections.<String, String>emptyMap());

        // when
        Set<String> window = analyzer.relocateChangedFilePaths(p4Context, Collections.singleton("rel/pom.xml"),
                BASE_TREE, "100", CURRENT_TREE, Collections.<String>emptySet());

        // then
        assertNull(window);
    }

    /**
     * {@code p4 diff2 -q} lists only files that differ, so a release that only added files reports
     * nothing but current-side files. The baseline tree held files, so the trees are related and the
     * added file is the window.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void releaseThatOnlyAddsFilesIsCompared() throws Exception {
        // given
        List<IFileDiff> fileDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, CURRENT_TREE + "/db/V3.sql"));
        List<IFileSpec> differingResolved = Collections.singletonList(
                whereSpec(CURRENT_TREE + "/db/V3.sql", WORKSPACE_ROOT + "/rel/db/V3.sql"));
        List<IFileSpec> rangeResolved = Arrays.asList(
                whereSpec(CURRENT_TREE + "/db/V1.sql", WORKSPACE_ROOT + "/rel/db/V1.sql"),
                whereSpec(CURRENT_TREE + "/db/V3.sql", WORKSPACE_ROOT + "/rel/db/V3.sql"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(fileDiffs);
        when(client.where(any())).thenReturn(differingResolved).thenReturn(rangeResolved);
        treesHoldFiles(true);

        // when
        Set<String> window = analyzer.relocateChangedFilePaths(p4Context,
                new HashSet<>(Arrays.asList("rel/db/V1.sql", "rel/db/V3.sql")), BASE_TREE, "100", CURRENT_TREE,
                Collections.<String>emptySet());

        // then
        assertEquals(Collections.singleton("rel/db/V3.sql"), window);
    }

    /**
     * A failed comparison cannot rebuild the window.
     *
     * @throws Exception never; declared by the mocked p4java call
     */
    @Test
    void failedComparisonCannotBeUsed() throws Exception {
        // given
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenThrow(new RequestException("no such file(s)"));

        // when
        Set<String> window = analyzer.relocateChangedFilePaths(p4Context, Collections.singleton("rel/pom.xml"),
                BASE_TREE, "100", CURRENT_TREE, Collections.<String>emptySet());

        // then
        assertNull(window);
    }

    /**
     * A file under the release tree reads its "before" side from the same path below the baseline
     * tree at the baseline changelist; a file outside the tree reads it at its own path.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void relocatedFileReadsItsBeforeSideFromTheBaselineTree() throws Exception {
        // given
        String currentPom = CURRENT_TREE + "/pom.xml";
        String basePom = BASE_TREE + "/pom.xml";
        String shopPom = "//depot/apps/shop/pom.xml";
        List<IFileSpec> resolved = Arrays.asList(
                whereSpec(currentPom, WORKSPACE_ROOT + "/rel/pom.xml"),
                whereSpec(shopPom, WORKSPACE_ROOT + "/shop/pom.xml"));
        List<IFileSpec> atBase = Arrays.asList(filesSpec(basePom), filesSpec(shopPom));
        List<IFileSpec> atHead = Arrays.asList(filesSpec(currentPom), filesSpec(shopPom));
        when(client.where(any())).thenReturn(resolved);
        when(server.getDepotFiles(any(), anyBoolean())).thenReturn(atBase).thenReturn(atHead);
        treesHoldFiles(true);
        when(server.execStreamCmd(eq("print"), any(String[].class)))
                .thenReturn(printStream(basePom, "<v140/>", shopPom, "<shop-old/>"))
                .thenReturn(printStream(currentPom, "<v141/>", shopPom, "<shop-new/>"));

        // when
        Map<String, FileContentPair> contents = analyzer.loadFileContentsFromLocation(p4Context,
                new HashSet<>(Arrays.asList("rel/pom.xml", "shop/pom.xml")), BASE_TREE, "100", CURRENT_TREE);

        // then
        assertEquals(new FileContentPair("<v140/>\n", "<v141/>\n"), contents.get("rel/pom.xml"));
        assertEquals(new FileContentPair("<shop-old/>\n", "<shop-new/>\n"), contents.get("shop/pom.xml"));
        ArgumentCaptor<String[]> argv = ArgumentCaptor.forClass(String[].class);
        verify(server, times(2)).execStreamCmd(eq("print"), argv.capture());
        assertEquals(new HashSet<>(Arrays.asList(basePom + "@100", shopPom + "@100")),
                new HashSet<>(Arrays.asList(argv.getAllValues().get(0))));
        assertEquals(new HashSet<>(Arrays.asList(currentPom + "@121", shopPom + "@121")),
                new HashSet<>(Arrays.asList(argv.getAllValues().get(1))));
    }

    /**
     * Both trees were created after the changelists they are recorded at, so compared there
     * nothing differs and every file under the release tree would drop out of the window. Each
     * tree is compared at its first change after its changelist instead.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void treesEmptyAtTheirChangelistsAreComparedAtTheirFirstChanges() throws Exception {
        // given
        List<IFileDiff> pinnedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_TREE + "/db/V2.sql", CURRENT_TREE + "/db/V2.sql"));
        List<IFileSpec> differingResolved = Collections.singletonList(
                whereSpec(CURRENT_TREE + "/db/V2.sql", WORKSPACE_ROOT + "/rel/db/V2.sql"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(Collections.<IFileDiff>emptyList())
                .thenReturn(pinnedDiffs);
        when(client.where(any())).thenReturn(differingResolved);
        treesHoldFiles(false);
        Map<String, String> firstChanges = change(BASE_TREE, "104");
        firstChanges.put(CURRENT_TREE, "127");
        firstChangesAfter(firstChanges);

        // when
        Set<String> window = analyzer.relocateChangedFilePaths(p4Context, Collections.<String>emptySet(),
                BASE_TREE, "100", CURRENT_TREE, Collections.<String>emptySet());

        // then
        assertEquals(Collections.singleton("rel/db/V2.sql"), window);
        verify(server, times(2)).getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(),
                any(GetFileDiffsOptions.class));
    }

    /**
     * The baseline tree was created after the baseline changelist, so every release file first
     * reads as new. The baseline tree is compared at its first change instead, and only the file
     * that really changed is in the window.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void baselineTreeCreatedAfterTheBaselineIsComparedAtItsFirstChange() throws Exception {
        // given
        List<IFileDiff> recordedDiffs = Arrays.asList(
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, CURRENT_TREE + "/pom.xml"),
                fileDiff(IFileDiff.Status.RIGHT_ONLY, null, CURRENT_TREE + "/db/V2.sql"));
        List<IFileDiff> pinnedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_TREE + "/db/V2.sql", CURRENT_TREE + "/db/V2.sql"));
        List<IFileSpec> differingResolved = Collections.singletonList(
                whereSpec(CURRENT_TREE + "/db/V2.sql", WORKSPACE_ROOT + "/rel/db/V2.sql"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(recordedDiffs)
                .thenReturn(pinnedDiffs);
        when(client.where(any())).thenReturn(differingResolved);
        treesHoldFiles(false);
        firstChangesAfter(change(BASE_TREE, "104"));

        // when
        Set<String> window = analyzer.relocateChangedFilePaths(p4Context, Collections.<String>emptySet(),
                BASE_TREE, "100", CURRENT_TREE, Collections.<String>emptySet());

        // then
        assertEquals(Collections.singleton("rel/db/V2.sql"), window);
    }

    /**
     * The release tree was created after the workspace head changelist, so every baseline file
     * first reads as removed. The release tree is compared again at its first change, where the
     * file is found modified rather than removed.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void releaseTreeCreatedAfterTheHeadIsComparedAtItsFirstChange() throws Exception {
        // given
        List<IFileDiff> recordedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.LEFT_ONLY, BASE_TREE + "/db/V2.sql", null));
        List<IFileDiff> pinnedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.CONTENT, BASE_TREE + "/db/V2.sql", CURRENT_TREE + "/db/V2.sql"));
        List<IFileSpec> differingResolved = Collections.singletonList(
                whereSpec(CURRENT_TREE + "/db/V2.sql", WORKSPACE_ROOT + "/rel/db/V2.sql"));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(recordedDiffs)
                .thenReturn(pinnedDiffs);
        when(client.where(any())).thenReturn(differingResolved);
        treesHoldFiles(false);
        firstChangesAfter(change(CURRENT_TREE, "127"));

        // when
        Set<String> window = analyzer.relocateChangedFilePaths(p4Context, Collections.<String>emptySet(),
                BASE_TREE, "100", CURRENT_TREE, Collections.<String>emptySet());

        // then
        assertEquals(Collections.singleton("rel/db/V2.sql"), window);
        ArgumentCaptor<IFileSpec> right = ArgumentCaptor.forClass(IFileSpec.class);
        verify(server, times(2)).getFileDiffs(any(IFileSpec.class), right.capture(), isNull(),
                any(GetFileDiffsOptions.class));
        assertEquals(CURRENT_TREE + "/...@127", right.getAllValues().get(1).getAnnotatedPreferredPathString());
    }

    /**
     * After the window was compared at the trees' first changes, a file under the release tree
     * reads its "before" side at the baseline tree's first change and its "after" side at the
     * release tree's. A file outside the tree still reads at the baseline and head changelists.
     * The pins are memoized, so no further existence check is made.
     *
     * @throws Exception never; declared by the mocked p4java calls
     */
    @Test
    void relocatedContentIsReadAtTheChangelistsTheTreesWereComparedAt() throws Exception {
        // given
        String currentPom = CURRENT_TREE + "/pom.xml";
        String basePom = BASE_TREE + "/pom.xml";
        String shopPom = "//depot/apps/shop/pom.xml";
        List<IFileDiff> pinnedDiffs = Collections.singletonList(
                fileDiff(IFileDiff.Status.CONTENT, basePom, currentPom));
        when(server.getFileDiffs(any(IFileSpec.class), any(IFileSpec.class), isNull(), any(GetFileDiffsOptions.class)))
                .thenReturn(Collections.<IFileDiff>emptyList())
                .thenReturn(pinnedDiffs);
        treesHoldFiles(false);
        Map<String, String> firstChanges = change(BASE_TREE, "104");
        firstChanges.put(CURRENT_TREE, "127");
        firstChangesAfter(firstChanges);
        List<IFileSpec> resolved = Arrays.asList(
                whereSpec(currentPom, WORKSPACE_ROOT + "/rel/pom.xml"),
                whereSpec(shopPom, WORKSPACE_ROOT + "/shop/pom.xml"));
        when(client.where(any())).thenReturn(resolved);
        Map<String, String> contentByRevision = new HashMap<>();
        contentByRevision.put(basePom + "@104", "<v140/>");
        contentByRevision.put(shopPom + "@100", "<shop-old/>");
        contentByRevision.put(currentPom + "@127", "<v141/>");
        contentByRevision.put(shopPom + "@121", "<shop-new/>");
        Map<String, IFileSpec> existing = new HashMap<>();
        for (String annotated : contentByRevision.keySet()) {
            existing.put(annotated, filesSpec(annotated.substring(0, annotated.indexOf('@'))));
        }
        when(server.getDepotFiles(any(), anyBoolean())).thenAnswer(invocation -> {
            List<IFileSpec> requested = invocation.getArgument(0);
            List<IFileSpec> found = new ArrayList<>();
            for (IFileSpec spec : requested) {
                IFileSpec hit = existing.get(spec.getAnnotatedPreferredPathString());
                if (hit != null) {
                    found.add(hit);
                }
            }
            return found;
        });
        when(server.execStreamCmd(eq("print"), any(String[].class))).thenAnswer(invocation -> {
            String[] argv = invocation.getArgument(1);
            List<String> pathsAndContents = new ArrayList<>();
            for (String annotated : argv) {
                pathsAndContents.add(annotated.substring(0, annotated.indexOf('@')));
                pathsAndContents.add(contentByRevision.get(annotated));
            }
            return printStream(pathsAndContents.toArray(new String[0]));
        });
        analyzer.relocateChangedFilePaths(p4Context, Collections.<String>emptySet(), BASE_TREE, "100",
                CURRENT_TREE, Collections.<String>emptySet());

        // when
        Map<String, FileContentPair> contents = analyzer.loadFileContentsFromLocation(p4Context,
                new HashSet<>(Arrays.asList("rel/pom.xml", "shop/pom.xml")), BASE_TREE, "100", CURRENT_TREE);

        // then
        assertEquals(new FileContentPair("<v140/>\n", "<v141/>\n"), contents.get("rel/pom.xml"));
        assertEquals(new FileContentPair("<shop-old/>\n", "<shop-new/>\n"), contents.get("shop/pom.xml"));
        ArgumentCaptor<String[]> argv = ArgumentCaptor.forClass(String[].class);
        verify(server, times(4)).execStreamCmd(eq("print"), argv.capture());
        Set<String> printed = new HashSet<>();
        for (String[] call : argv.getAllValues()) {
            printed.addAll(Arrays.asList(call));
        }
        assertEquals(new HashSet<>(Arrays.asList(basePom + "@104", shopPom + "@100", currentPom + "@127",
                shopPom + "@121")), printed);
        verify(server, times(2)).getDepotFiles(any(), any(GetDepotFilesOptions.class));
    }

    /**
     * Build a stubbed {@code p4 where} resolution spec.
     *
     * @param depotPath the depot path, or null for an unmapped or overridden entry
     * @param localPath the local path
     * @return the stubbed spec
     */
    private static IFileSpec whereSpec(String depotPath, String localPath) {
        IFileSpec spec = mock(IFileSpec.class);
        when(spec.getDepotPathString()).thenReturn(depotPath);
        when(spec.getLocalPathString()).thenReturn(localPath);
        return spec;
    }

    /**
     * Build a stubbed {@code p4 files} result for a file that exists at the queried changelist.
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
     * Build one stubbed {@code p4 diff2} result.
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
}
