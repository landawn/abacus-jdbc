package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.DaoImplGeneratedKeyRegressionTest.KeyDao;
import com.landawn.abacus.jdbc.DaoImplUpsertRegressionTest.IdentityRow;

class DaoImplGeneratedKeyNamespaceTest extends TestBase {
    @ParameterizedTest
    @ValueSource(strings = { "", ";DATABASE_TO_UPPER=FALSE", ";DATABASE_TO_LOWER=TRUE" })
    void caseInsensitiveTableNamesCanBelongToDistinctQuotedSchemas(final String fold) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:key_schema_" + UUID.randomUUID() + ";CASE_INSENSITIVE_IDENTIFIERS=TRUE" + fold);
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA \"Billing\"");
            stmt.execute("CREATE SCHEMA \"BILLING\"");
            stmt.execute("CREATE TABLE \"Billing\".identity_row(id BIGINT GENERATED ALWAYS AS IDENTITY(START WITH 10) PRIMARY KEY, name VARCHAR)");
            stmt.execute("CREATE TABLE \"BILLING\".identity_row(log_id BIGINT GENERATED ALWAYS AS IDENTITY(START WITH 20) PRIMARY KEY, "
                    + "id BIGINT DEFAULT 99, name VARCHAR)");

            final KeyDao dao = JdbcUtil.createDao(KeyDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName("\"Billing\".identity_row").build());
            final Long own = dao.dynamic("\"Billing\".identity_row", "own");
            final Long other = dao.dynamic("\"BILLING\".identity_row", "other");
            try (ResultSet rows = stmt.executeQuery("SELECT a.id, b.log_id, b.id FROM \"Billing\".identity_row a CROSS JOIN \"BILLING\".identity_row b")) {
                assertTrue(rows.next());
                assertEquals(10L, rows.getLong(1));
                assertEquals(20L, rows.getLong(2));
                assertEquals(99L, rows.getLong(3));
            }
            assertEquals(10L, own);
            assertEquals(20L, other);
        }
    }

    @Test
    void uppercasingTableNamesKeepsDottedAndUndottedCapitalISeparate() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:key_dot_" + UUID.randomUUID() + ";CASE_INSENSITIVE_IDENTIFIERS=TRUE");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE \"LineItem\"(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            stmt.execute("CREATE TABLE \"L\u0130neItem\"(log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, id BIGINT DEFAULT 99, name VARCHAR)");
            final KeyDao dao = JdbcUtil.createDao(KeyDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName("\"LineItem\"").build());

            assertEquals(1L, dao.dynamic("\"L\u0130neItem\"", "other"));
        }
    }

    @Test
    void caseInsensitiveTableLookupCanExpandQuotedLetters() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:key_quote_" + UUID.randomUUID() + ";CASE_INSENSITIVE_IDENTIFIERS=TRUE");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE STRASSE(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            final KeyDao dao = JdbcUtil.createDao(KeyDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName("STRASSE").build());
            final IdentityRow row = new IdentityRow();
            row.setName("own");
            assertEquals(1L, dao.copyTo("\"Stra\u00dfe\"", row));
            assertEquals(1L, row.getId());
        }
    }

    @Test
    void catalogCaseIsIndependentOfSchemaAndTableCase() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        final String catalog = "Mixed" + UUID.randomUUID().toString().replace("-", "");
        ds.setURL("jdbc:h2:mem:" + catalog + ";DATABASE_TO_UPPER=FALSE");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE identity_row(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            final KeyDao dao = JdbcUtil.createDao(KeyDao.class, ds);
            final IdentityRow row = new IdentityRow();
            row.setName("own");
            final String destination = "\"" + catalog.toUpperCase(Locale.ROOT) + "\".PUBLIC.identity_row";
            assertEquals(1L, dao.copyTo(destination, row));
            assertEquals(1L, row.getId());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { ";DATABASE_TO_UPPER=FALSE", ";DATABASE_TO_LOWER=TRUE" })
    void catalogCaseVariantFindsQuotedTableMetadataAndGeneratedId(final String settings) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        final String catalog = "Mixed" + UUID.randomUUID().toString().replace("-", "");
        ds.setURL("jdbc:h2:mem:" + catalog + settings);
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(
                    "CREATE TABLE \"Audit Log\"(log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, name VARCHAR)");
            final String destination = "\"" + catalog.toUpperCase(Locale.ROOT) + "\"." + conn.getSchema() + ".\"Audit Log\"";
            final KeyDao dao = JdbcUtil.createDao(KeyDao.class, ds);

            // The driver returns both log_id and created when no key column is requested.
            assertEquals(1L, dao.dynamic(destination, "other"));
            assertTrue(JdbcUtil.tableExists(conn, destination));
            assertEquals(List.of("log_id", "created", "name"), JdbcUtil.getColumnNames(conn, destination));
        }
    }

    @Test
    void unquotedTableNamesCanExpandWhenFolded() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:key_fold_" + UUID.randomUUID());
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE STRASSE(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            final KeyDao dao = JdbcUtil.createDao(KeyDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName("STRASSE").build());
            final IdentityRow row = new IdentityRow();
            row.setName("own");
            assertEquals(1L, dao.copyTo("stra\u00dfe", row));
            assertEquals(1L, row.getId());
        }
    }
}
