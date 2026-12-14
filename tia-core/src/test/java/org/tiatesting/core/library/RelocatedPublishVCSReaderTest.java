package org.tiatesting.core.library;

import org.junit.jupiter.api.Test;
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

/**
 * Verifies {@link RelocatedPublishVCSReader}: only the baseline commit's range is answered across
 * the relocation, and anything the wrapped reader cannot answer across it falls back to the
 * ordinary answer.
 */
class RelocatedPublishVCSReaderTest {

    private static final Relocation RELOCATION = Relocation.between(
            "//libs/billing/releases/1.4.0/billing-core", "//libs/billing/releases/1.4.1/billing-core");
    private static final Set<String> OTHER_TREES = Collections.singleton("//libs/billing/releases/1.3.0");
    private static final Set<String> RANGE = new HashSet<>(Arrays.asList("rel/pom.xml", "rel/db/V1.sql"));

    /**
     * The baseline commit's range is the window across the two trees, built from the range listing.
     */
    @Test
    void baselineRangeIsAnsweredAcrossTheTrees() {
        // given
        StubReader stub = new StubReader();
        stub.window = Collections.singleton("rel/pom.xml");
        VCSReader reader = new RelocatedPublishVCSReader(stub, RELOCATION, "c140", OTHER_TREES);

        // when
        Set<String> changed = reader.getChangedFilePaths("c140", false);

        // then
        assertEquals(Collections.singleton("rel/pom.xml"), changed);
        assertEquals(Collections.singletonList(RANGE + " //libs/billing/releases/1.4.0@c140->"
                + "//libs/billing/releases/1.4.1 without " + OTHER_TREES), stub.relocations);
    }

    /**
     * Where the source begins is asked of the wrapped reader.
     */
    @Test
    void whereTheSourceBeginsIsAskedOfTheWrappedReader() {
        // given
        StubReader stub = new StubReader();
        VCSReader reader = new RelocatedPublishVCSReader(stub, RELOCATION, "c140", OTHER_TREES);

        // when
        String commit = reader.resolveSourceCommit("c140", Collections.singletonList("/ws/rel/src/main/java"));

        // then
        assertEquals("c140-resolved", commit);
    }

    /**
     * Another range, local changes, and trees the reader cannot compare are answered as usual.
     */
    @Test
    void otherQuestionsAndUncomparableTreesGetTheRange() {
        // given
        StubReader stub = new StubReader();
        VCSReader reader = new RelocatedPublishVCSReader(stub, RELOCATION, "c140", OTHER_TREES);

        // when
        Set<String> otherRange = reader.getChangedFilePaths("c150", false);
        Set<String> local = reader.getChangedFilePaths("c140", true);
        Set<String> uncomparable = reader.getChangedFilePaths("c140", false);

        // then
        assertEquals(RANGE, otherRange);
        assertEquals(RANGE, local);
        assertEquals(RANGE, uncomparable);
        assertEquals(1, stub.relocations.size());
    }

    /**
     * Content for the baseline commit's range is read across the trees; when that is unavailable,
     * and for any other range, it is loaded as usual.
     */
    @Test
    void contentIsReadAcrossTheTreesOrAsUsual() {
        // given
        StubReader stub = new StubReader();
        VCSReader reader = new RelocatedPublishVCSReader(stub, RELOCATION, "c140", OTHER_TREES);
        Set<String> pom = Collections.singleton("rel/pom.xml");

        // when
        Map<String, FileContentPair> unavailable = reader.loadFileContents(pom, "c140", false);
        stub.relocatedContent = Collections.singletonMap("rel/pom.xml", new FileContentPair("<v140/>", "<v141/>"));
        Map<String, FileContentPair> relocated = reader.loadFileContents(pom, "c140", false);
        Map<String, FileContentPair> otherRange = reader.loadFileContents(pom, "c150", false);

        // then
        assertEquals(new FileContentPair("<same-path/>", "<v141/>"), unavailable.get("rel/pom.xml"));
        assertEquals(new FileContentPair("<v140/>", "<v141/>"), relocated.get("rel/pom.xml"));
        assertEquals(new FileContentPair("<same-path/>", "<v141/>"), otherRange.get("rel/pom.xml"));
        assertEquals(Arrays.asList("c140", "c150"), stub.ordinaryContentBases);
    }

    /**
     * Closing leaves the wrapped reader open for its owner.
     */
    @Test
    void closingLeavesTheWrappedReaderOpen() {
        // given
        StubReader stub = new StubReader();
        VCSReader reader = new RelocatedPublishVCSReader(stub, RELOCATION, "c140", OTHER_TREES);

        // when
        reader.close();

        // then
        assertFalse(stub.closed);
    }

    /** A reader with a fixed range listing and configurable answers across trees. */
    private static final class StubReader implements VCSReader {
        private Set<String> window;
        private Map<String, FileContentPair> relocatedContent;
        private final List<String> relocations = new ArrayList<>();
        private final List<String> ordinaryContentBases = new ArrayList<>();
        private boolean closed;

        @Override public String getBranchName() { return "main"; }
        @Override public String getHeadCommit() { return "c141"; }
        @Override public String resolveSourceCommit(String commit, List<String> sourceDirs) {
            return commit + "-resolved";
        }
        @Override public boolean isHeadBehind(String commit) { return false; }

        @Override
        public Set<SourceFileDiffContext> getDiffFiles(String baseChangeNum, List<String> sourceFilesDirs,
                                                       List<String> testFilesDirs, boolean checkLocalChanges) {
            return Collections.emptySet();
        }

        @Override
        public void loadContentForDiffs(Collection<SourceFileDiffContext> diffs, String baseChangeNum,
                                        boolean checkLocalChanges) {
        }

        @Override
        public Set<String> getChangedFilePaths(String baseChangeNum, boolean checkLocalChanges) {
            return RANGE;
        }

        @Override
        public Map<String, FileContentPair> loadFileContents(Set<String> paths, String baseChangeNum,
                                                             boolean checkLocalChanges) {
            ordinaryContentBases.add(baseChangeNum);
            return Collections.singletonMap("rel/pom.xml", new FileContentPair("<same-path/>", "<v141/>"));
        }

        @Override
        public Set<String> relocateChangedFilePaths(Set<String> rangePaths, String baseLocation, String baseCommit,
                                                    String currentLocation, Set<String> otherLocations) {
            relocations.add(rangePaths + " " + baseLocation + "@" + baseCommit + "->" + currentLocation
                    + " without " + otherLocations);
            return window;
        }

        @Override
        public Map<String, FileContentPair> loadFileContentsFromLocation(Set<String> paths, String baseLocation,
                                                                         String baseCommit, String currentLocation) {
            return relocatedContent;
        }

        @Override
        public MappingDrift findMappingDrift(String baseChangeNum, Collection<SourceFileDiffContext> localDiffs) {
            return MappingDrift.none();
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
