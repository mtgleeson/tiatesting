package org.tiatesting.core.library;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Verifies {@link Relocation#between}: the trees a library's source moved between. */
class RelocationTest {

    /**
     * Module roots on two release branches give the release trees, so files branched alongside the
     * module (the release's parent POM) fall inside them.
     */
    @Test
    void sharedTrailingSegmentsAreStripped() {
        // given
        String base = "//libs/billing/releases/1.4.0/billing-core";
        String current = "//libs/billing/releases/1.4.1/billing-core";

        // when
        Relocation relocation = Relocation.between(base, current);

        // then
        assertEquals("//libs/billing/releases/1.4.0", relocation.getBaseTree());
        assertEquals("//libs/billing/releases/1.4.1", relocation.getCurrentTree());
    }

    /**
     * A module root that is itself the release root relocates as it is.
     */
    @Test
    void rootsWithNoSharedTailRelocateAsTheyAre() {
        // given
        String base = "//libs/billing/releases/1.4.0";
        String current = "//libs/billing/releases/1.4.1";

        // when
        Relocation relocation = Relocation.between(base, current);

        // then
        assertEquals(base, relocation.getBaseTree());
        assertEquals(current, relocation.getCurrentTree());
    }

    /**
     * Stripping stops above the depot: a module moved between depots keeps a path below each.
     */
    @Test
    void strippingNeverReachesTheDepotAlone() {
        // given
        String base = "//old/billing";
        String current = "//new/billing";

        // when
        Relocation relocation = Relocation.between(base, current);

        // then
        assertEquals("//old/billing", relocation.getBaseTree());
        assertEquals("//new/billing", relocation.getCurrentTree());
    }

    /**
     * An unknown root, or a module that has not moved, gives no relocation.
     */
    @Test
    void unknownOrUnmovedRootsGiveNoRelocation() {
        // given
        String root = "//libs/billing/main/billing-core";

        // when
        Relocation unknownBase = Relocation.between(null, root);
        Relocation unknownCurrent = Relocation.between(root, null);
        Relocation unmoved = Relocation.between(root, root);

        // then
        assertNull(unknownBase);
        assertNull(unknownCurrent);
        assertNull(unmoved);
    }

    /**
     * The other builds' trees are derived against the current build like the baseline's: other
     * releases, the development line, and the current tree's own root are told apart, and a tree
     * containing the current one, a repeat of the current root and unknown roots are left out.
     */
    @Test
    void treesOfOtherBuildsAreDerivedAgainstTheCurrentBuild() {
        // given
        String current = "//libs/billing/releases/1.4.5/billing-core";
        List<String> roots = Arrays.asList(
                "//libs/billing/releases/1.4.3/billing-core",
                "//libs/billing/releases/1.4.4/billing-core",
                "//libs/billing/releases/1.4.4/billing-core",
                "//libs/billing/main/billing-core",
                "//libs/billing/releases/1.4.5/billing-core",
                "//libs/billing/releases/billing-core",
                null);

        // when
        Set<String> trees = Relocation.treesOfOtherBuilds(roots, current);

        // then
        assertEquals(new LinkedHashSet<>(Arrays.asList("//libs/billing/main", "//libs/billing/releases/1.4.3",
                "//libs/billing/releases/1.4.4")), trees);
    }
}
