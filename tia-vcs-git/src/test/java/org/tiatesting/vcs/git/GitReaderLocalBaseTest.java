package org.tiatesting.vcs.git;

import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.diff.SourceFileDiffContext;
import org.tiatesting.core.vcs.FileContentPair;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that Git local-changes mode diffs the working copy against the local base - the merge
 * base of {@code HEAD} and the stored mapping commit - rather than against {@code HEAD}, so the
 * developer's commits the mapping doesn't have are selected as well as their uncommitted edits.
 * Covers a workspace ahead of, behind, and branched off an older commit than the stored commit,
 * and the fall-backs to {@code HEAD}. Builds a throwaway on-disk Git repository per test via JGit.
 */
class GitReaderLocalBaseTest {

    private static final String SOURCE_DIR = "src/main/java";
    private static final String FOO = SOURCE_DIR + "/com/example/Foo.java";
    private static final String BAR = SOURCE_DIR + "/com/example/Bar.java";
    private static final String BAZ = SOURCE_DIR + "/com/example/Baz.java";
    private static final String POM = "pom.xml";

    private File tempDir;
    private Git git;

    /**
     * Create an empty repository in a fresh temp directory.
     *
     * @throws Exception if the repository can't be created.
     */
    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("tia-git-local-base-").toFile();
        git = Git.init().setDirectory(tempDir).setInitialBranch("main").call();
    }

    /**
     * Close the repository and delete the temp directory.
     *
     * @throws Exception if cleanup fails.
     */
    @AfterEach
    void tearDown() throws Exception {
        if (git != null) {
            git.getRepository().close();
            git.close();
        }
        if (tempDir != null) {
            FileUtils.deleteDirectory(tempDir);
        }
    }

    @Test
    void workspaceAheadDiffsFromTheStoredCommitIncludingLocalCommits() throws Exception {
        // given - the mapping is at A; the developer committed an edit to Foo, then edited Bar
        // without committing
        String storedCommit = commitFiles("A", FOO, "foo-a", BAR, "bar-a", BAZ, "baz-a");
        commitFiles("local commit", FOO, "foo-committed");
        writeFile(BAR, "bar-local");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, SourceFileDiffContext> diffs = localDiffsWithContent(reader, storedCommit);

            // then - both files are in the diff and each "before" is the mapped version at A
            assertEquals(new HashSet<>(Arrays.asList(FOO, BAR)), diffs.keySet());
            assertEquals("foo-a", diffs.get(FOO).getSourceContentOriginal());
            assertEquals("foo-committed", diffs.get(FOO).getSourceContentNew());
            assertEquals("bar-a", diffs.get(BAR).getSourceContentOriginal());
            assertEquals("bar-local", diffs.get(BAR).getSourceContentNew());
        } finally {
            reader.close();
        }
    }

    @Test
    void workspaceAheadIncludesOtherCommitsSinceTheStoredCommit() throws Exception {
        // given - the mapping is at A; someone else's commit B edited Baz, and the developer synced
        // to B and edited Foo locally
        String storedCommit = commitFiles("A", FOO, "foo-a", BAZ, "baz-a");
        commitFiles("B", BAZ, "baz-b");
        writeFile(FOO, "foo-local");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, SourceFileDiffContext> diffs = localDiffsWithContent(reader, storedCommit);

            // then - B's change to Baz is not in the mapping, so it is selected too
            assertEquals(new HashSet<>(Arrays.asList(FOO, BAZ)), diffs.keySet());
            assertEquals("baz-a", diffs.get(BAZ).getSourceContentOriginal());
            assertEquals("baz-b", diffs.get(BAZ).getSourceContentNew());
        } finally {
            reader.close();
        }
    }

    @Test
    void committedChangeRevertedInTheWorkingCopyIsNotInTheDiff() throws Exception {
        // given - the mapping is at A; a local commit edited Foo and the working copy undid it
        String storedCommit = commitFiles("A", FOO, "foo-a");
        commitFiles("local commit", FOO, "foo-committed");
        writeFile(FOO, "foo-a");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, SourceFileDiffContext> diffs = localDiffsWithContent(reader, storedCommit);

            // then - Foo matches the mapped version again
            assertEquals(Collections.emptySet(), diffs.keySet());
        } finally {
            reader.close();
        }
    }

    @Test
    void workspaceBehindDiffsFromHead() throws Exception {
        // given - main: A, then B edits Foo (the mapping is at B). The workspace is at A with an
        // uncommitted edit to Bar.
        String commitA = commitFiles("A", FOO, "foo-a", BAR, "bar-a");
        String storedCommit = commitFiles("B", FOO, "foo-b");
        git.checkout().setCreateBranch(true).setName("old").setStartPoint(commitA).call();
        writeFile(BAR, "bar-local");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, SourceFileDiffContext> diffs = localDiffsWithContent(reader, storedCommit);

            // then - only the uncommitted edit; B's change to Foo is not reversed into the diff
            assertEquals(Collections.singleton(BAR), diffs.keySet());
            assertEquals("bar-a", diffs.get(BAR).getSourceContentOriginal());
        } finally {
            reader.close();
        }
    }

    @Test
    void branchOffAnOlderCommitDiffsFromTheForkPoint() throws Exception {
        // given - main: A, then B edits Foo (the mapping is at B). The feature branch forked at A,
        // committed an edit to Bar, and has an uncommitted edit to Baz.
        String commitA = commitFiles("A", FOO, "foo-a", BAR, "bar-a", BAZ, "baz-a");
        String storedCommit = commitFiles("B", FOO, "foo-b");
        git.checkout().setCreateBranch(true).setName("feature").setStartPoint(commitA).call();
        commitFiles("feature commit", BAR, "bar-feature");
        writeFile(BAZ, "baz-local");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, SourceFileDiffContext> diffs = localDiffsWithContent(reader, storedCommit);

            // then - the branch's commit and the uncommitted edit, both from A; main's Foo change
            // is not reversed into the diff
            assertEquals(new HashSet<>(Arrays.asList(BAR, BAZ)), diffs.keySet());
            assertEquals("bar-a", diffs.get(BAR).getSourceContentOriginal());
            assertEquals("bar-feature", diffs.get(BAR).getSourceContentNew());
        } finally {
            reader.close();
        }
    }

    @Test
    void storedCommitNotInTheRepositoryFallsBackToHead() throws Exception {
        // given - a local commit edits Foo, Bar is edited without committing, and the stored commit
        // has never been fetched
        commitFiles("A", FOO, "foo-a", BAR, "bar-a");
        commitFiles("local commit", FOO, "foo-committed");
        writeFile(BAR, "bar-local");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, SourceFileDiffContext> diffs = localDiffsWithContent(reader,
                    "0123456789abcdef0123456789abcdef01234567");

            // then - only the uncommitted edit, as before
            assertEquals(Collections.singleton(BAR), diffs.keySet());
            assertEquals("bar-a", diffs.get(BAR).getSourceContentOriginal());
        } finally {
            reader.close();
        }
    }

    @Test
    void noStoredCommitFallsBackToHead() throws Exception {
        // given - a local commit edits Foo and Bar is edited without committing; there is no mapping
        commitFiles("A", FOO, "foo-a", BAR, "bar-a");
        commitFiles("local commit", FOO, "foo-committed");
        writeFile(BAR, "bar-local");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, SourceFileDiffContext> diffs = localDiffsWithContent(reader, null);

            // then
            assertEquals(Collections.singleton(BAR), diffs.keySet());
        } finally {
            reader.close();
        }
    }

    @Test
    void changedFilePathsIncludeLocalCommitsOfAnyFileType() throws Exception {
        // given - the mapping is at A; a local commit edits the POM and Bar is edited without
        // committing
        String storedCommit = commitFiles("A", POM, "<project>a</project>", BAR, "bar-a");
        commitFiles("local commit", POM, "<project>b</project>");
        writeFile(BAR, "bar-local");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Set<String> paths = reader.getChangedFilePaths(storedCommit, true);

            // then
            assertEquals(new HashSet<>(Arrays.asList(POM, BAR)), paths);
        } finally {
            reader.close();
        }
    }

    @Test
    void loadFileContentsReadsTheBeforeSideAtTheLocalBase() throws Exception {
        // given - the mapping is at A and a local commit edits the POM, with no uncommitted edit
        String storedCommit = commitFiles("A", POM, "<project>a</project>");
        commitFiles("local commit", POM, "<project>b</project>");

        GitReader reader = new GitReader(tempDir.getAbsolutePath());
        try {
            // when
            Map<String, FileContentPair> contents = reader.loadFileContents(Collections.singleton(POM),
                    storedCommit, true);

            // then - "before" is the POM at A, "after" the working copy
            assertEquals(new FileContentPair("<project>a</project>", "<project>b</project>"), contents.get(POM));
        } finally {
            reader.close();
        }
    }

    /**
     * Run the local-mode diff and content load the way test selection does, keyed by fetch key.
     *
     * @param reader the reader over the test repository.
     * @param storedCommit the stored mapping commit, or {@code null} for none.
     * @return the local diffs with content loaded, keyed by repo-relative path.
     */
    private static Map<String, SourceFileDiffContext> localDiffsWithContent(GitReader reader, String storedCommit) {
        Set<SourceFileDiffContext> diffs = reader.getDiffFiles(storedCommit,
                Collections.singletonList(SOURCE_DIR), Collections.emptyList(), true);
        reader.loadContentForDiffs(diffs, storedCommit, true);
        Map<String, SourceFileDiffContext> byPath = new HashMap<>();
        for (SourceFileDiffContext diff : diffs) {
            byPath.put(diff.getVcsFetchKey(), diff);
        }
        return byPath;
    }

    /**
     * Write each (path, content) pair and commit them.
     *
     * @param message the commit message.
     * @param pathsAndContents alternating repo-relative paths and contents.
     * @return the SHA of the created commit.
     * @throws Exception if any write or JGit operation fails.
     */
    private String commitFiles(String message, String... pathsAndContents) throws Exception {
        List<String> args = Arrays.asList(pathsAndContents);
        for (int i = 0; i < args.size(); i += 2) {
            writeFile(args.get(i), args.get(i + 1));
        }
        git.add().addFilepattern(".").call();
        return git.commit().setMessage(message).setAuthor("tia", "tia@example.com")
                .setCommitter("tia", "tia@example.com").setSign(false).call().getName();
    }

    /**
     * Write {@code content} to {@code relativePath} under the repo, creating parent directories.
     *
     * @param relativePath the repo-relative file path.
     * @param content the file content to write.
     * @throws Exception if the write fails.
     */
    private void writeFile(String relativePath, String content) throws Exception {
        File file = new File(tempDir, relativePath);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }
}
