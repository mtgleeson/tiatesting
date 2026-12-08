package org.tiatesting.core.persistence.dialect;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

class H2DialectTest {

    @Test
    void identityColumnMatchesH2() {
        // given
        H2Dialect dialect = new H2Dialect();
        // when
        String ddl = dialect.identityColumnDefinition();
        // then
        assertEquals("BIGINT AUTO_INCREMENT PRIMARY KEY", ddl);
    }

    @Test
    void upsertUsesMergeIntoWithKey() {
        // given
        H2Dialect dialect = new H2Dialect();
        // when
        String sql = dialect.upsert("tia_test_suite",
                Arrays.asList("name", "num_runs"), Arrays.asList("name"));
        // then
        assertEquals("MERGE INTO tia_test_suite (name, num_runs) KEY(name) VALUES (?, ?)", sql);
    }

    @Test
    void idIsH2() {
        // given / when / then
        assertEquals("h2", new H2Dialect().id());
    }

    @Test
    void clearTableTransactionallySqlUsesDeleteFrom() {
        // given
        H2Dialect dialect = new H2Dialect();

        // when
        String sql = dialect.clearTableTransactionallySql("tia_source_method");

        // then
        assertEquals("DELETE FROM tia_source_method", sql);
    }

    @Test
    void schemaSql() {
        // given
        H2Dialect d = new H2Dialect();
        // when / then
        assertEquals("CREATE SCHEMA IF NOT EXISTS \"tia_main\"", d.createSchemaIfNotExistsSql("tia_main"));
        assertEquals("SET SCHEMA \"tia_main\"", d.selectSchemaSql("tia_main"));
    }

    /**
     * Verifies that H2Dialect returns BLOB as the binary column type for variable-length binary
     * storage. H2 has BLOB (and VARBINARY) but Postgres has only BYTEA, so the dialect seam is
     * needed to abstract the difference.
     */
    @Test
    void shouldUseBlobForBinaryColumns() {
        // given
        H2Dialect dialect = new H2Dialect();

        // when
        String type = dialect.binaryColumnType();

        // then
        assertEquals("BLOB", type);
    }

    /**
     * Verifies H2 copies no grants onto a new schema: it has no per-role access for a restricted
     * user to need, so the default of the dialect seam applies and no connection is touched.
     *
     * @throws Exception never, the default reads nothing
     */
    @Test
    void shouldBuildNoSiblingSchemaGrants() throws Exception {
        // given
        H2Dialect dialect = new H2Dialect();

        // when
        java.util.List<String> grants = dialect.siblingSchemaGrantStatements(null, "tia_main", "tia_");

        // then
        assertTrue(grants.isEmpty());
    }
}
