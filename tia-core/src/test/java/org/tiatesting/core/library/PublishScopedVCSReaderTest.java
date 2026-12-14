package org.tiatesting.core.library;

import org.junit.jupiter.api.Test;
import org.tiatesting.core.diff.ChangeType;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.vcs.FileContentPair;
import org.tiatesting.core.vcs.MappingDrift;
import org.tiatesting.core.vcs.VCSReader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Coverage for {@link PublishScopedVCSReader}: a repeated question goes to the VCS once, a
 * different question is asked afresh, and diff content is loaded once per diff object.
 */
class PublishScopedVCSReaderTest {

    private static final List<String> DIRS = Collections.singletonList("/ws/lib/src/main/java");

    @Test
    void theSameDiffIsReadOnceAndADifferentRangeIsReadAgain() {
        // given a reader over a counting VCS
        CountingVCSReader vcs = new CountingVCSReader();
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);

        // when two schemas ask for the diff from one baseline and a third from another
        Set<SourceFileDiffContext> first = reader.getDiffFiles("c0", DIRS, Collections.<String>emptyList(), false);
        Set<SourceFileDiffContext> second = reader.getDiffFiles("c0", new ArrayList<>(DIRS),
                Collections.<String>emptyList(), false);
        reader.getDiffFiles("c5", DIRS, Collections.<String>emptyList(), false);

