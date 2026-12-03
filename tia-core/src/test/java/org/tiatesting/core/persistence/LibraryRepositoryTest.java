package org.tiatesting.core.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tiatesting.core.model.LibraryPublish;
import org.tiatesting.core.model.PendingLibraryForcedSelection;
import org.tiatesting.core.model.TrackedLibrary;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises {@link LibraryRepository} directly, without the {@link JdbcDataStore} facade.
 */
class LibraryRepositoryTest {

    @Test
    void readsNoLibrariesBeforeTheLibraryTableExists(@TempDir Path dir) {
        try (H2RepositoryFixture db = new H2RepositoryFixture(dir)) {
            // given a library repository over a database with no Tia tables
            LibraryRepository repository = new LibraryRepository(db.dialect, db.connections, db.schemaManager);

            // when the tracked libraries are read
            Map<String, TrackedLibrary> libraries = repository.readTrackedLibraries();

            // then the missing table reads as no libraries rather than failing
            assertTrue(libraries.isEmpty());
        }
    }

    @Test
    void persistsReadsAndDeletesATrackedLibrary(@TempDir Path dir) {
        try (H2RepositoryFixture db = new H2RepositoryFixture(dir).withSchema()) {
            // given a library repository holding one tracked library
            LibraryRepository repository = new LibraryRepository(db.dialect, db.connections, db.schemaManager);
            repository.persistTrackedLibrary(new TrackedLibrary("com.acme:widget", "/projects/widget", "src/main/java"));

            // when it is read back, then deleted and read again
            Map<String, TrackedLibrary> beforeDelete = repository.readTrackedLibraries();
            repository.deleteTrackedLibrary("com.acme:widget");
            Map<String, TrackedLibrary> afterDelete = repository.readTrackedLibraries();

            // then the library round-trips and is gone after the delete
            assertEquals("/projects/widget", beforeDelete.get("com.acme:widget").getProjectDir());
            assertTrue(afterDelete.isEmpty());
        }
    }

    /**
     * Deleting a publish's pending stamp clears that publish's stamp baseline, so a later line
     * switch cannot mistake the missing rows for an empty stamp; other publishes keep theirs.
     *
     * @param dir the database directory
     */
    @Test
    void deletingAPendingStampClearsThatPublishsStampBaseline(@TempDir Path dir) {
        try (H2RepositoryFixture db = new H2RepositoryFixture(dir).withSchema()) {
            // given
            LibraryRepository repository = new LibraryRepository(db.dialect, db.connections, db.schemaManager);
            repository.persistTrackedLibrary(new TrackedLibrary("com.acme:widget", "/projects/widget", "src/main/java"));
            long first = repository.persistLibraryPublish(publishMeasuredFrom("1.4.1", "c141", "c140"),
                    Collections.singleton(7), Collections.<PendingLibraryForcedSelection>emptyList());
            repository.persistLibraryPublish(publishMeasuredFrom("1.4.2", "c142", "c140"),
                    Collections.singleton(8), Collections.<PendingLibraryForcedSelection>emptyList());

            // when
            repository.deletePendingLibraryImpactedMethods("com.acme:widget", first);

            // then
            List<LibraryPublish> ledger = repository.readLibraryPublishes("com.acme:widget");
            assertNull(ledger.get(0).getStampBaselineCommit());
            assertEquals("c140", ledger.get(1).getStampBaselineCommit());
        }
    }

    /**
     * A ledger row's module root is stored and read back, and a row without one reads as null.
     *
     * @param dir the database directory
     */
    @Test
    void publishModuleRootRoundTrips(@TempDir Path dir) {
        try (H2RepositoryFixture db = new H2RepositoryFixture(dir).withSchema()) {
            // given
            LibraryRepository repository = new LibraryRepository(db.dialect, db.connections, db.schemaManager);
            repository.persistTrackedLibrary(new TrackedLibrary("com.acme:widget", "/projects/widget", "src/main/java"));
            LibraryPublish withRoot = new LibraryPublish("com.acme:widget", "1.4.1", null, "c141", 1L);
            withRoot.setModuleRoot("//libs/widget/releases/1.4.1/widget-core");

            // when
            repository.persistLibraryPublish(withRoot, Collections.<Integer>emptySet(),
                    Collections.<PendingLibraryForcedSelection>emptyList());
            repository.persistLibraryPublish(new LibraryPublish("com.acme:widget", "1.4.2", null, "c142", 2L),
                    Collections.<Integer>emptySet(), Collections.<PendingLibraryForcedSelection>emptyList());

            // then
            List<LibraryPublish> ledger = repository.readLibraryPublishes("com.acme:widget");
            assertEquals("//libs/widget/releases/1.4.1/widget-core", ledger.get(0).getModuleRoot());
            assertNull(ledger.get(1).getModuleRoot());
        }
    }

    /**
     * Build a ledger row whose stamp is complete against a baseline.
     *
     * @param version the published version
     * @param commit the publish commit
     * @param stampBaseline the baseline the stamp was measured from
     * @return the publish
     */
    private static LibraryPublish publishMeasuredFrom(String version, String commit, String stampBaseline) {
        LibraryPublish publish = new LibraryPublish("com.acme:widget", version, null, commit, 1L);
        publish.setStampBaselineCommit(stampBaseline);
        return publish;
    }
}
