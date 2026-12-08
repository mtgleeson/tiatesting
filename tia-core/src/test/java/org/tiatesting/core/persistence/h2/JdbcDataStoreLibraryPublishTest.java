package org.tiatesting.core.persistence.h2;

import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.model.LibraryPublish;
import org.tiatesting.core.model.PendingLibraryForcedSelection;
import org.tiatesting.core.model.PendingLibraryImpactedMethod;
import org.tiatesting.core.model.TrackedLibrary;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage 1 coverage for the publish-ledger schema and CRUD ({@code tia_library_publish}, the
 * ledger columns added to {@code tia_library} and the pending table). Verifies sequence
 * assignment, round trips, the hash-then-version lookup precedence with highest-seq wins, and
 * the cascade delete from {@code tia_library}. See the library publish-time stamping chapter in {@code WIKI.md}.
 */
class JdbcDataStoreLibraryPublishTest {

    private static final String LIB = "com.example:lib";

    private JdbcDataStore dataStore;
    private File tempDir;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-ledger-", "");
        tempDir.delete();
        tempDir.mkdirs();
        dataStore = new JdbcDataStore(new H2Dialect(), new H2ConnectionProvider(H2ConnectionSettings.embedded(tempDir.getAbsolutePath())), BranchSchema.schemaName("test", null), true);
        dataStore.getTiaData();
    }

    @AfterEach
    void tearDown() {
        dataStore.close();
        if (tempDir != null && tempDir.exists()) {
            for (File f : tempDir.listFiles()) {
                f.delete();
            }
            tempDir.delete();
        }
    }

    /**
     * The data store assigns the per-library sequence as max+1 on each persist and sets it on the
     * given object, and sequences are independent between libraries.
     */
    @Test
    void persistAssignsMonotonicSequencePerLibrary() {
        // given two tracked libraries
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistTrackedLibrary(new TrackedLibrary("com.example:other", "/projects/other", null));

        // when publishes are persisted for both
        LibraryPublish first = new LibraryPublish(LIB, "1.0.0-SNAPSHOT", "H1", "c1", 1000L);
        LibraryPublish second = new LibraryPublish(LIB, "1.0.0-SNAPSHOT", "H2", "c2", 2000L);
        LibraryPublish otherFirst = new LibraryPublish("com.example:other", "2.0.0", "H9", "c3", 3000L);
        long seq1 = dataStore.persistLibraryPublish(first, Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        long seq2 = dataStore.persistLibraryPublish(second, Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        long otherSeq = dataStore.persistLibraryPublish(otherFirst, Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

        // then sequences are monotonic per library and set on the objects, independent across libraries
        assertEquals(1L, seq1);
        assertEquals(2L, seq2);
        assertEquals(1L, otherSeq);
        assertEquals(1L, first.getPublishSeq());
        assertEquals(2L, second.getPublishSeq());
    }

    /**
     * A publish persisted with impacted method ids writes the ledger row and the stamp rows
     * together: the stamp carries the assigned sequence and the published version as its
     * display version.
     */
    @Test
    void persistWithImpactedMethodsWritesStampCarryingAssignedSequence() {
        // given a tracked library
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));

        // when a publish is persisted with impacted methods
        long seq = dataStore.persistLibraryPublish(
                new LibraryPublish(LIB, "1.0.0-SNAPSHOT", "H1", "c1", 1000L),
                new HashSet<>(Arrays.asList(10, 20)), Collections.<PendingLibraryForcedSelection>emptyList());

        // then the stamp batch exists with the assigned seq and published version
        List<PendingLibraryImpactedMethod> pending = dataStore.readPendingLibraryImpactedMethods(LIB);
        assertEquals(1, pending.size());
        assertEquals(seq, pending.get(0).getPublishSeq());
        assertEquals("1.0.0-SNAPSHOT", pending.get(0).getStampVersion());
        assertEquals(new HashSet<>(Arrays.asList(10, 20)), pending.get(0).getSourceMethodIds());
    }

    /**
     * A persisted ledger row round-trips all its fields and the per-library read returns rows
     * ordered by sequence ascending.
     */
    @Test
    void readLibraryPublishesRoundTripsFieldsInSequenceOrder() {
        // given a tracked library with two persisted publishes
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0-SNAPSHOT", "H1", "commitA", 1111L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0", null, "commitB", 2222L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

        // when the ledger is read back
        List<LibraryPublish> ledger = dataStore.readLibraryPublishes(LIB);

        // then both rows come back in sequence order with all fields intact (null hash included)
        assertEquals(2, ledger.size());
        assertEquals(1L, ledger.get(0).getPublishSeq());
        assertEquals("1.0.0-SNAPSHOT", ledger.get(0).getPublishedVersion());
        assertEquals("H1", ledger.get(0).getJarHash());
        assertEquals("commitA", ledger.get(0).getCommitValue());
        assertEquals(1111L, ledger.get(0).getPublishedAt());
        assertEquals(2L, ledger.get(1).getPublishSeq());
        assertEquals("1.0.0", ledger.get(1).getPublishedVersion());
        assertNull(ledger.get(1).getJarHash());
    }

    /**
     * Lookup precedence: a jar-hash match wins over a version match even when the version would
     * match a higher-sequence row - the hash identifies the exact build the consumer resolved.
     */
    @Test
    void lookupPrefersJarHashMatchOverVersionMatch() {
        // given two publishes sharing a version but with distinct hashes
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0", "H1", "c1", 1000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0", "H2", "c2", 2000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

        // when looking up with the older build's hash and the shared version
        LibraryPublish found = dataStore.lookupLibraryPublish(LIB, "H1", "1.0.0", null);

        // then the hash match (seq 1) wins over the version match (which would give seq 2)
        assertNotNull(found);
        assertEquals(1L, found.getPublishSeq());
        assertEquals("H1", found.getJarHash());
    }

    /**
     * When no ledger row matches the resolved hash, the lookup falls back to an exact
     * published-version match.
     */
    @Test
    void lookupFallsBackToVersionWhenHashUnknown() {
        // given a release publish
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0", "H1", "c1", 1000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

        // when looking up with an unknown hash but a matching version
        LibraryPublish found = dataStore.lookupLibraryPublish(LIB, "H-unknown", "1.0.0", null);

        // then the version fallback resolves the row
        assertNotNull(found);
        assertEquals(1L, found.getPublishSeq());
    }

    /**
     * Duplicate matches take the highest sequence: contents are identical or cumulative, so the
     * higher sequence drains a superset - the safe direction.
     */
    @Test
    void lookupReturnsHighestSequenceOnDuplicateMatches() {
        // given the same jar hash published at two sequences (identical artifact republished)
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0-SNAPSHOT", "H-same", "c1", 1000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0-SNAPSHOT", "H-other", "c2", 2000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0-SNAPSHOT", "H-same", "c3", 3000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

        // when looking up that hash
        LibraryPublish found = dataStore.lookupLibraryPublish(LIB, "H-same", null, null);

        // then the highest matching sequence is returned
        assertNotNull(found);
        assertEquals(3L, found.getPublishSeq());
    }

    /**
     * A lookup with no matching hash, no matching version (or nulls for both) returns null - the
     * "resolved build unknown to the ledger" signal the drain holds on.
     */
    @Test
    void lookupReturnsNullWhenNothingMatches() {
        // given one publish
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0", "H1", "c1", 1000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

        // when looking up unknown identities and null identities
        LibraryPublish unknown = dataStore.lookupLibraryPublish(LIB, "H-x", "9.9.9", null);
        LibraryPublish nulls = dataStore.lookupLibraryPublish(LIB, null, null, null);

        // then both lookups return null
        assertNull(unknown);
        assertNull(nulls);
    }

    /**
     * Deleting a tracked library cascades to its ledger rows, mirroring the existing cascade for
     * pending stamps.
     */
    @Test
    void deleteTrackedLibraryCascadesToLedger() {
        // given a tracked library with a ledger row
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistLibraryPublish(new LibraryPublish(LIB, "1.0.0", "H1", "c1", 1000L), Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        assertEquals(1, dataStore.readLibraryPublishes(LIB).size());

        // when the library is deleted
        dataStore.deleteTrackedLibrary(LIB);

        // then its ledger rows are gone
        assertTrue(dataStore.readLibraryPublishes(LIB).isEmpty());
    }

    /**
     * The two new {@code tia_library} columns round-trip through persist/read, including a null
     * {@code lastAppliedSeq} staying null (distinct from zero).
     */
    @Test
    void trackedLibraryLedgerFieldsRoundTrip() {
        // given a tracked library carrying the new ledger fields, and one leaving them unset
        TrackedLibrary withFields = new TrackedLibrary(LIB, "/projects/lib", null);
        withFields.setMappingBaselineCommit("baseline-commit-abc");
        withFields.setLastAppliedSeq(7L);
        dataStore.persistTrackedLibrary(withFields);
        dataStore.persistTrackedLibrary(new TrackedLibrary("com.example:bare", "/projects/bare", null));

        // when the libraries are read back
        Map<String, TrackedLibrary> tracked = dataStore.readTrackedLibraries();

        // then the fields round-trip, and unset fields come back null
        assertEquals("baseline-commit-abc", tracked.get(LIB).getMappingBaselineCommit());
        assertEquals(Long.valueOf(7L), tracked.get(LIB).getLastAppliedSeq());
        assertNull(tracked.get("com.example:bare").getMappingBaselineCommit());
        assertNull(tracked.get("com.example:bare").getLastAppliedSeq());
    }

    /**
     * A pending stamp's {@code publishSeq} round-trips through persist/read and keys the batch.
     */
    @Test
    void pendingStampPublishSeqRoundTrips() {
        // given a tracked library and two pending stamps at different publish seqs
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        dataStore.persistPendingLibraryImpactedMethods(new PendingLibraryImpactedMethod(
                LIB, "1.0.0", 3L, new HashSet<>(Arrays.asList(10))));
        dataStore.persistPendingLibraryImpactedMethods(new PendingLibraryImpactedMethod(
                LIB, "2.0.0", 4L, new HashSet<>(Arrays.asList(20))));

        // when the pending stamps are read back
        List<PendingLibraryImpactedMethod> pending = dataStore.readPendingLibraryImpactedMethods(LIB);

        // then each batch carries its publish seq
        assertEquals(2, pending.size());
        for (PendingLibraryImpactedMethod batch : pending) {
            if ("1.0.0".equals(batch.getStampVersion())) {
                assertEquals(3L, batch.getPublishSeq());
            } else {
                assertEquals(4L, batch.getPublishSeq());
            }
        }
    }

    /**
     * The all-libraries ledger read returns every library's rows ordered by library then
     * sequence - the reporting read behind the HTML publishes table.
     */
    @Test
    void readAllLibraryPublishesReturnsAllLibrariesInOrder() {
        // given two tracked libraries with publishes persisted out of library order
        dataStore.persistTrackedLibrary(new TrackedLibrary("com.example:b", "/projects/b", null));
        dataStore.persistTrackedLibrary(new TrackedLibrary("com.example:a", "/projects/a", null));
        dataStore.persistLibraryPublish(new LibraryPublish("com.example:b", "2.0.0", "HB", "c1", 1000L),
                Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        dataStore.persistLibraryPublish(new LibraryPublish("com.example:a", "1.0.0", "HA1", "c2", 2000L),
                Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());
        dataStore.persistLibraryPublish(new LibraryPublish("com.example:a", "1.1.0", "HA2", "c3", 3000L),
                Collections.emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

        // when the whole ledger is read
        List<LibraryPublish> all = dataStore.readAllLibraryPublishes();

        // then rows come back grouped by library, sequence ascending
        assertEquals(3, all.size());
        assertEquals("com.example:a", all.get(0).getGroupArtifact());
        assertEquals(1L, all.get(0).getPublishSeq());
        assertEquals(2L, all.get(1).getPublishSeq());
        assertEquals("com.example:b", all.get(2).getGroupArtifact());
    }

    /**
     * The targeted method-id read returns trackers for the requested ids only, omitting ids
     * with no tracked row - the reporting read behind the pending-methods table.
     */
    @Test
    void getMethodsTrackedForIdsReturnsOnlyRequestedTrackedMethods() {
        // given tracked methods 10 and 20 persisted via the core API
        org.tiatesting.core.model.TiaData tiaData = dataStore.getTiaData();
        tiaData.setCommitValue("seed");
        tiaData.setLastUpdated(java.time.Instant.now());
        Map<Integer, org.tiatesting.core.model.MethodImpactTracker> methods = new java.util.HashMap<>();
        methods.put(10, new org.tiatesting.core.model.MethodImpactTracker("com/example/A.m.()V", 2, 8));
        methods.put(20, new org.tiatesting.core.model.MethodImpactTracker("com/example/B.m.()V", 10, 20));
        tiaData.setMethodsTracked(methods);
        dataStore.persistCoreData(tiaData);
        dataStore.persistSourceMethods(methods);

        // when reading a mix of tracked and unknown ids
        Map<Integer, org.tiatesting.core.model.MethodImpactTracker> result =
                dataStore.getMethodsTrackedForIds(new HashSet<>(Arrays.asList(10, 999)));

        // then only the tracked id resolves, with its name and line range intact
        assertEquals(1, result.size());
        assertEquals("com/example/A.m.()V", result.get(10).getMethodName());
        assertEquals(2, result.get(10).getLineNumberStart());
        assertEquals(8, result.get(10).getLineNumberEnd());
    }

    /**
     * The followed line and the publish's source line round-trip through their tables.
     */
    @Test
    void sourceLineAndFollowedLineRoundTrip() {
        // given a tracked library following a line and a publish recorded on that line
        TrackedLibrary lib = new TrackedLibrary(LIB, "/projects/lib", "/projects/lib/src/main/java");
        lib.setFollowedLine("//depot/libraries/libA/src/main/java");
        dataStore.persistTrackedLibrary(lib);
        LibraryPublish publish = new LibraryPublish(LIB, "1.0", "H1", "c1", 1L);
        publish.setSourceLine("//depot/libraries/libA/src/main/java");

        // when both are persisted and read back
        dataStore.persistLibraryPublish(publish, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());
        TrackedLibrary readLib = dataStore.readTrackedLibraries().get(LIB);
        LibraryPublish readPublish = dataStore.readLibraryPublishes(LIB).get(0);

        // then the lines are intact
        assertEquals("//depot/libraries/libA/src/main/java", readLib.getFollowedLine());
        assertEquals("//depot/libraries/libA/src/main/java", readPublish.getSourceLine());
    }

    /**
     * Two lines published the same release version with no jar hash: the lookup returns the row
     * on the preferred line even though the other line's row has the higher sequence.
     */
    @Test
    void lookupPrefersTheRowOnThePreferredLine() {
        // given the same version published on line A (seq 1) and then line B (seq 2)
        dataStore.persistTrackedLibrary(new TrackedLibrary(LIB, "/projects/lib", null));
        persistPublishOnLine("1.2", "lineA");
        persistPublishOnLine("1.2", "lineB");

        // when the version is looked up preferring line A, and with no preference
        LibraryPublish preferred = dataStore.lookupLibraryPublish(LIB, null, "1.2", "lineA");
        LibraryPublish unpreferred = dataStore.lookupLibraryPublish(LIB, null, "1.2", null);

        // then the preferred line's row wins, and no preference keeps the highest sequence
        assertEquals(1L, preferred.getPublishSeq());
        assertEquals(2L, unpreferred.getPublishSeq());
    }

    /**
     * Persist a hashless publish of the given version on the given line.
     *
     * @param version the published version
     * @param line the source line to record
     */
    private void persistPublishOnLine(String version, String line) {
        LibraryPublish publish = new LibraryPublish(LIB, version, null, "c", 1L);
        publish.setSourceLine(line);
        dataStore.persistLibraryPublish(publish, Collections.<Integer>emptySet(),
                Collections.<PendingLibraryForcedSelection>emptyList());
    }
}