        // then the VCS was asked once per range and the same diff objects are shared
        assertEquals(Arrays.asList("c0", "c5"), vcs.diffBases);
        assertSame(first, second);
    }

    @Test
    void contentIsLoadedOncePerDiffObject() {
        // given a cached diff whose content one schema has already loaded
        CountingVCSReader vcs = new CountingVCSReader();
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);
        Set<SourceFileDiffContext> diffs = reader.getDiffFiles("c0", DIRS, Collections.<String>emptyList(), false);
        reader.loadContentForDiffs(diffs, "c0", false);

        // when a second schema loads the same diffs plus one new diff object
        SourceFileDiffContext other = new SourceFileDiffContext("B.java", "B.java", ChangeType.MODIFY);
        List<SourceFileDiffContext> again = new ArrayList<>(diffs);
        again.add(other);
        reader.loadContentForDiffs(again, "c0", false);

        // then only the new object reached the VCS, and the shared one kept its loaded content
        assertEquals(2, vcs.contentLoads.size());
        assertEquals(Collections.singletonList(other), vcs.contentLoads.get(1));
        assertEquals("loaded", diffs.iterator().next().getSourceContentNew());
    }

    @Test
    void changedPathsFileContentsAndHeadAreReadOnce() {
        // given a reader over a counting VCS
        CountingVCSReader vcs = new CountingVCSReader();
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);
        Set<String> paths = new HashSet<>(Collections.singletonList("lib/pom.xml"));

        // when each question is asked twice
        for (int i = 0; i < 2; i++) {
            reader.getChangedFilePaths("c0", false);
            reader.loadFileContents(paths, "c0", false);
            reader.getHeadCommit();
        }

        // then the VCS answered each once
        assertEquals(1, vcs.changedPathReads);
        assertEquals(1, vcs.fileContentReads);
        assertEquals(1, vcs.headReads);
    }

    @Test
    void theSourceLineIsResolvedOnceEvenWhenUnknown() {
        // given a VCS that cannot identify the line
        CountingVCSReader vcs = new CountingVCSReader();
        vcs.line = null;
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);

        // when three schemas ask for the publishing module's line
        for (int i = 0; i < 3; i++) {
            assertNull(reader.getSourceLine(DIRS, "main"));
        }

        // then the VCS was asked once
        assertEquals(1, vcs.sourceLineReads);
    }

    /**
     * A diff from a baseline build on another line is asked of the VCS once per line and commit,
     * including an unpairable answer, and a different baseline line is asked afresh.
     */
    @Test
    void theDiffFromAnotherLineIsReadOncePerLineAndCommit() {
        // given
        CountingVCSReader vcs = new CountingVCSReader();
        vcs.unpairableLine = "//libA/releases/1.3.0/src";
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);

        // when
        Set<SourceFileDiffContext> first = reader.getDiffFilesFromLine("//libA/releases/1.4.0/src", "c140", DIRS);
        Set<SourceFileDiffContext> second = reader.getDiffFilesFromLine("//libA/releases/1.4.0/src", "c140",
                new ArrayList<>(DIRS));
        for (int i = 0; i < 2; i++) {
            assertNull(reader.getDiffFilesFromLine("//libA/releases/1.3.0/src", "c130", DIRS));
        }

        // then
        assertEquals(Arrays.asList("//libA/releases/1.4.0/src@c140", "//libA/releases/1.3.0/src@c130"),
                vcs.fromLineReads);
        assertSame(first, second);
    }

    /**
     * Where the source begins is asked of the VCS once per commit and set of directories.
     */
    @Test
    void whereTheSourceBeginsIsResolvedOncePerCommit() {
        // given
        CountingVCSReader vcs = new CountingVCSReader();
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);
        List<String> dirs = Collections.singletonList("/ws/rel/src/main/java");

        // when
        for (int i = 0; i < 3; i++) {
            assertEquals("c63", reader.resolveSourceCommit("c62", dirs));
        }
        String unchanged = reader.resolveSourceCommit("c50", dirs);

        // then
        assertEquals("c50", unchanged);
        assertEquals(Arrays.asList("c62", "c50"), vcs.sourceCommitReads);
    }

    /**
     * The module location is resolved once per directory, even when unknown.
     */
    @Test
    void theModuleLocationIsResolvedOnceEvenWhenUnknown() {
        // given
        CountingVCSReader vcs = new CountingVCSReader();
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);

        // when
        for (int i = 0; i < 3; i++) {
            assertNull(reader.getModuleLocation("/ws/rel/billing-core"));
        }

        // then
        assertEquals(1, vcs.moduleLocationReads);
    }

    /**
     * A relocated window and relocated content are asked of the VCS once per question, including a
     * window the VCS cannot build, and a different baseline tree is asked afresh.
     */
    @Test
    void relocatedWindowAndContentAreReadOncePerQuestion() {
        // given
        CountingVCSReader vcs = new CountingVCSReader();
        PublishScopedVCSReader reader = new PublishScopedVCSReader(vcs);
        Set<String> range = new HashSet<>(Arrays.asList("rel/pom.xml", "rel/db/V1.sql"));

        // when
        Set<String> others = Collections.singleton("//libs/releases/1.3.0");
        Set<String> first = reader.relocateChangedFilePaths(range, "//libs/releases/1.4.0", "c140", "//libs/releases/1.4.1",
                others);
        Set<String> second = reader.relocateChangedFilePaths(new HashSet<>(range), "//libs/releases/1.4.0", "c140",
                "//libs/releases/1.4.1", new HashSet<>(others));
        for (int i = 0; i < 2; i++) {
            assertNull(reader.relocateChangedFilePaths(range, "//libs/releases/1.3.0", "c130", "//libs/releases/1.4.1",
                    Collections.<String>emptySet()));
            reader.loadFileContentsFromLocation(Collections.singleton("rel/pom.xml"), "//libs/releases/1.4.0", "c140",
                    "//libs/releases/1.4.1");
        }

        // then
        assertEquals(Arrays.asList("//libs/releases/1.4.0@c140", "//libs/releases/1.3.0@c130"), vcs.relocationReads);
        assertEquals(first, second);
        assertEquals(1, vcs.relocatedContentReads);
    }

    @Test
    void closingLeavesTheOwnersReaderOpen() {
        // given a reader over a VCS reader the publishing build owns
        CountingVCSReader vcs = new CountingVCSReader();

        // when the publish-scoped reader is closed
        new PublishScopedVCSReader(vcs).close();

        // then the owner's reader is still open
        assertFalse(vcs.closed);
    }

    /** A VCS reader that counts each question and returns one diff from any range. */
    private static final class CountingVCSReader implements VCSReader {
        private final List<String> diffBases = new ArrayList<>();
        private final List<List<SourceFileDiffContext>> contentLoads = new ArrayList<>();
        private int changedPathReads;
        private int fileContentReads;
        private int headReads;
        private int sourceLineReads;
        private String line = "main";
        private boolean closed;
        private final List<String> fromLineReads = new ArrayList<>();
        private String unpairableLine;
        private int moduleLocationReads;
        private final List<String> sourceCommitReads = new ArrayList<>();
        private final List<String> relocationReads = new ArrayList<>();
        private int relocatedContentReads;

        @Override public String getBranchName() { return "main"; }

        @Override
        public String getHeadCommit() {
            headReads++;
            return "c9";
        }

        @Override public boolean isHeadBehind(String commit) { return false; }

        @Override
        public Set<SourceFileDiffContext> getDiffFiles(String baseChangeNum, List<String> sourceFilesDirs,
                                                       List<String> testFilesDirs, boolean checkLocalChanges) {
            diffBases.add(baseChangeNum);
            return new HashSet<>(Collections.singletonList(
                    new SourceFileDiffContext("A.java", "A.java", ChangeType.MODIFY)));
        }

        @Override
        public Set<SourceFileDiffContext> getDiffFilesFromLine(String baseLine, String baseCommit,
                                                               List<String> sourceFilesDirs) {
            fromLineReads.add(baseLine + "@" + baseCommit);
            if (baseLine.equals(unpairableLine)) {
                return null;
            }
            return new HashSet<>(Collections.singletonList(
                    new SourceFileDiffContext("A.java", "A.java", ChangeType.MODIFY)));
        }

        @Override
        public void loadContentForDiffs(Collection<SourceFileDiffContext> diffs, String baseChangeNum,
                                        boolean checkLocalChanges) {
            contentLoads.add(new ArrayList<>(diffs));
            for (SourceFileDiffContext diff : diffs) {
                diff.setSourceContentNew("loaded");
            }
        }

        @Override
        public Set<String> getChangedFilePaths(String baseChangeNum, boolean checkLocalChanges) {
            changedPathReads++;
            return new HashSet<>();
        }

        @Override
        public Map<String, FileContentPair> loadFileContents(Set<String> paths, String baseChangeNum,
                                                             boolean checkLocalChanges) {
            fileContentReads++;
            return Collections.emptyMap();
        }

        @Override
        public MappingDrift findMappingDrift(String baseChangeNum, Collection<SourceFileDiffContext> localDiffs) {
            return null;
        }

        @Override
        public String getSourceLine(List<String> sourceDirs, String workspaceBranch) {
            sourceLineReads++;
            return line;
        }

        @Override
        public String getModuleLocation(String moduleDir) {
            moduleLocationReads++;
            return null;
        }

        @Override
        public String resolveSourceCommit(String commit, List<String> sourceDirs) {
            sourceCommitReads.add(commit);
            return "c62".equals(commit) ? "c63" : commit;
        }

        @Override
        public Set<String> relocateChangedFilePaths(Set<String> rangePaths, String baseLocation, String baseCommit,
                                                    String currentLocation, Set<String> otherLocations) {
            relocationReads.add(baseLocation + "@" + baseCommit);
            return baseLocation.endsWith("1.3.0") ? null : new HashSet<>(Collections.singletonList("rel/pom.xml"));
        }

        @Override
        public Map<String, FileContentPair> loadFileContentsFromLocation(Set<String> paths, String baseLocation,
                                                                         String baseCommit, String currentLocation) {
            relocatedContentReads++;
            return Collections.emptyMap();
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
