package org.tiatesting.core.library;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Where a library's source moved between its baseline build and the build being published - a
 * per-version release branch - as the two trees the moved source lives in. The trees come from the
 * two builds' recorded module roots by stripping the trailing path segments they share, so a
 * release's parent POM and sibling files that were branched with it fall inside the tree too:
 * {@code //libs/billing/releases/1.4.0/billing-core} and
 * {@code //libs/billing/releases/1.4.1/billing-core} give the trees
 * {@code //libs/billing/releases/1.4.0} and {@code //libs/billing/releases/1.4.1}. No naming
 * convention is assumed. See the source-lines section of the library publish-time stamping chapter
 * in {@code WIKI.md}.
 */
final class Relocation {

    /** Segments of {@code //depot} once split on {@code /}: two empty ones and the depot name. */
    private static final int DEPOT_SEGMENTS = 3;

    private final String baseTree;
    private final String currentTree;

    /**
     * @param baseTree the tree the baseline build's source lived in
     * @param currentTree the tree the published build's source lives in
     */
    private Relocation(final String baseTree, final String currentTree) {
        this.baseTree = baseTree;
        this.currentTree = currentTree;
    }

    /**
     * Derive the relocation between two builds' module roots. Shared trailing segments are
     * stripped while both roots keep more than their depot name, so a module that moved to an
     * unrelated path relocates its own root only.
     *
     * @param baseModuleRoot the baseline build's module root, or null when unknown
     * @param currentModuleRoot the published build's module root, or null when unknown
     * @return the relocation, or null when either root is unknown or the module has not moved
     */
    static Relocation between(final String baseModuleRoot, final String currentModuleRoot) {
        if (baseModuleRoot == null || currentModuleRoot == null || baseModuleRoot.equals(currentModuleRoot)) {
            return null;
        }
        List<String> base = new ArrayList<>(Arrays.asList(baseModuleRoot.split("/", -1)));
        List<String> current = new ArrayList<>(Arrays.asList(currentModuleRoot.split("/", -1)));
        while (base.size() > DEPOT_SEGMENTS + 1 && current.size() > DEPOT_SEGMENTS + 1
                && base.get(base.size() - 1).equals(current.get(current.size() - 1))) {
            base.remove(base.size() - 1);
            current.remove(current.size() - 1);
        }
        return new Relocation(String.join("/", base), String.join("/", current));
    }

    /**
     * Name the trees a library's other builds were published from, each derived against the
     * current build the way {@link #between} derives the baseline's: {@code .../releases/1.4.4/core}
     * against {@code .../releases/1.4.5/core} gives {@code .../releases/1.4.4}, and a development
     * line's module root against a release gives that root. A tree equal to the current tree, or
     * one that contains it or lies under it, is left out, so a change to the current release's own
     * files is never mistaken for another build's.
     *
     * @param moduleRoots the module roots recorded on the library's ledger rows; nulls are skipped
     * @param currentModuleRoot the module root of the build being published
     * @return the other trees, in a stable order; empty when there are none
     */
    static Set<String> treesOfOtherBuilds(final Collection<String> moduleRoots, final String currentModuleRoot) {
        Set<String> trees = new TreeSet<>();
        for (String moduleRoot : moduleRoots) {
            Relocation relocation = between(moduleRoot, currentModuleRoot);
            if (relocation == null) {
                continue;
            }
            String tree = relocation.getBaseTree();
            String currentTree = relocation.getCurrentTree();
            if (!tree.equals(currentTree) && !isUnder(tree, currentTree) && !isUnder(currentTree, tree)) {
                trees.add(tree);
            }
        }
        return trees;
    }

    /**
     * Whether a path lies below a root, on a segment boundary.
     *
     * @param path the path to test
     * @param root the root
     * @return true when {@code path} is strictly below {@code root}
     */
    private static boolean isUnder(final String path, final String root) {
        return path.startsWith(root + "/");
    }

    /**
     * The tree the baseline build's source lived in.
     *
     * @return the base tree root
     */
    String getBaseTree() {
        return baseTree;
    }

    /**
     * The tree the published build's source lives in.
     *
     * @return the current tree root
     */
    String getCurrentTree() {
        return currentTree;
    }

    /**
     * Describe the relocation for logging.
     *
     * @return the base tree and the current tree, as {@code base -> current}
     */
    @Override
    public String toString() {
        return baseTree + " -> " + currentTree;
    }
}
