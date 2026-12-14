package org.tiatesting.core.diff;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies how {@link SourceFileDiffContext} names the handle its "before" content is read from.
 */
class SourceFileDiffContextTest {

    /**
     * With no original-side key set, both sides read through the one fetch key.
     */
    @Test
    void originalFetchKeyDefaultsToTheFetchKey() {
        // given
        SourceFileDiffContext diff = new SourceFileDiffContext("a/Foo.java", "a/Foo.java", ChangeType.MODIFY);
        diff.setVcsFetchKey("//depot/libs/libA/main/src/main/java/a/Foo.java");

        // when
        String originalKey = diff.getOriginalVcsFetchKey();

        // then
        assertEquals("//depot/libs/libA/main/src/main/java/a/Foo.java", originalKey);
    }

    /**
     * A diff between two source locations reads its "before" side from the base location.
     */
    @Test
    void originalFetchKeyIsTheBaseLocationWhenSet() {
        // given
        SourceFileDiffContext diff = new SourceFileDiffContext("a/Foo.java", "a/Foo.java", ChangeType.MODIFY);
        diff.setVcsFetchKey("//depot/libs/libA/releases/1.4.1/src/main/java/a/Foo.java");
        diff.setOriginalVcsFetchKey("//depot/libs/libA/releases/1.4.0/src/main/java/a/Foo.java");

        // when
        String originalKey = diff.getOriginalVcsFetchKey();

        // then
        assertEquals("//depot/libs/libA/releases/1.4.0/src/main/java/a/Foo.java", originalKey);
        assertEquals("//depot/libs/libA/releases/1.4.1/src/main/java/a/Foo.java", diff.getVcsFetchKey());
    }

    /**
     * A diff with no pinned changelists reads both sides at the ends of the caller's range.
     */
    @Test
    void fetchCommitsDefaultToTheCallersRange() {
        // given
        SourceFileDiffContext diff = new SourceFileDiffContext("a/Foo.java", "a/Foo.java", ChangeType.MODIFY);

        // when
        String fetchCommit = diff.getVcsFetchCommit();
        String originalFetchCommit = diff.getOriginalVcsFetchCommit();

        // then
        assertNull(fetchCommit);
        assertNull(originalFetchCommit);
    }

    /**
     * Pinned changelists are kept per side and do not take part in equality, like the fetch keys.
     */
    @Test
    void pinnedFetchCommitsAreKeptPerSideAndIgnoredByEquality() {
        // given
        SourceFileDiffContext pinned = new SourceFileDiffContext("a/Foo.java", "a/Foo.java", ChangeType.MODIFY);
        SourceFileDiffContext unpinned = new SourceFileDiffContext("a/Foo.java", "a/Foo.java", ChangeType.MODIFY);

        // when
        pinned.setOriginalVcsFetchCommit("104");
        pinned.setVcsFetchCommit("127");

        // then
        assertEquals("104", pinned.getOriginalVcsFetchCommit());
        assertEquals("127", pinned.getVcsFetchCommit());
        assertEquals(unpinned, pinned);
        assertEquals(unpinned.hashCode(), pinned.hashCode());
    }
}
