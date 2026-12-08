package org.tiatesting.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tiatesting.core.persistence.DataStore;
import org.tiatesting.core.persistence.TiaPersistenceException;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the datastore a mojo opens creates the Tia DB only when {@code tiaUpdateDBMapping} is
 * on, so a build that doesn't update the mapping can run as a DB user with no DDL rights. See the
 * "Read-only DB user for local runs" chapter in {@code WIKI.md}.
 */
class AbstractTiaMojoDataStoreTest {

    @TempDir
    File tempDir;

    @Test
    void buildDataStoreDoesNotCreateTheDbWhenNotUpdatingTheMapping() throws Exception {
        // given a mojo over an empty embedded database, not updating the mapping
        HistoryMojo mojo = mojoOverEmptyDb(false);

        // when its datastore reads the Tia DB
        TiaPersistenceException thrown;
        try (DataStore dataStore = mojo.buildDataStore("main")) {
            thrown = assertThrows(TiaPersistenceException.class, dataStore::getTiaData);
        }

        // then the error says to run a mapping build first
        assertTrue(thrown.getMessage().contains("tiaUpdateDBMapping=true"));
    }

    @Test
    void buildDataStoreCreatesTheDbWhenUpdatingTheMapping() throws Exception {
        // given a mojo over an empty embedded database, updating the mapping
        HistoryMojo mojo = mojoOverEmptyDb(true);

        // when its datastore reads the Tia DB
        try (DataStore dataStore = mojo.buildDataStore("main")) {
            dataStore.getTiaData();

            // then the DB was created and holds no history yet
            assertTrue(dataStore.readTestRunHistory().isEmpty());
        }
    }

    /**
     * Build a mojo whose datastore is an embedded H2 database in this test's temp directory.
     *
     * @param updateDBMapping the mojo's {@code tiaUpdateDBMapping}
     * @return the configured mojo
     */
    private HistoryMojo mojoOverEmptyDb(final boolean updateDBMapping) {
        HistoryMojo mojo = new HistoryMojo();
        mojo.tiaDBFilePath = new File(tempDir, "db").getAbsolutePath();
        mojo.tiaDBUser = "tia";
        mojo.tiaDBPassword = "";
        mojo.tiaUpdateDBMapping = updateDBMapping;
        return mojo;
    }
}
