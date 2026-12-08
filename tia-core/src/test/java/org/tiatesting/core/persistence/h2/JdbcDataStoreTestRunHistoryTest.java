package org.tiatesting.core.persistence.h2;

import org.tiatesting.core.model.RunOrigin;
import org.tiatesting.core.persistence.BranchSchema;
import org.tiatesting.core.persistence.JdbcDataStore;
import org.tiatesting.core.persistence.dialect.H2Dialect;
import org.tiatesting.core.persistence.connection.H2ConnectionProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tiatesting.core.model.TestRunHistoryEntry;
import org.tiatesting.core.model.SelectionMode;
import org.tiatesting.core.model.TestRunSelectionDetails;
import org.tiatesting.core.model.TestRunTrigger;
import org.tiatesting.core.model.TiaData;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-trip tests for the {@code tia_test_run_history} read/write path in {@link JdbcDataStore}.
 * Uses a temp-directory H2 database per test for isolation.
 */
class JdbcDataStoreTestRunHistoryTest {

    private JdbcDataStore dataStore;
    private H2ConnectionSettings settings;
    private File tempDir;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = File.createTempFile("tia-test-", "");
        tempDir.delete();
        tempDir.mkdirs();
        settings = H2ConnectionSettings.embedded(tempDir.getAbsolutePath());
        dataStore = new JdbcDataStore(new H2Dialect(), new H2ConnectionProvider(settings), BranchSchema.schemaName("test", null), true);
        // force schema creation
        dataStore.getTiaData();
    }

    @AfterEach
    void tearDown() {
        if (tempDir != null && tempDir.exists()) {
            for (File f : tempDir.listFiles()) {
                f.delete();
            }
            tempDir.delete();
        }
    }

    /**
     * A history row's selection mode round-trips through the store.
     */
    @Test
    void theSelectionModeRoundTrips() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.create(
                "main", "abc123", String.valueOf(1_700_000_000_000L), false, 1_700_000_000_000L, 10, 0, 0, 5_000L, 5_000L, true, 0L, 0,
                RunOrigin.of(RunOrigin.SOURCE_LOCAL, null),
                TestRunSelectionDetails.forFullRun(SelectionMode.RESEED));

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertEquals(SelectionMode.RESEED, result.get(0).getSelectionMode());
    }

    /**
     * A row recorded with no selection breakdown reads back with no mode rather than SELECTIVE.
     */
    @Test
    void aRowWithNoRecordedBreakdownReadsBackNoMode() {
        // given - no selection breakdown, so no mode was recorded
        TestRunHistoryEntry entry = TestRunHistoryEntry.create(
                "main", "abc123", String.valueOf(1_700_000_000_000L), false, 1_700_000_000_000L, 10, 2, 1, 5_000L, 5_000L, true, 4_000L, 80,
                RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertNull(result.get(0).getSelectionMode());
    }

    @Test
    void persistAndReadReturnsRow() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.create(
                "main", "abc123", String.valueOf(1_700_000_000_000L), false, 1_700_000_000_000L,
                10, 2, 1, 5_000L, 5_000L, true, 4_000L, 80, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertEquals(1, result.size());
        TestRunHistoryEntry round = result.get(0);
        assertEquals(entry.getId(), round.getId());
        assertEquals(1_700_000_000_000L, round.getRunTimestampMs());
        assertEquals("main", round.getBranch());
        assertEquals("abc123", round.getCommit());
        assertEquals(10, round.getNumSuitesRan());
        assertEquals(2, round.getNumSuitesIgnored());
        assertEquals(1, round.getNumSuitesFailed());
        assertEquals(5_000L, round.getDurationMs());
        assertTrue(round.isUpdatedDbMapping());
        assertEquals(4_000L, round.getTimeSavingsMs());
        assertEquals(80, round.getSavingsPercent());
    }

    /**
     * Verify the three distributed-only history columns round-trip: a build-level row written by a
     * distributed run's sealer carries the run id it sealed, the wall-clock duration (the slowest
     * group) and the group count, alongside the serial-equivalent duration in the existing
     * {@code duration_ms} column.
     */
    @Test
    void persistAndReadRoundTripsTheDistributedColumns() {
        // given
        TestRunHistoryEntry entry = new TestRunHistoryEntry(
                "dist-id", 1_700_000_000_000L, "main", "abc123",
                10, 2, 1, 5_000L, true, 4_000L, 80, 4_000L, 80,
                "ci-run-42", 1_800L, 4, 4, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null),
                null, null, null, null, null, null, false, null);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertEquals(1, result.size());
        TestRunHistoryEntry round = result.get(0);
        assertEquals("ci-run-42", round.getRunId());
        assertEquals(Long.valueOf(1_800L), round.getWallClockMs());
        assertEquals(Integer.valueOf(4), round.getGroupCount());
        assertEquals(5_000L, round.getDurationMs());
    }

    /**
     * Verify a non-distributed run's history row is unchanged by the new columns: all three read
     * back null rather than as zeros, so reporting can tell "this run was not distributed" from
     * "this run was distributed across zero groups in zero milliseconds".
     */
    @Test
    void nonDistributedRunLeavesTheDistributedColumnsNull() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.create(
                "main", "abc123", String.valueOf(1_700_000_000_000L), false, 1_700_000_000_000L,
                10, 2, 1, 5_000L, 5_000L, true, 4_000L, 80, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertEquals(1, result.size());
        TestRunHistoryEntry round = result.get(0);
        assertNull(round.getRunId());
        // a single-host row records its real elapsed time, here the duration it was built with
        assertEquals(Long.valueOf(round.getDurationMs()), round.getWallClockMs());
        assertNull(round.getGroupCount());
    }

    @Test
    void readReturnsEmptyListWhenNothingPersisted() {
        // given a fresh DB with the table provisioned but no inserts

        // when
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void multipleEntriesReturnedMostRecentFirst() {
        // given three runs at distinct timestamps, inserted out of order
        TestRunHistoryEntry oldest = TestRunHistoryEntry.create("main", "c1", String.valueOf(1_000L), false, 1_000L, 1, 0, 0, 10L, 10L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);
        TestRunHistoryEntry newest = TestRunHistoryEntry.create("main", "c3", String.valueOf(3_000L), false, 3_000L, 3, 0, 0, 30L, 30L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);
        TestRunHistoryEntry middle = TestRunHistoryEntry.create("main", "c2", String.valueOf(2_000L), false, 2_000L, 2, 0, 0, 20L, 20L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);

        // when
        dataStore.persistTestRunHistoryEntry(middle);
        dataStore.persistTestRunHistoryEntry(oldest);
        dataStore.persistTestRunHistoryEntry(newest);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then - ORDER BY run_timestamp DESC
        assertEquals(3, result.size());
        assertEquals(newest.getId(), result.get(0).getId());
        assertEquals(middle.getId(), result.get(1).getId());
        assertEquals(oldest.getId(), result.get(2).getId());
    }

    @Test
    void persistSameLogicalRunTwiceIsIdempotent() {
        // given two persists of the same (branch, commit, timestamp) triple
        TestRunHistoryEntry first = TestRunHistoryEntry.create("main", "abc", String.valueOf(5_000L), false, 5_000L, 5, 0, 0, 50L, 50L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);
        TestRunHistoryEntry secondWithDifferentCounts = TestRunHistoryEntry.create(
                "main", "abc", String.valueOf(5_000L), false, 5_000L, 99, 99, 99, 999L, 999L, false, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);

        // when
        dataStore.persistTestRunHistoryEntry(first);
        dataStore.persistTestRunHistoryEntry(secondWithDifferentCounts);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then - MERGE on the deterministic id keeps a single row; the second persist's values win.
        assertEquals(1, result.size());
        assertEquals(99, result.get(0).getNumSuitesRan());
        assertEquals(999L, result.get(0).getDurationMs());
    }

    @Test
    void tiaDataLoadIncludesTestRunHistory() {
        // given a persisted entry
        TestRunHistoryEntry entry = TestRunHistoryEntry.create("main", "abc", String.valueOf(1L), false, 1L, 1, 0, 0, 1L, 1L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);
        dataStore.persistTestRunHistoryEntry(entry);

        // when
        TiaData reloaded = dataStore.getTiaData();

        // then the history list on TiaData reflects the persisted row
        assertNotNull(reloaded.getTestRunHistory());
        assertEquals(1, reloaded.getTestRunHistory().size());
        assertEquals(entry.getId(), reloaded.getTestRunHistory().get(0).getId());
    }

    /**
     * The run-origin columns round-trip: the source and the host the run reported are what come
     * back, so the history table can be split by origin.
     */
    @Test
    void persistAndReadRoundTripsTheRunOriginColumns() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.create(
                "main", "abc123", String.valueOf(1_700_000_000_000L), false, 1_700_000_000_000L,
                10, 2, 1, 5_000L, 5_000L, false, 4_000L, 80,
                RunOrigin.of(RunOrigin.SOURCE_LOCAL, "dev-laptop-7"), null);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertEquals(1, result.size());
        RunOrigin round = result.get(0).getRunOrigin();
        assertEquals(RunOrigin.SOURCE_LOCAL, round.getRunSource());
        assertEquals("dev-laptop-7", round.getHostName());
    }

    /**
     * An unresolved host is stored as SQL NULL, not as a placeholder string. Every run that could
     * not name its machine would otherwise appear to share one called "unknown", and grouping the
     * history by host - the reason the column exists - would silently merge them.
     */
    @Test
    void anUnresolvedHostReadsBackNull() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.create(
                "main", "abc123", String.valueOf(1_700_000_000_000L), false, 1_700_000_000_000L,
                10, 2, 1, 5_000L, 5_000L, false, 4_000L, 80, RunOrigin.of(RunOrigin.SOURCE_LOCAL, null), null);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        RunOrigin round = result.get(0).getRunOrigin();
        assertEquals(RunOrigin.SOURCE_LOCAL, round.getRunSource());
        assertNull(round.getHostName());
    }

    /**
     * A distributed build records its source but no host, since no single machine ran it.
     */
    @Test
    void aDistributedRunStoresItsSourceWithoutAHost() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.createForDistributedRun(
                "main", "abc123", "ci-run-42", 1_700_000_000_000L,
                10, 2, 1, 5_000L, true, 4_000L, 80, 700L, 28, 1_800L, 4, 4,
                RunOrigin.of(RunOrigin.SOURCE_CI, null), null, false);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        RunOrigin round = result.get(0).getRunOrigin();
        assertEquals(RunOrigin.SOURCE_CI, round.getRunSource());
        assertNull(round.getHostName(),
                "a distributed build must not be attributed to a single host");
    }

    /**
     * A distributed build's wall-clock savings and the groups available they were measured against
     * round-trip alongside the serial savings, each kept distinct from the other.
     */
    @Test
    void aDistributedRunRoundTripsItsWallClockSavingsAndGroupsAvailable() {
        // given - one group used out of six available
        TestRunHistoryEntry entry = TestRunHistoryEntry.createForDistributedRun(
                "main", "abc123", "ci-run-43", 1_700_000_000_000L,
                10, 2, 0, 120_000L, true, 3_480_000L, 97, 480_000L, 80, 120_000L, 1, 6,
                RunOrigin.of(RunOrigin.SOURCE_CI, null), null, false);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        TestRunHistoryEntry read = dataStore.readTestRunHistory().get(0);

        // then
        assertEquals(3_480_000L, read.getTimeSavingsMs());
        assertEquals(97, read.getSavingsPercent());
        assertEquals(480_000L, read.getWallClockSavingsMs());
        assertEquals(80, read.getWallClockSavingsPercent());
        assertEquals(Integer.valueOf(1), read.getGroupCount());
        assertEquals(Integer.valueOf(6), read.getGroupsAvailable());
    }

    /**
     * A single-host run stores its serial savings as its wall-clock savings - one machine means the
     * two are the same - and no groups available.
     */
    @Test
    void aSingleHostRunStoresItsSerialSavingsAsItsWallClockSavings() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.create("main", "abc123", String.valueOf(1_700_000_000_000L), false,
                1_700_000_000_000L, 10, 2, 1, 5_000L, 5_000L, true, 4_000L, 44,
                RunOrigin.of(RunOrigin.SOURCE_LOCAL, "laptop"), null);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        TestRunHistoryEntry read = dataStore.readTestRunHistory().get(0);

        // then
        assertEquals(4_000L, read.getWallClockSavingsMs());
        assertEquals(44, read.getWallClockSavingsPercent());
        assertNull(read.getGroupsAvailable());
    }

    /**
     * The rerun flag round-trips: a row recorded for a retry of failed tests reads back as a rerun.
     */
    @Test
    void persistAndReadRoundTripsTheRerunFlag() {
        // given
        TestRunHistoryEntry rerun = TestRunHistoryEntry.create(
                "main", "abc123", String.valueOf(1_700_000_000_000L), true, 1_700_000_000_000L, 1, 9, 0, 4_000L, 4_000L, true, 0L, 0,
                RunOrigin.of(RunOrigin.SOURCE_CI, "build-agent-3"), null);

        // when
        dataStore.persistTestRunHistoryEntry(rerun);
        List<TestRunHistoryEntry> result = dataStore.readTestRunHistory();

        // then
        assertEquals(1, result.size());
        assertTrue(result.get(0).isRerun());
    }

    /**
     * The selection-breakdown counters and the per-trigger rows both round-trip: the five
     * {@code TestRunHistoryEntry} counters read back what was persisted, and the triggers persisted
     * separately via {@link JdbcDataStore#persistTestRunTriggers} come back ordered by suite count
     * descending.
     */
    @Test
    void roundTripsCountersAndTriggers() {
        // given
        TestRunSelectionDetails details = new TestRunSelectionDetails(Arrays.asList(
                new TestRunTrigger(TestRunTrigger.Type.SOURCE_METHOD, "Foo.save", null, 519),
                new TestRunTrigger(TestRunTrigger.Type.STATIC_RULE, "MDP", null, 1009)),
                1, 2, 6, 3, 4, 5, SelectionMode.SELECTIVE);
        TestRunHistoryEntry entry = TestRunHistoryEntry.create("main", "c1", String.valueOf(1000L), false, 1000L,
                10, 20, 0, 5000L, 5000L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, "host"), details);

        // when
        dataStore.persistTestRunHistoryEntry(entry);
        dataStore.persistTestRunTriggers(entry.getId(), details.getTriggers());
        TestRunHistoryEntry read = dataStore.readTestRunHistory().get(0);
        List<TestRunTrigger> triggers = dataStore.readTestRunTriggers(entry.getId());

        // then
        assertEquals(Integer.valueOf(1), read.getNumModifiedTestFiles());
        assertEquals(Integer.valueOf(2), read.getNumNewTestFiles());
        assertEquals(Integer.valueOf(3), read.getNumPreviouslyFailed());
        assertEquals(Integer.valueOf(4), read.getNumUnsealedMapping());
        assertEquals(Integer.valueOf(5), read.getNumPendingLibrary());
        assertEquals(Integer.valueOf(6), read.getNumTestSupportDependants());
        assertEquals(2, triggers.size());
        assertEquals("MDP", triggers.get(0).getName(), "1009 first (ORDER BY test_count DESC)");
    }

    /**
     * Re-persisting the same triggers for a history row is idempotent: the delete-then-insert
     * leaves exactly one row per trigger rather than accumulating duplicates on each call.
     */
    @Test
    void rePersistTriggersIsIdempotent() {
        // given
        TestRunHistoryEntry entry = TestRunHistoryEntry.create("main", "c1", String.valueOf(1000L), false, 1000L,
                1, 0, 0, 1L, 1L, true, 0L, 0, RunOrigin.of(RunOrigin.SOURCE_LOCAL, "host"),
                TestRunSelectionDetails.empty());
        dataStore.persistTestRunHistoryEntry(entry);
        List<TestRunTrigger> triggers = Collections.singletonList(
                new TestRunTrigger(TestRunTrigger.Type.STATIC_RULE, "R", null, 7));

        // when
        dataStore.persistTestRunTriggers(entry.getId(), triggers);
        dataStore.persistTestRunTriggers(entry.getId(), triggers);

        // then
        assertEquals(1, dataStore.readTestRunTriggers(entry.getId()).size());
    }
}
