package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.AccessFieldByMethod;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.jdbc.DaoImplJoinRoutingTest.Row;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ExceptionUtil;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.u.Optional;

/**
 * Generated-key metadata resolution, optional/plain/batch key assignment, enclosing ID snapshot and rollback
 * restoration, identifier namespace handling, and cross-table key behavior in {@link DaoImpl}.
 */
class DaoImplGeneratedKeyTest extends TestBase {

    // ---- Shared fixtures ----

    @Table("identity_row")
    public static class IdentityRow {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Table("nullable_row")
    public static class NullableRow {
        @Id
        private Long tenantId;
        @Id
        private Long rowId;
        private String matchKey;
        private String payload;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getRowId() {
            return rowId;
        }

        public void setRowId(final Long rowId) {
            this.rowId = rowId;
        }

        public String getMatchKey() {
            return matchKey;
        }

        public void setMatchKey(final String matchKey) {
            this.matchKey = matchKey;
        }

        public String getPayload() {
            return payload;
        }

        public void setPayload(final String payload) {
            this.payload = payload;
        }
    }

    // ---- Metadata resolution for generated-key probes ----

    public interface InsertDao extends CrudDao<Record, Long, InsertDao> {
        @Query("INSERT INTO {target} (name) VALUES (?)")
        long write(@SqlFragment("target") String target, String name) throws SQLException;

        @Query("INSERT INTO audit (name) VALUES (:name)")
        void audit(Record original) throws SQLException;

        @Query("INSERT {clause}")
        long writeClause(@SqlFragment("clause") String clause) throws SQLException;

        @Query("INSERT {target} (name) VALUES (?)")
        long writeWithoutInto(@SqlFragment("target") String target, String name) throws SQLException;
    }

    @Nested
    class MetadataResolutionTests extends DaoImplAnnotatedQueryTestSupport {
        private final ResultSet primaryKeys = mock(ResultSet.class);
        private final ResultSet columnInfo = mock(ResultSet.class);
        private InsertDao dao;

        @BeforeEach
        void setUpInsert() throws SQLException {
            dao = create(InsertDao.class);
            when(connection.prepareStatement(anyString(), any(String[].class))).thenReturn(statement);
            when(connection.prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS))).thenReturn(statement);
            when(statement.executeUpdate()).thenReturn(1);
            when(statement.getGeneratedKeys()).thenReturn(rows);
            when(rows.next()).thenReturn(true, false);
            when(rows.getObject(1)).thenReturn(57L);
        }

        @ParameterizedTest
        @CsvSource({ "YES, NO, YES, generated_id", "NO, YES, NO, generated_id", "NO, NO, YES, checksum" })
        void suppliedPrimaryKey_selectsTheOnlyIdentityOrComputedColumn(final String identity, final String computed, final String checksum,
                final String expected) throws SQLException {
            primaryKey("code");
            when(database.getColumns(null, null, "audit", null)).thenReturn(columnInfo);
            when(columnInfo.next()).thenReturn(true, true, true, false);
            when(columnInfo.getString("TABLE_NAME")).thenReturn("audit");
            when(columnInfo.getString("COLUMN_NAME")).thenReturn("code", "generated_id", "checksum");
            when(columnInfo.getString("IS_AUTOINCREMENT")).thenReturn("NO", identity, "NO");
            when(columnInfo.getString("IS_GENERATEDCOLUMN")).thenReturn("NO", computed, checksum);

            assertEquals(57L, dao.write("audit", "entry"));

            verify(connection).prepareStatement(anyString(), eq(new String[] { expected }));
            verify(primaryKeys).close();
            verify(columnInfo).close();
            verify(rows).close();
            verify(statement).close();
            verify(connection).close();
        }

        @Test
        void qualifiedTarget_usesStoredSpellingAndEscapesSchemaAndTableWildcards() throws SQLException {
            when(database.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(database.storesUpperCaseIdentifiers()).thenReturn(true);
            when(database.getSearchStringEscape()).thenReturn("!");
            when(database.getPrimaryKeys(null, "LOG_SCHEMA", "AUDIT_LOG")).thenReturn(primaryKeys);
            when(primaryKeys.next()).thenReturn(true, false);
            when(primaryKeys.getString("COLUMN_NAME")).thenReturn("Id");
            when(primaryKeys.getString("TABLE_CAT")).thenReturn("catalog");
            when(primaryKeys.getString("TABLE_SCHEM")).thenReturn("Log_Schema");
            when(primaryKeys.getString("TABLE_NAME")).thenReturn("Audit_Log");
            when(database.getColumns("catalog", "Log!_Schema", "Audit!_Log", null)).thenReturn(columnInfo);
            when(columnInfo.next()).thenReturn(true, true, true, true, false);
            when(columnInfo.getString("TABLE_NAME")).thenReturn("AuditXLog", "Audit_Log", "Audit_Log", "Audit_Log");
            when(columnInfo.getString("TABLE_CAT")).thenReturn("catalog", "other", "catalog", "catalog");
            when(columnInfo.getString("TABLE_SCHEM")).thenReturn("Log_Schema", "Log_Schema", "other", "Log_Schema");
            when(columnInfo.getString("COLUMN_NAME")).thenReturn("Id");
            when(columnInfo.getString("IS_AUTOINCREMENT")).thenReturn("YES");

            assertEquals(57L, dao.write("log_schema.audit_log", "entry"));

            verify(connection).prepareStatement(anyString(), eq(new String[] { "Id" }));
            verify(columnInfo).close();
            verify(primaryKeys).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "unsupported", "abstract", "feature", "no cursor", "unknown schema" })
        void unavailablePrimaryKeys_usesASingleUnambiguousDriverKey(final String cause) throws SQLException {
            switch (cause) {
                case "unsupported" -> when(database.getPrimaryKeys(null, null, "audit")).thenThrow(new UnsupportedOperationException());
                case "abstract" -> when(database.getPrimaryKeys(null, null, "audit")).thenThrow(new AbstractMethodError());
                case "feature" -> when(database.getPrimaryKeys(null, null, "audit")).thenThrow(new SQLFeatureNotSupportedException());
                case "no cursor" -> when(database.getPrimaryKeys(null, null, "audit")).thenReturn(null);
                case "unknown schema" -> when(database.supportsSchemasInTableDefinitions()).thenReturn(true);
                default -> throw new AssertionError(cause);
            }

            assertEquals(57L, dao.write("audit", "entry"));

            verify(connection).prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS));
            verify(database, never()).getColumns(any(), any(), any(), any());
        }

        @Test
        void primaryKeyLookupFailure_preservesTheDriverExceptionAndSkipsTheWrite() throws SQLException {
            final SQLException failure = new SQLException("metadata connection lost", "08006");
            when(database.getPrimaryKeys(null, null, "audit")).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> dao.write("audit", "entry")));
            verifyNoInteractions(statement);
            verify(connection).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "missing", "composite", "conflicting" })
        void inconsistentPrimaryKeys_stopBeforePreparingAnInsert(final String problem) throws SQLException {
            primaryKey("code");
            when(primaryKeys.next()).thenReturn(true, true, false);
            final String expected = switch (problem) {
                case "missing" -> {
                    when(primaryKeys.getString("COLUMN_NAME")).thenReturn("");
                    yield "Missing primary-key column";
                }
                case "composite" -> {
                    when(primaryKeys.getString("COLUMN_NAME")).thenReturn("code", "version");
                    yield "composite primary key";
                }
                case "conflicting" -> {
                    when(primaryKeys.getString("TABLE_SCHEM")).thenReturn("one", "two");
                    yield "Conflicting primary-key tables";
                }
                default -> throw new AssertionError(problem);
            };

            final SQLException failure = assertThrows(SQLException.class, () -> dao.write("audit", "entry"));
            assertTrue(failure.getMessage().contains(expected), failure::getMessage);
            verify(primaryKeys).close();
            verifyNoInteractions(statement);
            verify(connection).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "null", "error", "ambiguous", "missing flags" })
        void unavailableOrAmbiguousGenerationFlags_requireExplicitColumnsBeforeWriting(final String problem) throws SQLException {
            primaryKey("code");
            final SQLException driverFailure = new SQLException("permission denied");
            if ("error".equals(problem)) {
                when(database.getColumns(null, null, "audit", null)).thenThrow(driverFailure);
            } else if (!"null".equals(problem)) {
                when(database.getColumns(null, null, "audit", null)).thenReturn(columnInfo);
                when(columnInfo.next()).thenReturn(true, true, true, false);
                when(columnInfo.getString("TABLE_NAME")).thenReturn("audit");
                when(columnInfo.getString("COLUMN_NAME")).thenReturn("code", "first", "second");
                when(columnInfo.getString("IS_AUTOINCREMENT")).thenReturn("NO", "YES", "ambiguous".equals(problem) ? "YES" : "");
                when(columnInfo.getString("IS_GENERATEDCOLUMN")).thenReturn("NO");
            }

            final SQLException failure = assertThrows(SQLException.class, () -> dao.write("audit", "entry"));
            assertTrue(failure.getMessage().contains("explicit generated-key columns"), failure::getMessage);
            if ("error".equals(problem)) {
                assertSame(driverFailure, failure.getCause());
            } else if ("null".equals(problem)) {
                assertEquals("Column metadata is unavailable", failure.getCause().getMessage());
            } else {
                verify(columnInfo).close();
            }
            verify(primaryKeys).close();
            verifyNoInteractions(statement);
            verify(connection).close();
        }

        @ParameterizedTest
        @CsvSource({ "audit, audit", "LOW_PRIORITY IGNORE audit, audit", "TOP (5) PERCENT audit, audit", "TOP ((2 + 3)) audit, audit", "TOP, TOP",
                "TOP (name) OUTPUT inserted.id INTO tracking, TOP", "audit OUTPUT inserted.id INTO tracking, audit",
                "@audit OUTPUT inserted.id INTO @log, @audit", "x OUTPUT inserted.id INTO @log, x" })
        void insertWithoutInto_usesTheInsertTargetForTheMetadataProbe(final String target, final String expected) throws SQLException {
            final SQLException failure = new SQLException("stop before preparing SQL", "08006");
            when(database.getPrimaryKeys(null, null, expected)).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> dao.writeWithoutInto(target, "entry")));
            verifyNoInteractions(statement);
            verify(connection).close();
        }

        @ParameterizedTest
        @CsvSource({ "TOP (name) (SELECT name FROM archive), TOP", "audit SET name = 'entry', audit", "TOP (1) audit DEFAULT VALUES, audit",
                "TOP (5) TOP (name) SELECT name FROM archive, TOP", "audit SELECT name FROM archive, audit" })
        void insertClauses_identifyTheTargetBeforePreparingTheStatement(final String clause, final String table) throws SQLException {
            final SQLException failure = new SQLException("metadata unavailable");
            when(database.getPrimaryKeys(null, null, table)).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> dao.writeClause(clause)));
            verifyNoInteractions(statement);
            verify(connection).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "INTO", "TOP (name)", "audit INSERT", "TOP" })
        void incompleteInsert_leavesSyntaxErrorsToTheDriver(final String clause) throws SQLException {
            final SQLException failure = new SQLException("incomplete INSERT", "42000");
            when(connection.prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS))).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> dao.writeClause(clause)));
            verifyNoInteractions(statement);
            verify(connection).close();
        }

        @Test
        void otherTable_rejectsAmbiguousDriverKeysBeforeReadingAValue() throws SQLException {
            when(columns.getColumnCount()).thenReturn(2);
            when(columns.getColumnLabel(2)).thenReturn("sequence");

            final SQLException failure = assertThrows(SQLException.class, () -> dao.write("audit", "entry"));

            assertTrue(failure.getMessage().contains("Ambiguous generated-key columns"), failure::getMessage);
            assertTrue(failure.getMessage().contains("sequence"), failure::getMessage);
            verify(rows, never()).getObject(1);
            verify(rows).close();
            verify(statement).close();
            verify(connection).close();
        }

        @Test
        void otherTable_voidInsertDiscardsGeneratedKeysWithoutChangingTheSourceEntity() throws SQLException {
            final Record original = new Record();
            original.setId(21L);
            original.setName("entry");

            dao.audit(original);

            assertEquals(21L, original.getId());
            verify(statement).setString(1, "entry");
            verify(statement).executeUpdate();
            verify(rows, never()).getObject(1);
            verify(rows).close();
        }

        @Test
        void linkedServerTarget_usesDriverKeysWhenMetadataCannotRepresentFourPartNames() throws SQLException {
            assertEquals(57L, dao.write("remote.db.dbo.coverage_record", "entry"));

            verify(database, never()).getPrimaryKeys(any(), any(), any());
            verify(connection).prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS));
            verify(rows).close();
        }

        @Test
        void currentCatalogWithoutSchemas_resolvesTheQualifiedEntityTable() throws SQLException {
            when(database.supportsCatalogsInTableDefinitions()).thenReturn(true);
            when(connection.getCatalog()).thenReturn("app");

            assertEquals(57L, dao.write("app.coverage_record", "entry"));

            verify(database, never()).getPrimaryKeys(any(), any(), any());
            verify(connection).prepareStatement(anyString(), eq(new String[] { "id" }));
        }

        @ParameterizedTest
        @CsvSource({ "APP.PUBLIC.coverage_record, false, true", "APP.PUBLIC.coverage_record, true, false", "other.PUBLIC.coverage_record, false, false",
                "app.public.coverage_record, false, false", "app.PUBLIC.COVERAGE_RECORD, false, true" })
        void h2CatalogAndSchemaMatchingControlWhetherTheEntityKeyCanBeUsed(final String target, final boolean foldUpper, final boolean entityTable)
                throws SQLException {
            when(database.supportsCatalogsInTableDefinitions()).thenReturn(true);
            when(database.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(database.storesUpperCaseIdentifiers()).thenReturn(foldUpper);
            when(connection.getCatalog()).thenReturn("app");
            when(connection.getSchema()).thenReturn("PUBLIC");

            assertKeyStrategy(target, entityTable);
        }

        @ParameterizedTest
        @CsvSource({ "COVERAGE_RECORD, false, true, true", "COVERAGE_RECORD, true, false, false", "[COVERAGE_RECORD], true, false, true",
                "[COVERAGE_RECORD], false, true, false", "[LOG].[COVERAGE_RECORD], false, false, true", "LOG.[COVERAGE_RECORD], true, false, false",
                "LOG.[COVERAGE_RECORD], false, true, false", "LOG.[COVERAGE_RECORD], false, false, true" })
        void tableComparisonUsesTheMatchingCaseRuleForEachPart(final String target, final boolean caseSensitive, final boolean quotedCaseSensitive,
                final boolean entityTable) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Microsoft SQL Server");
            when(database.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(database.supportsMixedCaseIdentifiers()).thenReturn(caseSensitive);
            when(database.supportsMixedCaseQuotedIdentifiers()).thenReturn(quotedCaseSensitive);
            when(connection.getSchema()).thenReturn("log");

            assertKeyStrategy(target, entityTable);
        }

        private void assertKeyStrategy(final String target, final boolean entityTable) throws SQLException {
            assertEquals(57L, dao.write(target, "entry"));
            if (entityTable) {
                verify(database, never()).getPrimaryKeys(any(), any(), any());
                verify(connection).prepareStatement(anyString(), eq(new String[] { "id" }));
            } else {
                verify(database).getPrimaryKeys(any(), any(), any());
                verify(connection).prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS));
            }
        }

        @Test
        void repeatedPrimaryKeyMetadata_acceptsConsistentRowsAndComputedPrimaryKey() throws SQLException {
            when(database.getPrimaryKeys(null, null, "audit")).thenReturn(primaryKeys);
            when(primaryKeys.next()).thenReturn(true, true, false);
            when(primaryKeys.getString("TABLE_NAME")).thenReturn("audit");
            when(primaryKeys.getString("COLUMN_NAME")).thenReturn("generated_id");
            when(database.getColumns(null, null, "audit", null)).thenReturn(columnInfo);
            when(columnInfo.next()).thenReturn(true, false);
            when(columnInfo.getString("TABLE_NAME")).thenReturn("audit");
            when(columnInfo.getString("COLUMN_NAME")).thenReturn("generated_id");
            when(columnInfo.getString("IS_GENERATEDCOLUMN")).thenReturn("YES");

            assertEquals(57L, dao.write("audit", "entry"));
            verify(connection).prepareStatement(anyString(), eq(new String[] { "generated_id" }));
            verify(primaryKeys).close();
            verify(columnInfo).close();
        }

        private void primaryKey(final String name) throws SQLException {
            when(database.getPrimaryKeys(null, null, "audit")).thenReturn(primaryKeys);
            when(primaryKeys.next()).thenReturn(true, false);
            when(primaryKeys.getString("COLUMN_NAME")).thenReturn(name);
        }
    }

    // ---- Optional and zero-update-count insert IDs ----

    public interface OptionalInsertItemDao extends CrudDao<OptionalInsertItem, Long, OptionalInsertItemDao> {
        @Query("INSERT INTO item (id, name) VALUES (:id, :name)")
        u.Optional<Long> addItem(OptionalInsertItem item) throws SQLException;

        @Query("INSERT INTO item (id, name) VALUES (:id, :name)")
        Long addItemReturningId(OptionalInsertItem item) throws SQLException;

        @Query("INSERT INTO item (id, name) VALUES (:id, :name)")
        long addItemReturningPrimitiveId(OptionalInsertItem item) throws SQLException;

        @Query("INSERT INTO item (name) VALUES (:name)")
        u.Optional<Long> addScalarReturningOptionalId(@Bind("name") String name) throws SQLException;

        @Query("INSERT INTO item (id, name) SELECT :id, :name FROM DUAL WHERE 1 = 0")
        u.Optional<Long> addItemIfSelected(OptionalInsertItem item) throws SQLException;

        @Query("INSERT INTO item (id, name) SELECT :id, :name FROM DUAL WHERE 1 = 1")
        u.Optional<Long> addItemSelectingAll(OptionalInsertItem item) throws SQLException;
    }

    public interface UncheckedOptionalInsertItemDao extends UncheckedCrudDao<OptionalInsertItem, Long, UncheckedOptionalInsertItemDao> {
        @Query("INSERT INTO item (id, name) SELECT :id, :name FROM DUAL WHERE 1 = 0")
        u.Optional<Long> addItemIfSelected(OptionalInsertItem item);
    }

    @Table("item")
    public static class OptionalInsertItem {
        @Id
        private Long id;
        private String name;

        public OptionalInsertItem() {
        }

        OptionalInsertItem(final Long id, final String name) {
            this.id = id;
            this.name = name;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Nested
    class OptionalInsertIdTests extends DaoImplAnnotatedQueryTestSupport {
        @BeforeEach
        void setUpInsert() throws SQLException {
            when(connection.prepareStatement(anyString(), any(String[].class))).thenReturn(statement);
            when(connection.prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS))).thenReturn(statement);
            when(statement.executeUpdate()).thenReturn(1);
        }

        @Test
        void optionalIdReturn_noGeneratedKeyReturnsTheEntitysExplicitId() throws SQLException {
            final OptionalInsertItemDao dao = create(OptionalInsertItemDao.class);
            final ResultSet noKeys = noKeys();
            when(statement.getGeneratedKeys()).thenReturn(noKeys);

            final OptionalInsertItem item = new OptionalInsertItem(18L, "existing");

            assertEquals(u.Optional.of(18L), dao.addItem(item));
            assertEquals(18L, item.getId());
        }

        @Test
        void optionalIdReturn_matchesThePlainIdReturn() throws SQLException {
            final OptionalInsertItemDao dao = create(OptionalInsertItemDao.class);
            final ResultSet first = noKeys();
            final ResultSet second = noKeys();
            when(statement.getGeneratedKeys()).thenReturn(first, second);

            assertEquals(18L, dao.addItemReturningId(new OptionalInsertItem(18L, "plain")));
            assertEquals(u.Optional.of(18L), dao.addItem(new OptionalInsertItem(18L, "optional")));
        }

        @Test
        void optionalIdReturn_unsetIdWithoutGeneratedKeyStaysEmpty() throws SQLException {
            final OptionalInsertItemDao dao = create(OptionalInsertItemDao.class);
            final ResultSet noKeys = noKeys();
            when(statement.getGeneratedKeys()).thenReturn(noKeys);

            assertEquals(u.Optional.empty(), dao.addItem(new OptionalInsertItem(null, "unset")));
        }

        @Test
        void optionalIdReturn_noAffectedRowStaysEmptyDespiteAnExplicitId() throws SQLException {
            final OptionalInsertItemDao dao = create(OptionalInsertItemDao.class);
            final ResultSet noKeys = noKeys();
            when(statement.getGeneratedKeys()).thenReturn(noKeys);
            when(statement.executeUpdate()).thenReturn(0);

            final OptionalInsertItem item = new OptionalInsertItem(18L, "skipped");

            assertEquals(u.Optional.empty(), dao.addItemIfSelected(item));
            assertEquals(18L, item.getId());
        }

        @Test
        void optionalIdReturn_noAffectedRowStaysEmptyOnTheUncheckedDao() throws SQLException {
            final UncheckedOptionalInsertItemDao dao = create(UncheckedOptionalInsertItemDao.class);
            final ResultSet noKeys = noKeys();
            when(statement.getGeneratedKeys()).thenReturn(noKeys);
            when(statement.executeUpdate()).thenReturn(0);

            assertEquals(u.Optional.empty(), dao.addItemIfSelected(new OptionalInsertItem(18L, "skipped")));
        }

        @Test
        void optionalIdReturn_severalAffectedRowsStillFallBackToTheEntitysId() throws SQLException {
            final OptionalInsertItemDao dao = create(OptionalInsertItemDao.class);
            final ResultSet noKeys = noKeys();
            when(statement.getGeneratedKeys()).thenReturn(noKeys);
            when(statement.executeUpdate()).thenReturn(2);

            assertEquals(u.Optional.of(18L), dao.addItemIfSelected(new OptionalInsertItem(18L, "copied")));
        }

        @Test
        void optionalIdReturn_zeroUpdateCountWithAGeneratedKeyRowStaysEmpty() throws SQLException {
            final OptionalInsertItemDao dao = create(OptionalInsertItemDao.class);
            final ResultSet keys = noKeys();
            when(keys.next()).thenReturn(true);
            when(keys.getLong(1)).thenReturn(18L);
            when(statement.getGeneratedKeys()).thenReturn(keys);
            when(statement.executeUpdate()).thenReturn(0);

            assertEquals(u.Optional.empty(), dao.addItemIfSelected(new OptionalInsertItem(18L, "skipped")));
        }

        @Test
        void plainAndPrimitiveIdReturn_zeroUpdateCountReturnsDefaultAndLeavesEntityIdUnchanged() throws SQLException {
            final OptionalInsertItemDao dao = create(OptionalInsertItemDao.class);
            final ResultSet noKeys = noKeys();
            final ResultSet noKeys2 = noKeys();
            final ResultSet phantomKeys = noKeys();
            when(phantomKeys.next()).thenReturn(true);
            when(phantomKeys.getLong(1)).thenReturn(18L);
            final ResultSet phantomKeys2 = noKeys();
            when(phantomKeys2.next()).thenReturn(true);
            when(phantomKeys2.getLong(1)).thenReturn(18L);
            final ResultSet phantomKeys3 = noKeys();
            when(phantomKeys3.next()).thenReturn(true);
            when(phantomKeys3.getLong(1)).thenReturn(18L);
            when(statement.getGeneratedKeys()).thenReturn(noKeys, noKeys2, phantomKeys, phantomKeys2, phantomKeys3);
            when(statement.executeUpdate()).thenReturn(0);

            final OptionalInsertItem noKeyBoxed = new OptionalInsertItem(18L, "skipped");
            assertEquals(null, dao.addItemReturningId(noKeyBoxed));
            assertEquals(18L, noKeyBoxed.getId());

            final OptionalInsertItem noKeyPrimitive = new OptionalInsertItem(18L, "skipped");
            assertEquals(0L, dao.addItemReturningPrimitiveId(noKeyPrimitive));
            assertEquals(18L, noKeyPrimitive.getId());

            final OptionalInsertItem phantomBoxed = new OptionalInsertItem(99L, "skipped");
            assertEquals(null, dao.addItemReturningId(phantomBoxed));
            assertEquals(99L, phantomBoxed.getId());

            final OptionalInsertItem phantomPrimitive = new OptionalInsertItem(99L, "skipped");
            assertEquals(0L, dao.addItemReturningPrimitiveId(phantomPrimitive));
            assertEquals(99L, phantomPrimitive.getId());

            assertEquals(u.Optional.empty(), dao.addScalarReturningOptionalId("skipped"));
        }

        @Tag("integration")
        @Test
        void optionalIdReturn_insertSelectOfNoRowIsEmptyOnH2() throws SQLException {
            final JdbcDataSource h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:optional_insert_id_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

            try (Connection conn = h2.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE item (id BIGINT PRIMARY KEY, name VARCHAR(32))");

                final OptionalInsertItemDao dao = JdbcUtil.createDao(OptionalInsertItemDao.class, h2);

                assertEquals(u.Optional.empty(), dao.addItemIfSelected(new OptionalInsertItem(18L, "none")));
                assertEquals(0, dao.count(Filters.alwaysTrue()));
                assertEquals(u.Optional.of(19L), dao.addItemSelectingAll(new OptionalInsertItem(19L, "one")));
                assertEquals(1, dao.count(Filters.alwaysTrue()));
            }
        }

        private ResultSet noKeys() throws SQLException {
            final ResultSet keys = mock(ResultSet.class);
            when(keys.getMetaData()).thenReturn(columns);
            when(keys.next()).thenReturn(false);
            return keys;
        }
    }

    // ---- Batch key assignment & annotated insert/save key handling ----

    public static class PartRows<K> extends ArrayList<Part> {
        private static final long serialVersionUID = 1L;
    }

    public static class Columns<T> extends ArrayList<T[]> {
        private static final long serialVersionUID = 1L;
    }

    public interface PartDao extends CrudDao<Part, Long, PartDao> {
        @Query("INSERT INTO part (id, name) VALUES (?, ?)")
        <T> void addColumns(T[] columns) throws SQLException;

        @Query(value = "INSERT INTO part (id, name) VALUES (?, ?)", batch = true)
        <T> void addColumnRows(List<T[]> rows) throws SQLException;

        @Query(value = "INSERT INTO part (name) VALUES (:name)", batch = true)
        void addParts(PartRows<Long> rows) throws SQLException;

        @Query(value = "INSERT INTO part (name) VALUES (?)", batch = true)
        void addValues(Columns<Part> rows) throws SQLException;

        @Query(value = "INSERT INTO part (name) VALUES (:name)", batch = true)
        <R extends List<Part>> void addBoundParts(R rows) throws SQLException;

        @Query(value = "INSERT INTO part (id, name) VALUES (?, ?)", batch = true)
        <T, R extends List<T[]>> void addBoundValues(R rows) throws SQLException;

        @Query("INSERT INTO part (name) VALUES (:name)")
        u.Optional<Long> addPart(Part part) throws SQLException;

        @Query("INSERT INTO part (name) VALUES (?)")
        u.Optional<Long> addName(String name) throws SQLException;

        @Query("DELETE FROM part")
        Long removeAll() throws SQLException;

        @Query("DELETE FROM part WHERE name = ?")
        boolean removeByName(String name) throws SQLException;

        @Query(value = "INSERT INTO part (name) VALUES (:name)", batch = true)
        List<Long> addRows(List<?> rows, int batchSize) throws SQLException;

        @Query(value = "UPDATE part SET name = :name WHERE id = :id", batch = true)
        int rename(List<Part> rows, int batchSize) throws SQLException;
    }

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true, callGenerateIdForInsertWithSqlIfIdNotSet = true)
    public interface GeneratingDao extends CrudDao<Part, Long, GeneratingDao> {
        @Override
        default Long generateId() {
            return 37L;
        }
    }

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    public interface DeferredDao extends CrudDao<Part, Long, DeferredDao> {
        @Override
        default Long generateId() {
            return 0L;
        }
    }

    public interface NoteDao extends Dao<Note, NoteDao> {
    }

    @lombok.Data
    @Table("note")
    public static class Note {
        private String label;
    }

    public interface PlainDao extends Dao<Part, PlainDao> {
    }

    public interface TenantPartDao extends Dao<TenantPart, TenantPartDao> {
        @Query("INSERT INTO tenant_part (tenant_id) VALUES (:tenantId)")
        void addPart(TenantPart part) throws SQLException;

        @Query(value = "INSERT INTO tenant_part (tenant_id) VALUES (:tenantId)", batch = true)
        void addParts(List<TenantPart> parts) throws SQLException;
    }

    @Table(name = "tenant_part")
    @AccessFieldByMethod
    @lombok.Setter
    public static class TenantPart {
        @Id
        @lombok.Getter
        private Long tenantId;
        @Id
        private Long id;

        public Long getId() {
            throw new IllegalStateException("A void insert should not reconstruct the composite key");
        }
    }

    @Id("id")
    @Table("part")
    public static class Part {
        private Long storedId;
        private String name;
        private boolean rejectGeneratedRead;
        private boolean rejectAssignment;

        public Part() {
        }

        Part(final Long id, final String name) {
            storedId = id;
            this.name = name;
        }

        public Long getId() {
            if (rejectGeneratedRead && Long.valueOf(37L).equals(storedId)) {
                rejectGeneratedRead = false;
                throw new IllegalStateException("generated ID read");
            }
            return storedId;
        }

        public void setId(final Long id) {
            storedId = id;
            if (rejectAssignment && id != null && id > 0) {
                throw new IllegalStateException("generated ID assignment");
            }
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Nested
    class BatchKeyAssignmentTests extends DaoImplAnnotatedQueryTestSupport {
        private static final String INSERT_WITH_ID = "INSERT INTO part (id, name) VALUES (:id, :name)";

        @BeforeEach
        void setUpInsert() throws SQLException {
            when(connection.prepareStatement(anyString(), any(String[].class))).thenReturn(statement);
            when(connection.prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS))).thenReturn(statement);
            when(statement.executeBatch()).thenReturn(new int[] { 1 });
            when(statement.executeUpdate()).thenReturn(1);
        }

        @Test
        void insert_noReturnedKeyRetainsExistingIdentifier() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final Part part = new Part(18L, "existing");
            returnKeys(keys());

            assertEquals(18L, dao.insert(part));
            assertEquals(18L, part.getId());
            verify(statement).executeUpdate();
            verify(connection).close();
        }

        @Test
        void annotatedInsert_genericArrayBindsTheColumnsInOrderWithoutRequestingEntityKeys() throws SQLException {
            final PartDao dao = create(PartDao.class);

            dao.addColumns(new Object[] { 29L, "lamp" });

            verify(statement).setLong(1, 29L);
            verify(statement).setString(2, "lamp");
            verify(statement).executeUpdate();
            verify(statement, never()).getGeneratedKeys();
        }

        @Test
        void annotatedBatchInsert_genericArrayRowsDoNotRequestEntityKeys() throws SQLException {
            final PartDao dao = create(PartDao.class);

            dao.addColumnRows(List.<Object[]> of(new Object[] { 29L, "lamp" }));

            verify(connection).prepareStatement(anyString());
            verify(statement).setLong(1, 29L);
            verify(statement).setString(2, "lamp");
            verify(statement).executeBatch();
            verify(statement, never()).getGeneratedKeys();
        }

        @Test
        void annotatedBatchInsert_usesInheritedRowTypeForGeneratedKeysAndNullChecks() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final PartRows<Long> rows = new PartRows<>();
            rows.add(null);
            assertThrows(IllegalArgumentException.class, () -> dao.addParts(rows));
            verifyNoInteractions(statement);

            final Part part = new Part(null, "desk");
            rows.set(0, part);
            returnKeys(keys(31L));
            dao.addParts(rows);
            assertEquals(31L, part.getId());
        }

        @ParameterizedTest
        @ValueSource(strings = { "missing", "default", "extra" })
        void annotatedVoidBatchInsert_doesNotReadIdsWhenKeysCannotBeAssigned(final String mode) throws SQLException {
            final PartDao dao = create(PartDao.class);
            final PartRows<Long> parts = new PartRows<>();
            final Part part = new Part(37L, "desk");
            part.rejectGeneratedRead = true;
            parts.add(part);
            returnKeys(switch (mode) {
                case "missing" -> keys();
                case "default" -> keys(0L);
                default -> keys(11L, 12L);
            });

            dao.addParts(parts);

            verify(statement).executeBatch();
            verify(statement).getGeneratedKeys();
            assertEquals(37L, part.storedId);
            assertTrue(part.rejectGeneratedRead);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void annotatedVoidInsert_assignsPartialGeneratedKeyWithoutReadingTheCompositeId(final boolean batch) throws SQLException {
            final TenantPartDao dao = create(TenantPartDao.class);
            final TenantPart part = new TenantPart();
            part.setTenantId(5L);
            returnKeys(keys(37L));

            if (batch) {
                dao.addParts(List.of(part));
            } else {
                dao.addPart(part);
            }

            assertEquals(5L, part.getTenantId());
            assertEquals(37L, part.id);
            verify(statement).getGeneratedKeys();
        }

        @Test
        void annotatedBatchInsert_inheritedArrayRowsAreNotEntities() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final Columns<Part> rows = new Columns<>();
            rows.add(new Part[] { null });

            dao.addValues(rows);

            verify(statement).executeBatch();
            verify(statement, never()).getGeneratedKeys();
        }

        @Test
        void annotatedBatchInsert_methodBoundRejectsNullEntityRowsBeforeExecution() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> rows = new ArrayList<>();
            rows.add(null);
            assertThrows(IllegalArgumentException.class, () -> dao.addBoundParts(rows));
            verifyNoInteractions(statement);

            final Part part = new Part(null, "desk");
            rows.set(0, part);
            returnKeys(keys(32L));
            dao.addBoundParts(rows);
            assertEquals(32L, part.getId());
        }

        @Test
        void annotatedBatchInsert_methodBoundArrayRowsDoNotRequestEntityKeys() throws SQLException {
            final PartDao dao = create(PartDao.class);
            dao.addBoundValues(List.<Object[]> of(new Object[] { 30L, "chair" }));

            verify(connection).prepareStatement(anyString());
            verify(statement).setLong(1, 30L);
            verify(statement).setString(2, "chair");
            verify(statement).executeBatch();
            verify(statement, never()).getGeneratedKeys();
        }

        @Test
        void annotatedInsert_optionalResultConvertsDriverKeysAndDoesNotInventMissingOnes() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final Part part = new Part(null, "lamp");
            returnKeys(keys(11L), keys(12L), keys());

            assertEquals(u.Optional.of(11L), dao.addPart(part));
            assertEquals(11L, part.getId());
            assertEquals(u.Optional.of(12L), dao.addName("desk"));
            assertEquals(u.Optional.empty(), dao.addName("chair"));
            verify(statement, times(3)).getGeneratedKeys();
            verify(statement, times(3)).close();
        }

        @Test
        void annotatedUpdate_boxedLongKeepsCountsAboveIntegerRange() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final long affected = 1L + Integer.MAX_VALUE;
            when(statement.executeLargeUpdate()).thenReturn(affected);

            assertEquals(affected, dao.removeAll());
            verify(statement).executeLargeUpdate();
            verify(statement, never()).executeUpdate();
            verify(statement).close();
        }

        @Test
        void annotatedUpdate_booleanResultReflectsWhetherTheDriverChangedAnyRows() throws SQLException {
            final PartDao dao = create(PartDao.class);
            when(statement.executeUpdate()).thenReturn(0, 2);

            assertFalse(dao.removeByName("missing"));
            assertTrue(dao.removeByName("matching"));
            verify(statement, times(2)).executeUpdate();
        }

        @Test
        void insert_suppliedSqlBindsTheGeneratedIdAndPreservesAnExplicitId() throws SQLException {
            final GeneratingDao dao = create(GeneratingDao.class);
            final Part generated = new Part(null, "generated");
            final Part explicit = new Part(44L, "explicit");
            returnKeys(keys(), keys());

            assertEquals(37L, dao.insert(INSERT_WITH_ID, generated));
            assertEquals(44L, dao.insert(INSERT_WITH_ID, explicit));
            assertEquals(37L, generated.getId());
            assertEquals(44L, explicit.getId());
            verify(statement).setLong(1, 37L);
            verify(statement).setLong(1, 44L);
            verify(statement, times(2)).executeUpdate();
        }

        @Test
        void insert_generatorLeavesADefaultIdSoTheDatabaseProvidesIt() throws SQLException {
            final DeferredDao dao = create(DeferredDao.class);
            final Part part = new Part(null, "deferred");
            returnKeys(keys(51L));

            assertEquals(51L, dao.insert(part));
            assertEquals(51L, part.getId());
            verify(statement).setString(1, "deferred");
            verify(statement, never()).setLong(1, 0L);
        }

        @Test
        void batchInsert_suppliedSqlRollsBackGeneratedIdsAfterASecondChunkFailure() throws SQLException {
            final GeneratingDao dao = create(GeneratingDao.class);
            final Part generated = new Part(null, "first");
            final Part explicit = new Part(63L, "second");
            final SQLException failure = new SQLException("second chunk");
            when(statement.executeBatch()).thenReturn(new int[] { 1 }).thenThrow(failure);
            returnKeys(keys());

            assertSame(failure, assertThrows(SQLException.class, () -> dao.batchInsert(INSERT_WITH_ID, List.of(generated, explicit), 1)));
            verify(statement).setLong(1, 37L);
            verify(statement).setLong(1, 63L);
            verify(connection).rollback();
            assertNull(generated.getId());
            assertEquals(63L, explicit.getId());
        }

        @Test
        void batchInsert_allExplicitIdsBypassTheGeneratorWithSuppliedSql() throws SQLException {
            final GeneratingDao dao = create(GeneratingDao.class);
            final Part part = new Part(17L, "explicit");
            returnKeys(keys());

            assertEquals(List.of(17L), dao.batchInsert(INSERT_WITH_ID, List.of(part), 1));
            assertEquals(17L, part.getId());
            verify(statement).setLong(1, 17L);
            verify(connection, never()).commit();
        }

        @Test
        void batchInsert_mixedIdsWithoutDriverKeysKeepTheirCurrentValues() throws SQLException {
            final DeferredDao dao = create(DeferredDao.class);
            final Part generated = new Part(null, "first");
            final Part explicit = new Part(63L, "second");
            returnKeys(keys(), keys());

            assertEquals(List.of(0L, 63L), dao.batchInsert(List.of(generated, explicit), 1));
            assertEquals(0L, generated.getId());
            assertEquals(63L, explicit.getId());
            verify(statement, times(2)).executeBatch();
            verify(connection).commit();
        }

        @Test
        void batchInsert_defaultGeneratorResultStillRequestsTheDatabaseKeyForASingleRow() throws SQLException {
            final DeferredDao dao = create(DeferredDao.class);
            final Part part = new Part(null, "deferred");
            returnKeys(keys(45L));

            assertEquals(List.of(45L), dao.batchInsert(List.of(part), 1));
            assertEquals(45L, part.getId());
            verify(statement).setString(1, "deferred");
            verify(connection).commit();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchInsert_selectedPropertiesControlWhetherMissingIdsAreGenerated(final boolean includeId) throws SQLException {
            final GeneratingDao dao = create(GeneratingDao.class);
            final Part part = new Part(null, "first");
            final Part explicit = new Part(63L, "second");
            final List<String> properties = includeId ? List.of("id", "name") : List.of("name");
            returnKeys(keys(), keys());

            assertEquals(Arrays.asList(includeId ? 37L : null, 63L), dao.batchInsert(List.of(part, explicit), properties, 1));
            assertEquals(includeId ? 37L : null, part.getId());
            assertEquals(63L, explicit.getId());
            verify(statement, times(2)).executeBatch();
            verify(connection).commit();
        }

        @Test
        void batchInsert_driverReturnsNextChunksKeysEarly_pairsThemInInputOrder() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> parts = List.of(new Part(null, "a"), new Part(null, "b"), new Part(40L, "c"), new Part(null, "d"));
            returnKeys(keys(11L, 12L), keys(), keys(), keys(14L));

            final List<Long> ids = dao.batchInsert(parts, 1);

            assertEquals(List.of(11L, 12L, 40L, 14L), ids);
            assertEquals(ids, parts.stream().map(Part::getId).toList());
            verify(statement, times(4)).executeBatch();
            verify(connection).commit();
        }

        @Test
        void batchInsert_sqlNullInEarlyKeysKeepsTheFollowingChunksAligned() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> parts = List.of(new Part(null, "a"), new Part(null, "b"), new Part(null, "c"), new Part(40L, "d"));
            returnKeys(keys(11L, null, 13L), keys(), keys(), keys());

            final List<Long> ids = dao.batchInsert(parts, 1);

            assertEquals(Arrays.asList(11L, null, 13L, 40L), ids);
            assertEquals(ids, parts.stream().map(Part::getId).toList());
            verify(statement, times(4)).executeBatch();
            verify(connection).commit();
        }

        @Test
        void batchInsert_partialKeyRunDoesNotShiftLaterAssignments() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> parts = List.of(new Part(null, "a"), new Part(null, "b"), new Part(40L, "c"), new Part(null, "d"));
            returnKeys(keys(11L), keys(), keys(), keys(14L));

            final List<Long> ids = dao.batchInsert(parts, 1);

            assertEquals(Arrays.asList(null, null, 40L, 14L), ids);
            assertEquals(ids, parts.stream().map(Part::getId).toList());
            verify(connection).commit();
        }

        @Test
        void batchInsert_allDefaultKeysDoNotOverwriteExplicitIds() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> parts = List.of(new Part(4L, "a"), new Part(9L, "b"));
            returnKeys(keys(0L), keys(0L));

            assertEquals(List.of(4L, 9L), dao.batchInsert(parts, 1));
            assertEquals(List.of(4L, 9L), parts.stream().map(Part::getId).toList());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchInsert_pairsGeneratedKeysWithBoundRowsEvenIfCommitReordersTheList(final boolean annotated) throws SQLException {
            final PartDao dao = create(PartDao.class);
            final Part first = new Part(null, "a");
            final Part second = new Part(null, "b");
            final List<Part> parts = new ArrayList<>(List.of(first, second));
            returnKeys(keys(31L), keys(32L));
            doAnswer(invocation -> {
                Collections.swap(parts, 0, 1);
                return null;
            }).when(connection).commit();

            insert(dao, parts, annotated);

            assertSame(second, parts.getFirst());
            assertEquals(31L, first.getId());
            assertEquals(32L, second.getId());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchInsert_committedKeysSurviveConnectionCleanupFailure(final boolean annotated) throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> parts = List.of(new Part(null, "a"), new Part(null, "b"));
            final IllegalStateException cleanup = new IllegalStateException("restore auto-commit");
            doThrow(cleanup).when(connection).setAutoCommit(true);
            returnKeys(keys(31L), keys(32L));

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> insert(dao, parts, annotated));

            assertSame(cleanup, thrown);
            assertEquals(List.of(31L, 32L), parts.stream().map(Part::getId).toList());
            verify(connection).commit();
            verify(connection, never()).rollback();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchInsert_keySetterFailureIsSuppressedOnEarlierCleanupFailure(final boolean annotated) throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> parts = List.of(new Part(null, "a"), new Part(null, "b"));
            final IllegalStateException cleanup = new IllegalStateException("restore auto-commit");
            doThrow(cleanup).when(connection).setAutoCommit(true);
            parts.getFirst().rejectAssignment = true;
            returnKeys(keys(31L), keys(32L));

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> insert(dao, parts, annotated));

            assertSame(cleanup, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertEquals("generated ID assignment", ExceptionUtil.getRootCause(thrown.getSuppressed()[0]).getMessage());
            assertEquals(31L, parts.getFirst().getId());
            verify(connection).commit();
            verify(connection, never()).rollback();
        }

        @Test
        void annotatedBatchInsert_oneRowUsesGeneratedIdAndDefaultChunkSize() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final Part part = new Part(null, "a");
            returnKeys(keys(34L));

            assertEquals(List.of(34L), dao.addRows(List.of(part), 0));
            assertEquals(34L, part.getId());
            verify(statement).setString(1, "a");
            verify(statement).executeBatch();
            verify(connection, never()).commit();
        }

        @Test
        void annotatedBatchInsert_onlyDefaultKeysGiveNoGeneratedIds() throws SQLException {
            final PartDao dao = create(PartDao.class);
            returnKeys(keys(0L), keys(0L));

            final List<Long> ids = dao.addRows(List.of(Map.of("name", "a"), Map.of("name", "b")), 1);

            assertEquals(List.of(), ids);
            verify(statement, times(2)).executeBatch();
            verify(connection).commit();
        }

        @Test
        void annotatedBatchInsert_missingMapKeyDoesNotInventAReplacement() throws SQLException {
            final PartDao dao = create(PartDao.class);
            returnKeys(keys(34L), keys());

            final List<Long> ids = dao.addRows(List.of(Map.of("name", "a"), Map.of("name", "b")), 1);

            assertEquals(List.of(34L), ids);
            verify(connection).commit();
        }

        @Test
        void annotatedBatchInsert_laterChunkFailureRollsBackAndLeavesIdsUntouched() throws SQLException {
            final PartDao dao = create(PartDao.class);
            final List<Part> parts = List.of(new Part(null, "a"), new Part(null, "b"));
            final SQLException failure = new SQLException("second chunk");
            when(statement.executeBatch()).thenReturn(new int[] { 1 }).thenThrow(failure);
            returnKeys(keys(31L));

            assertSame(failure, assertThrows(SQLException.class, () -> dao.addRows(parts, 1)));
            assertNull(parts.getFirst().getId());
            assertNull(parts.getLast().getId());
            verify(connection).rollback();
            verify(connection, never()).commit();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchInsert_failedGenerationOrRecheckRestoresIdsBeforePreparingSql(final boolean failGetter) throws SQLException {
            final GeneratingDao dao = create(GeneratingDao.class);
            final Part first = new Part(null, "a");
            final Part second = new Part(0L, "b");
            second.rejectAssignment = !failGetter;
            second.rejectGeneratedRead = failGetter;

            final RuntimeException failure = assertThrows(RuntimeException.class, () -> dao.batchInsert(List.of(first, second), 1));

            assertEquals(failGetter ? "generated ID read" : "generated ID assignment", ExceptionUtil.getRootCause(failure).getMessage());
            assertNull(first.getId());
            assertEquals(0L, second.getId());
            verifyNoInteractions(statement);
        }

        @Test
        void save_explicitIdsAreIncludedInBothSingleAndBatchStatements() throws SQLException {
            final PlainDao dao = create(PlainDao.class);
            dao.save(new Part(10L, "first"));
            dao.batchSave(List.of(new Part(11L, "second")), 1);

            verify(statement).setLong(anyInt(), eq(10L));
            verify(statement).setLong(anyInt(), eq(11L));
            verify(statement).setString(anyInt(), eq("first"));
            verify(statement).setString(anyInt(), eq("second"));
            verify(statement).executeUpdate();
            verify(statement).executeBatch();
        }

        @Test
        void batchSave_rowsWithoutIdPropertiesUseAnOrdinaryBatch() throws SQLException {
            final NoteDao dao = create(NoteDao.class);
            final Note note = new Note();
            note.setLabel("draft");

            dao.save(note);
            dao.batchSave(List.of(note), 1);
            verify(statement, times(2)).setString(1, "draft");
            verify(statement).executeUpdate();
            verify(statement).executeBatch();
            verify(statement, never()).getGeneratedKeys();
        }

        @Test
        void save_selectedColumnsExcludesIdAndEmptyBatchesDoNotBorrowConnections() throws SQLException {
            final PlainDao dao = create(PlainDao.class);
            dao.batchSave(List.of(), 2);
            dao.batchSave(List.of(), List.of("name"), 2);
            verifyNoInteractions(source, statement);

            dao.save(new Part(50L, "lamp"), List.of("name"));

            verify(statement).setString(1, "lamp");
            verify(statement).executeUpdate();
            verify(connection).close();
        }

        @Test
        void annotatedBatchUpdate_zeroBatchSizeSelectsTheDefault() throws SQLException {
            final PartDao dao = create(PartDao.class);
            when(statement.executeBatch()).thenReturn(new int[] { 1, 1 });

            assertEquals(2, dao.rename(List.of(new Part(4L, "a"), new Part(6L, "b")), 0));

            verify(statement, times(2)).addBatch();
            verify(statement).executeBatch();
        }

        private void insert(final PartDao dao, final List<Part> parts, final boolean annotated) throws SQLException {
            if (annotated) {
                dao.addRows(parts, 1);
            } else {
                dao.batchInsert(parts, 1);
            }
        }

        private void returnKeys(final ResultSet first, final ResultSet... rest) throws SQLException {
            when(statement.getGeneratedKeys()).thenReturn(first, rest);
        }

        private ResultSet keys(final Long... ids) throws SQLException {
            final ResultSet keys = mock(ResultSet.class);
            final AtomicInteger index = new AtomicInteger(-1);
            when(keys.getMetaData()).thenReturn(columns);
            when(keys.next()).thenAnswer(invocation -> index.incrementAndGet() < ids.length);
            when(keys.getObject(1)).thenAnswer(invocation -> ids[index.get()]);
            when(keys.getLong(1)).thenAnswer(invocation -> ids[index.get()] == null ? 0L : ids[index.get()]);
            when(keys.wasNull()).thenAnswer(invocation -> ids[index.get()] == null);
            return keys;
        }
    }

    // ---- EnclosingIdSnapshot sneaky-throw & fatal error preservation ----

    @Nested
    class EnclosingIdSnapshotTests {
        @Test
        void afterFailedWrite_undeclaredCheckedGetterFailure_isSuppressedByTheWriteFailure() throws Exception {
            final Holder holder = new Holder();
            final JdbcDataSource dataSource = dataSource();
            final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);

            try {
                final Object snapshot = snapshot(dataSource, holder);
                invoke(snapshot, "beforeWrite");
                holder.getterFailure = new IOException("getter failed");
                final SQLException writeFailure = new SQLException("write failed");

                invoke(snapshot, "afterFailedWrite", writeFailure);

                assertArrayEquals(new Throwable[] { holder.getterFailure }, writeFailure.getSuppressed());
                holder.getterFailure = null;
            } finally {
                tran.rollbackIfNotCommitted();
            }
        }

        @Test
        void afterFailedWrite_doesNotHideAFatalGetterFailure() throws Exception {
            final Holder holder = new Holder();
            final JdbcDataSource dataSource = dataSource();

            try (SqlTransaction ignored = JdbcUtil.beginTransaction(dataSource)) {
                final Object snapshot = snapshot(dataSource, holder);
                invoke(snapshot, "beforeWrite");
                holder.getterFailure = new StackOverflowError("getter failed");
                final SQLException writeFailure = new SQLException("write failed");

                final InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                        () -> invoke(snapshot, "afterFailedWrite", writeFailure));

                assertSame(holder.getterFailure, failure.getCause());
                assertArrayEquals(new Throwable[] { writeFailure }, failure.getCause().getSuppressed());
                holder.getterFailure = null;
            }
        }

        @Test
        void write_undeclaredCheckedSetterFailure_recordsTheValueLeftSoALaterApplicationIdIsKept() throws Exception {
            final Holder holder = new Holder();
            final JdbcDataSource dataSource = dataSource();
            final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);
            final IOException setterFailure = new IOException("setter failed");

            try {
                final Object snapshot = snapshot(dataSource, holder);
                final Runnable writes = () -> {
                    holder.id = 5L;
                    throw EnclosingIdSnapshotTests.<RuntimeException> sneaky(setterFailure);
                };

                assertSame(setterFailure, invokeForFailure(snapshot, "write", writes));
                holder.id = 7L;
            } finally {
                tran.rollbackIfNotCommitted();
            }

            assertEquals(7L, holder.id);
        }

        private JdbcDataSource dataSource() {
            final JdbcDataSource dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:enclosing_id_snapshot_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
            return dataSource;
        }

        private Object snapshot(final JdbcDataSource dataSource, final Holder holder) throws ReflectiveOperationException {
            final PropInfo idInfo = mock(PropInfo.class);
            when(idInfo.getPropValue(any())).thenAnswer(invocation -> {
                final Holder h = invocation.getArgument(0);

                if (h.getterFailure != null) {
                    throw h.getterFailure;
                }

                return h.id;
            });
            doAnswer(invocation -> {
                final Holder h = invocation.getArgument(0);
                h.id = invocation.getArgument(1);
                return null;
            }).when(idInfo).setPropValue(any(), any());

            final BeanInfo beanInfo = mock(BeanInfo.class);
            when(beanInfo.getPropInfo("id")).thenReturn(idInfo);

            final Class<?> cls = Class.forName(DaoImpl.class.getName() + "$EnclosingIdSnapshot");
            final Constructor<?> constructor = cls.getDeclaredConstructor(javax.sql.DataSource.class, java.util.Collection.class, List.class, BeanInfo.class);
            constructor.setAccessible(true);

            return constructor.newInstance(dataSource, List.of(holder), List.of("id"), beanInfo);
        }

        private void invoke(final Object snapshot, final String name) throws ReflectiveOperationException {
            final Method method = snapshot.getClass().getDeclaredMethod(name);
            method.setAccessible(true);
            method.invoke(snapshot);
        }

        private void invoke(final Object snapshot, final String name, final Throwable failure) throws ReflectiveOperationException {
            final Method method = snapshot.getClass().getDeclaredMethod(name, Throwable.class);
            method.setAccessible(true);
            method.invoke(snapshot, failure);
        }

        private Throwable invokeForFailure(final Object snapshot, final String name, final Runnable writes) throws ReflectiveOperationException {
            final Method method = snapshot.getClass().getDeclaredMethod(name, Runnable.class);
            method.setAccessible(true);

            try {
                method.invoke(snapshot, writes);
            } catch (final InvocationTargetException e) {
                return e.getCause();
            }

            throw new AssertionError("write did not fail");
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> E sneaky(final Throwable e) throws E {
            throw (E) e;
        }

        private static final class Holder {
            private Object id;
            private Throwable getterFailure;
        }
    }

    // ---- Generated ID rollback restoration ----

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    interface GeneratedRollbackDao extends CrudDao<Row, Long, GeneratedRollbackDao> {
        @Override
        default Long generateId() {
            return 77L;
        }
    }

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    interface FallbackRollbackDao extends CrudDao<Row, Long, FallbackRollbackDao> {
        @Override
        default Long generateId() {
            try (SqlTransaction ignored = JdbcUtil.beginTransaction(dataSource())) {
                throw new SQLException("sequence unavailable");
            } catch (final SQLException failure) {
                return 77L;
            }
        }
    }

    @Table("generated_item")
    public static class GeneratedRollbackItem {
        private transient Long key;
        private transient Runnable beforeAssignment;
        public String label;

        public Long getId() {
            return key;
        }

        public void setId(final Long id) {
            if (beforeAssignment != null) {
                final Runnable callback = beforeAssignment;
                beforeAssignment = null;
                callback.run();
            }
            key = id;
        }
    }

    interface GeneratedRollbackItemDao extends CrudDao<GeneratedRollbackItem, Long, GeneratedRollbackItemDao> {
    }

    @Nested
    class GeneratedIdRollbackTests {
        private final JdbcDataSource source = new JdbcDataSource();
        private final DefaultTransactionDefinition nested = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED);
        private Connection connection;
        private GeneratedRollbackDao dao;

        @BeforeEach
        void open() throws SQLException {
            source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
            connection = source.getConnection();
            JdbcUtil.executeUpdate(connection, "CREATE TABLE rn_row (id BIGINT PRIMARY KEY)");
            dao = JdbcUtil.createDao(GeneratedRollbackDao.class, source);
        }

        @AfterEach
        void close() throws SQLException {
            connection.close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void nestedRollbackInGeneratorCannotLoseTheFallbackIdRestoration(final boolean batch) throws SQLException {
            final FallbackRollbackDao fallback = JdbcUtil.createDao(FallbackRollbackDao.class, source);
            final Row row = new Row();
            try (SqlTransaction outer = JdbcUtil.beginTransaction(source)) {
                if (batch) {
                    fallback.batchInsert(List.of(row), 1);
                } else {
                    fallback.insert(row);
                }
                assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
                assertEquals(77L, row.getId());
                assertThrows(RollbackOnlyException.class, outer::commit);
            }
            assertEquals(0, dao.count(Filters.gt("id", 0)));
            assertEquals(0L, row.getId());
        }

        @Test
        void nestedRollbackDuringKeyAssignmentRestoresOnlyUneditedIds() throws SQLException {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE generated_item (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, label VARCHAR)");
            final GeneratedRollbackItemDao items = JdbcUtil.createDao(GeneratedRollbackItemDao.class, source);
            final GeneratedRollbackItem first = new GeneratedRollbackItem();
            first.beforeAssignment = () -> JdbcUtil.beginTransaction(source).close();
            final GeneratedRollbackItem second = new GeneratedRollbackItem();

            try (SqlTransaction outer = JdbcUtil.beginTransaction(source)) {
                items.batchInsert(List.of(first, second), 2);
                assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
                assertEquals(1L, first.getId());
                assertEquals(2L, second.getId());
                second.setId(92L);
            }
            assertEquals(0, items.count(Filters.gt("id", 0)));
            assertNull(first.getId());
            assertEquals(92L, second.getId());
        }

        @ParameterizedTest
        @ValueSource(ints = { 0, 1, 2 })
        void failedInsertCannotClaimALaterApplicationId(final int batchSize) throws SQLException {
            JdbcUtil.executeUpdate(connection, "INSERT INTO rn_row VALUES (77)");
            final Row row = new Row();
            try (SqlTransaction ignored = JdbcUtil.beginTransaction(source)) {
                assertThrows(SQLException.class, () -> {
                    if (batchSize == 0) {
                        dao.insert(row);
                    } else {
                        dao.batchInsert(batchSize == 1 ? List.of(row) : List.of(row, new Row()), batchSize);
                    }
                });
                assertEquals(0L, row.getId());
                row.setId(77L);
            }
            assertEquals(77L, row.getId());
        }

        private DataSourceTransactionManager manager() {
            final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
            SpringTransactionTracker.register(manager);
            return manager;
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void nestedRollbackSurvivesChangeOfSynchronization(final boolean suspendAtBegin) throws SQLException {
            final DataSourceTransactionManager manager = manager();
            final JdbcDataSource second = new JdbcDataSource();
            second.setURL("jdbc:h2:mem:" + UUID.randomUUID());
            final DataSourceTransactionManager other = new DataSourceTransactionManager(second);
            other.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            final var suspend = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            final var outer = manager.getTransaction(new DefaultTransactionDefinition());
            try {
                final var before = suspendAtBegin ? other.getTransaction(suspend) : null;
                final var scope = manager.getTransaction(nested);
                if (before != null) {
                    other.commit(before);
                }
                final Row row = new Row();
                dao.insert(row);
                assertEquals(77L, row.getId());
                final var after = suspendAtBegin ? null : other.getTransaction(suspend);
                try {
                    manager.rollback(scope);
                } finally {
                    if (after != null) {
                        other.commit(after);
                    }
                }
                assertEquals(0, dao.count(Filters.gt("id", 0)));
                assertEquals(0L, row.getId());
            } finally {
                manager.rollback(outer);
            }
        }

        @Test
        void abortedReentrantBeginDoesNotStealManualSavepoint() throws SQLException {
            final DataSourceTransactionManager manager = manager();
            final var outer = manager.getTransaction(new DefaultTransactionDefinition());
            try {
                final var listener = new TransactionExecutionListener() {
                    Object manual;
                    TransactionExecution aborted;

                    @Override
                    public void beforeBegin(final TransactionExecution status) {
                        if (!status.isNested()) {
                            return;
                        }
                        if (manual != null) {
                            aborted = status;
                            throw new IllegalStateException("abort");
                        }
                        manual = outer.createSavepoint();
                        assertThrows(IllegalStateException.class, () -> manager.getTransaction(nested));
                    }
                };
                manager.addListener(listener);
                final var scope = manager.getTransaction(nested);
                final Row row = new Row();
                dao.insert(row);
                manager.commit(scope);
                assertEquals(77L, row.getId());
                outer.rollbackToSavepoint(listener.manual);
                assertEquals(0, dao.count(Filters.gt("id", 0)));
                assertEquals(0L, row.getId());
                java.lang.ref.Reference.reachabilityFence(listener.aborted);
            } finally {
                manager.rollback(outer);
            }
        }
    }

    // ---- Generated-key integration & namespace resolution ----

    public interface KeyDao extends CrudDao<IdentityRow, Long, KeyDao> {
        @Query("INSERT INTO identity_row(name) VALUES (:name)")
        Long named(@Bind("name") String name) throws SQLException;

        @Query("INSERT INTO identity_row(name) VALUES (?)")
        Long positional(String name) throws SQLException;

        @Query("INSERT INTO identity_row(name) VALUES (CONCAT(:first, :last))")
        Optional<Long> optional(@Bind("first") String first, @Bind("last") String last) throws SQLException;

        @Query("/* INSERT INTO other_row */ INSERT /* target */ INTO \"IDENTITY_ROW\"(name) VALUES (?)")
        Long quoted(String name) throws SQLException;

        @Query(value = "INSERT INTO identity_row(name) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Long> positionalBatch(List<String> names, int batchSize) throws SQLException;

        @Query(value = "INSERT INTO identity_row(name) SELECT 'accepted' WHERE ? = 'yes'", batch = true, collectionAsSingleParameter = true)
        List<Long> conditionalBatch(List<String> names, int batchSize) throws SQLException;

        @Query(value = "INSERT INTO identity_row(name) VALUES (:name)", batch = true)
        List<Long> namedBatch(List<Map<String, Object>> rows, int batchSize) throws SQLException;

        @Query("INSERT INTO {table}(name) VALUES (:name)")
        Long dynamic(@SqlFragment("table") String table, @Bind("name") String name) throws SQLException;

        @Query("INSERT INTO other_schema.identity_row(name) VALUES (?)")
        Long otherSchema(String name) throws SQLException;

        @Query("INSERT INTO other_row(name) VALUES (:name)")
        void copy(IdentityRow row) throws SQLException;

        @Query("INSERT INTO {table}(name) VALUES (:name)")
        Long copyTo(@SqlFragment("table") String table, IdentityRow row) throws SQLException;

        @Query(value = "INSERT INTO {table}(name) VALUES (:name)", batch = true)
        List<Long> copyBatch(@SqlFragment("table") String table, List<IdentityRow> rows, int batchSize) throws SQLException;

        @Query(value = "INSERT INTO other_row(name) VALUES (:name)", batch = true)
        void copyBatchVoid(List<IdentityRow> rows, int batchSize) throws SQLException;
    }

    public interface QualifiedDao extends CrudDao<IdentityRow, Long, QualifiedDao> {
        @Query("INSERT INTO \"PUBLIC\" . \"IDENTITY_ROW\"(name) VALUES (?)")
        Long insertName(String name) throws SQLException;
    }

    public static class TextRow {
        @Id
        public String id;
        public String name;
    }

    public interface TextRowDao extends CrudDao<TextRow, String, TextRowDao> {
        @Query(value = "INSERT INTO text_row(name) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Long> numericKeys(List<String> names, int batchSize) throws SQLException;
    }

    public interface DefaultKeysDao extends CrudDao<IdentityRow, Long, DefaultKeysDao> {
        @Override
        default Jdbc.BiRowMapper<Long> idExtractor() {
            return (rs, labels) -> 0L;
        }
    }

    public interface GeneratedColumnDao extends CrudDao<IdentityRow, Long, GeneratedColumnDao> {
        @Query("INSERT INTO {table}(code, name) VALUES (:code, :name)")
        long number(@SqlFragment("table") String table, @Bind("code") String code, @Bind("name") String name) throws SQLException;

        @Query("INSERT INTO {table}(code, name) VALUES (:code, :name)")
        String text(@SqlFragment("table") String table, @Bind("code") String code, @Bind("name") String name) throws SQLException;

        @Query("INSERT INTO {table}(code, name) VALUES (:code, :name)")
        Optional<Long> optional(@SqlFragment("table") String table, @Bind("code") String code, @Bind("name") String name) throws SQLException;

        @Query(value = "INSERT INTO {table}(code, name) VALUES (:code, :name)", batch = true)
        List<Long> batch(@SqlFragment("table") String table, List<Map<String, Object>> rows, int batchSize) throws SQLException;

        @Query("INSERT INTO generated_primary(name) VALUES (:name)")
        String generatedPrimary(@Bind("name") String name) throws SQLException;
    }

    public interface AuditInserts {
        @Query("INSERT INTO other_row(name) VALUES (:name)")
        long log(@Bind("name") String name) throws SQLException;

        @Query("INSERT INTO other_row(name) VALUES (?)")
        Optional<Long> logOptional(String name) throws SQLException;

        @Query("INSERT INTO other_row(name) VALUES (:name)")
        int logNarrow(@Bind("name") String name) throws SQLException;

        @Query(value = "INSERT INTO other_row(name) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Long> logBatch(List<String> names, int batchSize) throws SQLException;

        @Query(value = "INSERT INTO other_row(name) VALUES (:name)", batch = true)
        List<Integer> logNamedBatch(List<Map<String, Object>> rows, int batchSize) throws SQLException;

        @Query("INSERT INTO {table}(name) VALUES (:name)")
        Object dynamic(@SqlFragment("table") String table, @Bind("name") String name) throws SQLException;

        @Query("INSERT INTO other_row(name) VALUES (:name)")
        void logObject(@Bind("name") Object name) throws SQLException;

        @Query("INSERT INTO other_row(name) VALUES (:name)")
        void logInterface(@Bind("name") Serializable name) throws SQLException;

        @Query("INSERT INTO plain_row(name) VALUES (?)")
        Optional<Long> noKey(String name) throws SQLException;

        @Query(value = "INSERT INTO plain_row(name) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Long> noKeys(List<String> names) throws SQLException;

        @Query("INSERT INTO zero_row(name) VALUES (?)")
        Optional<Long> zeroKey(String name) throws SQLException;

        @Query(value = "INSERT INTO zero_row(name) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Long> zeroKeys(List<String> names) throws SQLException;

        @Query("INSERT INTO text_row(name) VALUES (?)")
        String textKey(String name) throws SQLException;

        @Query(value = "INSERT INTO text_row(name) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Long> numericTextKeys(List<String> names, int batchSize) throws SQLException;
    }

    public interface CompositeAuditDao extends CrudDao<NullableRow, EntityId, CompositeAuditDao>, AuditInserts {
        @Query("INSERT INTO other_row(name) VALUES (:payload)")
        void copy(NullableRow row) throws SQLException;

        @Query(value = "INSERT INTO other_row(name) VALUES (:payload)", batch = true)
        void copyBatch(List<NullableRow> rows) throws SQLException;
    }

    public record CompositeKey(Long tenantId, Long rowId) {
    }

    public interface RecordAuditDao extends CrudDao<NullableRow, CompositeKey, RecordAuditDao>, AuditInserts {
    }

    public record RequiredKey(Long tenantId, Long rowId) {
        public RequiredKey {
            Objects.requireNonNull(tenantId);
            Objects.requireNonNull(rowId);
        }
    }

    public interface RequiredKeyDao extends CrudDao<NullableRow, RequiredKey, RequiredKeyDao> {
    }

    public interface CustomKeyDao extends CrudDao<IdentityRow, Long, CustomKeyDao>, AuditInserts {
        @Override
        default Jdbc.BiRowMapper<Long> idExtractor() {
            return (rs, columns) -> rs.getLong("ID") + 1000;
        }

        @Query("INSERT INTO identity_row(name) VALUES (?)")
        Long ownTable(String name) throws SQLException;

        @Query("INSERT INTO other_row(name) VALUES (:name)")
        Long copy(IdentityRow row) throws SQLException;
    }

    public interface NoIntoDao extends CrudDao<IdentityRow, Long, NoIntoDao> {
        @Query("INSERT identity_row(name) VALUES (:name)")
        void insertRow(IdentityRow row) throws SQLException;

        @Query("INSERT identity_row(name) VALUES (:name)")
        Long insertRowReturningId(IdentityRow row) throws SQLException;

        @Query(value = "INSERT identity_row(name) VALUES (:name)", batch = true)
        void insertRows(List<IdentityRow> rows) throws SQLException;

        @Query("INSERT other_row(name) VALUES (:name)")
        void copyRow(IdentityRow row) throws SQLException;
    }

    @Nested
    class NamespaceTests {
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

                final KeyDao dao = JdbcUtil.createDao(KeyDao.class, ds,
                        JdbcUtil.DaoCreationOptions.builder().targetTableName("\"Billing\".identity_row").build());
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

    @Nested
    @Tag("integration")
    class GeneratedKeyIntegrationTests {
        private JdbcDataSource ds;
        private Connection keeper;
        private KeyDao dao;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:key_regression_" + UUID.randomUUID());
            keeper = ds.getConnection();
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute(
                        "CREATE TABLE identity_row(created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
                stmt.execute(
                        "CREATE TABLE other_row(created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
                stmt.execute("CREATE SCHEMA other_schema");
                stmt.execute(
                        "CREATE TABLE other_schema.identity_row(created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
                stmt.execute(
                        "CREATE TABLE \"identity_row\"(created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            }
            dao = JdbcUtil.createDao(KeyDao.class, ds);
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void generatedCompositeIdsAreConstructedOnlyAfterTheDatabaseReturnsTheirComponents(final boolean batch) throws SQLException {
            final RequiredKeyDao rows = requiredKeyDao();
            final NullableRow first = new NullableRow();

            if (batch) {
                final NullableRow explicit = new NullableRow();
                explicit.setTenantId(5L);
                explicit.setRowId(42L);
                final NullableRow last = new NullableRow();
                last.setTenantId(0L);
                assertEquals(List.of(new RequiredKey(7L, 1L), new RequiredKey(5L, 42L), new RequiredKey(7L, 2L)),
                        rows.batchInsert(List.of(first, explicit, last), 2));
                assertEquals(7L, last.getTenantId());
                assertEquals(2L, last.getRowId());
                assertEquals(1, count("nullable_row WHERE tenant_id = 5 AND row_id = 42"));
            } else {
                assertEquals(new RequiredKey(7L, 1L), rows.insert(first));
            }

            assertEquals(7L, first.getTenantId());
            assertEquals(1L, first.getRowId());
            assertEquals(batch ? 2 : 1, count("nullable_row WHERE tenant_id = 7"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void saveSelectsColumnsWithoutConstructingACompositeId(final boolean batch) throws SQLException {
            final RequiredKeyDao rows = requiredKeyDao();
            final NullableRow generated = new NullableRow();

            if (batch) {
                final NullableRow explicit = new NullableRow();
                explicit.setTenantId(0L);
                explicit.setRowId(42L);
                rows.batchSave(List.of(generated, explicit), 2);
                assertEquals(1, count("nullable_row WHERE tenant_id = 0 AND row_id = 42"));
            } else {
                rows.save(generated);
            }

            assertNull(generated.getTenantId());
            assertNull(generated.getRowId());
            assertEquals(1, count("nullable_row WHERE tenant_id = 7 AND row_id = 1"));
        }

        private RequiredKeyDao requiredKeyDao() throws SQLException {
            execute("CREATE TABLE nullable_row(tenant_id BIGINT DEFAULT 7, row_id BIGINT GENERATED BY DEFAULT AS IDENTITY, match_key VARCHAR, payload VARCHAR)");
            return JdbcUtil.createDao(RequiredKeyDao.class, ds);
        }

        private AuditInserts auditDao(final boolean recordId) {
            return recordId ? JdbcUtil.createDao(RecordAuditDao.class, ds) : JdbcUtil.createDao(CompositeAuditDao.class, ds);
        }

        private void execute(final String sql) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute(sql);
            }
        }

        private long count(final String table) throws SQLException {
            try (Statement stmt = keeper.createStatement();
                 ResultSet rows = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
                rows.next();
                return rows.getLong(1);
            }
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = { "PUBLIC | AuditLog | auditlog | true", "PUBLIC | AuditLog | auditlog | false",
                "PUBLIC | AuditLog | PUBLIC.auditlog | true", "PUBLIC | AuditLog | PUBLIC.auditlog | false",
                "MixedSchema | AuditLog | MixedSchema.auditlog | true", "MixedSchema | AuditLog | MixedSchema.auditlog | false",
                "MixedSchema | Audit%_Log | MixedSchema.\"audit%_log\" | true", "MixedSchema | Audit%_Log | MixedSchema.\"audit%_log\" | false" })
        void generatedKeysUseStoredIdentifierSpelling(final String schema, final String storedTable, final String insertTable,
                final boolean generatedPrimaryKey) throws SQLException {
            final JdbcDataSource caseInsensitive = new JdbcDataSource();
            caseInsensitive.setURL("jdbc:h2:mem:key_case_" + UUID.randomUUID() + ";DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE");
            try (Connection conn = caseInsensitive.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE identity_row(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
                stmt.execute("CREATE SCHEMA IF NOT EXISTS \"" + schema + "\"");
                final String qualifiedTable = "\"" + schema + "\".\"" + storedTable + "\"";
                stmt.execute("CREATE TABLE " + qualifiedTable + "(code VARCHAR" + (generatedPrimaryKey ? "" : " PRIMARY KEY")
                        + ", created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, log_id BIGINT GENERATED ALWAYS AS IDENTITY"
                        + (generatedPrimaryKey ? " PRIMARY KEY" : "") + ", name VARCHAR)");
                stmt.execute("CREATE TABLE \"" + schema + "\".\"AuditOtherLog\"(code VARCHAR PRIMARY KEY, wrong_id BIGINT GENERATED ALWAYS AS IDENTITY)");
                final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, caseInsensitive);
                assertEquals(1L, generated.number(insertTable, "a", "one"));
                assertEquals("2", generated.text(insertTable, "b", "two"));
                assertEquals(3L, generated.optional(insertTable, "c", "three").get());
                assertEquals(List.of(4L), generated.batch(insertTable, List.of(Map.of("code", "d", "name", "four")), 1));
                assertEquals(List.of(5L, 6L, 7L), generated.batch(insertTable,
                        List.of(Map.of("code", "e", "name", "five"), Map.of("code", "f", "name", "six"), Map.of("code", "g", "name", "seven")), 2));
                try (ResultSet rows = stmt.executeQuery("SELECT COUNT(*), MAX(log_id) FROM " + qualifiedTable)) {
                    assertTrue(rows.next());
                    assertEquals(7L, rows.getLong(1));
                    assertEquals(7L, rows.getLong(2));
                }
            }
        }

        @Test
        void caseInsensitiveSpellingsOfTheDaoTableKeepTheEntityIdStrategy() throws SQLException {
            final JdbcDataSource caseInsensitive = new JdbcDataSource();
            caseInsensitive.setURL("jdbc:h2:mem:key_case_" + UUID.randomUUID() + ";DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE");
            try (Connection conn = caseInsensitive.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute(
                        "CREATE TABLE identity_row(created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
                stmt.execute(
                        "CREATE TABLE nullable_row(tenant_id BIGINT DEFAULT 7, row_id BIGINT GENERATED ALWAYS AS IDENTITY, match_key VARCHAR, payload VARCHAR, name VARCHAR)");
                final KeyDao keyDao = JdbcUtil.createDao(KeyDao.class, caseInsensitive);
                final IdentityRow row = existingRow(999L);
                assertEquals(1L, keyDao.copyTo("IDENTITY_ROW", row));
                assertEquals(1L, row.getId());
                final List<IdentityRow> rows = List.of(existingRow(998L), existingRow(999L));
                assertEquals(List.of(2L, 3L), keyDao.copyBatch("PUBLIC.Identity_Row", rows, 1));
                assertEquals(2L, rows.get(0).getId());
                assertEquals(3L, rows.get(1).getId());

                final Object compositeId = JdbcUtil.createDao(CompositeAuditDao.class, caseInsensitive).dynamic("NULLABLE_ROW", "own table");
                assertEquals(7L, ((EntityId) compositeId).<Long> get("tenantId"));
                assertEquals(1L, ((EntityId) compositeId).<Long> get("rowId"));
            }
        }

        @Test
        void quotedTablesKeepTheirDistinctKeyMetadata() throws SQLException {
            execute("CREATE TABLE \"AuditLog\"(code VARCHAR PRIMARY KEY, log_id BIGINT GENERATED ALWAYS AS IDENTITY(START WITH 10), name VARCHAR)");
            execute("CREATE TABLE \"auditlog\"(code VARCHAR PRIMARY KEY, other_id BIGINT GENERATED ALWAYS AS IDENTITY(START WITH 100), name VARCHAR)");
            final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, ds);
            assertEquals(10L, generated.number("\"AuditLog\"", "a", "upper"));
            assertEquals(100L, generated.number("\"auditlog\"", "b", "lower"));
            assertEquals(1L, count("\"AuditLog\""));
            assertEquals(1L, count("\"auditlog\""));
        }

        @ParameterizedTest
        @ValueSource(strings = { "supplied_key", "other_schema.supplied_key", "\"Supplied%_Key\"" })
        void suppliedPrimaryKeyDoesNotShadowGeneratedIdentity(final String table) throws SQLException {
            execute("CREATE TABLE " + table + "(code VARCHAR(20) DEFAULT 'fallback' PRIMARY KEY, created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, "
                    + "\"Log_Id\" BIGINT GENERATED ALWAYS AS IDENTITY, name VARCHAR, computed_name VARCHAR GENERATED ALWAYS AS (name))");
            execute("CREATE TABLE suppliedXkey(code VARCHAR PRIMARY KEY, wrong_id BIGINT GENERATED ALWAYS AS IDENTITY)");
            final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, ds);
            assertEquals(1L, generated.number(table, "c", "one"));
            assertEquals("2", generated.text(table, "d", "two"));
            assertEquals(3L, generated.optional(table, "e", "three").get());
            assertEquals(3L, count(table));
            try (Statement stmt = keeper.createStatement();
                 ResultSet row = stmt.executeQuery("SELECT code, \"Log_Id\" FROM " + table + " WHERE name = 'one'")) {
                assertTrue(row.next());
                assertEquals("c", row.getString(1));
                assertEquals(1L, row.getLong(2));
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 10 })
        void batchesReturnGeneratedIdentitiesInsteadOfSuppliedPrimaryKeys(final int batchSize) throws SQLException {
            execute("CREATE TABLE supplied_key(code VARCHAR PRIMARY KEY, log_id BIGINT GENERATED ALWAYS AS IDENTITY, name VARCHAR)");
            final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, ds);
            assertEquals(List.of(1L), generated.batch("supplied_key", List.of(Map.of("code", "a", "name", "one")), batchSize));
            assertEquals(List.of(2L, 3L, 4L), generated.batch("supplied_key",
                    List.of(Map.of("code", "b", "name", "two"), Map.of("code", "c", "name", "three"), Map.of("code", "d", "name", "four")), batchSize));
            assertEquals(4L, count("supplied_key"));
        }

        @Test
        void uniqueComputedColumnCanBeReturnedForASuppliedPrimaryKey() throws SQLException {
            execute("CREATE TABLE supplied_key(code VARCHAR PRIMARY KEY, log_id VARCHAR GENERATED ALWAYS AS (name), name VARCHAR)");
            final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, ds);
            assertEquals("generated value", generated.text("supplied_key", "supplied", "generated value"));
        }

        @Test
        void generatedPrimaryKeyStillWinsOverOtherGeneratedColumns() throws SQLException {
            execute("CREATE TABLE generated_primary(log_id VARCHAR GENERATED ALWAYS AS (name) PRIMARY KEY, "
                    + "other_id BIGINT GENERATED ALWAYS AS IDENTITY, name VARCHAR)");
            assertEquals("generated value", JdbcUtil.createDao(GeneratedColumnDao.class, ds).generatedPrimary("generated value"));
        }

        @ParameterizedTest
        @ValueSource(strings = { "", ", first_id BIGINT GENERATED ALWAYS AS IDENTITY, second_id BIGINT GENERATED ALWAYS AS IDENTITY",
                ", first_value VARCHAR GENERATED ALWAYS AS (name), second_value VARCHAR GENERATED ALWAYS AS (UPPER(name))" })
        void unresolvedGeneratedColumnsWithASuppliedPrimaryKeyFailBeforeWriting(final String extraColumns) throws SQLException {
            execute("CREATE TABLE supplied_key(code VARCHAR DEFAULT 'default key' PRIMARY KEY, name VARCHAR" + extraColumns + ")");
            final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, ds);
            final SQLException error = assertThrows(SQLException.class, () -> generated.number("supplied_key", "c", "one"));
            assertTrue(error.getMessage().contains("generated key"));
            assertThrows(SQLException.class, () -> generated.text("supplied_key", "c", "one"));
            assertThrows(SQLException.class, () -> generated.optional("supplied_key", "c", "one"));
            assertThrows(SQLException.class,
                    () -> generated.batch("supplied_key", List.of(Map.of("code", "a", "name", "one"), Map.of("code", "b", "name", "two")), 1));
            assertEquals(0L, count("supplied_key"));
        }

        @ParameterizedTest
        @ValueSource(strings = { "unknown", "unsupported", "unimplemented", "null" })
        void missingGenerationMetadataForAKnownPrimaryKeyFailsBeforeWriting(final String mode) throws SQLException {
            execute("CREATE TABLE supplied_key(code VARCHAR PRIMARY KEY, log_id BIGINT GENERATED ALWAYS AS IDENTITY, name VARCHAR)");
            final JdbcDataSource wrapped = spy(ds);
            doAnswer(call -> {
                final Connection realConnection = ds.getConnection();
                final Connection connection = spy(realConnection);
                final DatabaseMetaData realMetadata = realConnection.getMetaData();
                final DatabaseMetaData metadata = spy(realMetadata);
                doReturn(metadata).when(connection).getMetaData();
                doAnswer(columnsCall -> {
                    if (mode.equals("null")) {
                        return null;
                    }
                    if (mode.equals("unimplemented")) {
                        throw new UnsupportedOperationException("generation flags unavailable");
                    }
                    final ResultSet columns = spy(realMetadata.getColumns(columnsCall.getArgument(0), columnsCall.getArgument(1), columnsCall.getArgument(2),
                            columnsCall.getArgument(3)));
                    if (mode.equals("unknown")) {
                        doReturn("").when(columns).getString("IS_AUTOINCREMENT");
                        doReturn("").when(columns).getString("IS_GENERATEDCOLUMN");
                    } else {
                        doThrow(new SQLFeatureNotSupportedException("generation flags unavailable")).when(columns).getString("IS_GENERATEDCOLUMN");
                    }
                    return columns;
                }).when(metadata).getColumns(any(), anyString(), anyString(), isNull());
                return connection;
            }).when(wrapped).getConnection();
            final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, wrapped);
            assertThrows(SQLException.class, () -> generated.number("supplied_key", "c", "one"));
            assertEquals(0L, count("supplied_key"));
        }

        @ParameterizedTest
        @ValueSource(strings = { "empty", "unsupported", "legacy", "unimplemented", "0A000", "HYC00", "S1C00", "null" })
        void unavailablePrimaryKeyMetadataUsesOnlyUnambiguousDriverKeys(final String mode) throws SQLException {
            execute("CREATE TABLE fallback_row(log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            final JdbcDataSource wrapped = spy(ds);
            doAnswer(call -> {
                final Connection realConnection = ds.getConnection();
                final Connection connection = spy(realConnection);
                final DatabaseMetaData realMetadata = realConnection.getMetaData();
                final DatabaseMetaData metadata = spy(realMetadata);
                doReturn(metadata).when(connection).getMetaData();
                doAnswer(keysCall -> switch (mode) {
                    case "empty" -> realMetadata.getPrimaryKeys(realConnection.getCatalog(), "PUBLIC", "MISSING_METADATA_TABLE");
                    case "unsupported" -> throw new SQLFeatureNotSupportedException("primary-key metadata unavailable");
                    case "legacy" -> throw new AbstractMethodError("primary-key metadata unavailable");
                    case "unimplemented" -> throw new UnsupportedOperationException("primary-key metadata unavailable");
                    case "0A000", "HYC00", "S1C00" -> throw new SQLException("primary-key metadata unavailable", mode);
                    case "null" -> null;
                    default -> throw new AssertionError(mode);
                }).when(metadata).getPrimaryKeys(any(), any(), any());
                return connection;
            }).when(wrapped).getConnection();
            final KeyDao fallback = JdbcUtil.createDao(KeyDao.class, wrapped);
            assertEquals(1L, fallback.dynamic("fallback_row", "one"));
            final List<IdentityRow> rows = List.of(existingRow(998L), existingRow(999L));
            assertEquals(List.of(2L), fallback.copyBatch("fallback_row", rows.subList(0, 1), 1));
            assertEquals(List.of(3L, 4L), fallback.copyBatch("fallback_row", rows, 1));
            assertEquals(4L, count("fallback_row"));

            final SQLException error = assertThrows(SQLException.class, () -> fallback.dynamic("other_row", "ambiguous"));
            assertTrue(error.getMessage().contains("generated-key columns"));
            assertThrows(SQLException.class, () -> fallback.copyBatch("other_row", rows, 1));
            assertEquals(1L, count("other_row"));
            assertEquals(998L, rows.get(0).getId());
            assertEquals(999L, rows.get(1).getId());
        }

        @ParameterizedTest
        @CsvSource({ "COLUMN_NAME, , LOG_ID, false", "COLUMN_NAME, LOG_ID, '', false", "TABLE_CAT, current, ANOTHER_DB, false",
                "TABLE_SCHEM, PUBLIC, ANOTHER_SCHEMA, false", "TABLE_NAME, OTHER_ROW, ANOTHER_TABLE, false", "COLUMN_NAME, LOG_ID, LOG_ID, true",
                "TABLE_SCHEM, , PUBLIC, true", "TABLE_SCHEM, PUBLIC, , true", "TABLE_CAT, , current, true", "TABLE_CAT, current, , true" })
        void primaryKeyRowsMustIdentifyOneColumnOnOneTable(final String field, final String first, final String second, final boolean valid)
                throws SQLException {
            final JdbcDataSource wrapped = spy(ds);
            final ResultSet rows = mock(ResultSet.class);
            doReturn(true, true, false).when(rows).next();
            doReturn("LOG_ID").when(rows).getString("COLUMN_NAME");
            doReturn("OTHER_ROW").when(rows).getString("TABLE_NAME");
            doReturn("current".equals(first) ? keeper.getCatalog() : first, "current".equals(second) ? keeper.getCatalog() : second).when(rows)
                    .getString(field);
            doAnswer(call -> {
                final Connection real = ds.getConnection();
                final Connection connection = spy(real);
                final DatabaseMetaData metadata = spy(real.getMetaData());
                doReturn(metadata).when(connection).getMetaData();
                doReturn(rows).when(metadata).getPrimaryKeys(any(), any(), any());
                return connection;
            }).when(wrapped).getConnection();

            final KeyDao wrappedDao = JdbcUtil.createDao(KeyDao.class, wrapped);
            if (valid) {
                assertEquals(1L, wrappedDao.dynamic("other_row", "one"));
                assertEquals(1L, count("other_row"));
            } else {
                assertThrows(SQLException.class, () -> wrappedDao.dynamic("other_row", "one"));
                assertEquals(0L, count("other_row"));
            }
            verify(rows).close();
        }

        @ParameterizedTest
        @CsvSource({ "keys, same", "keys, distinct", "keys, close", "keys, connection", "columns, same", "columns, distinct", "columns, close" })
        void metadataFailuresDoNotHideTheOriginalErrorOrAllowWrites(final String step, final String mode) throws SQLException {
            execute("CREATE TABLE fallback_row(log_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            final JdbcDataSource wrapped = spy(ds);
            final SQLException primary = new SQLException("metadata read", "08006");
            final SQLException close = mode.equals("same") ? primary : new SQLFeatureNotSupportedException("cursor close");
            final ResultSet rows = mock(ResultSet.class);
            if (!mode.equals("close")) {
                doThrow(primary).when(rows).next();
            }
            doThrow(close).when(rows).close();
            doAnswer(call -> {
                final Connection real = ds.getConnection();
                final Connection connection = spy(real);
                final DatabaseMetaData metadata = spy(real.getMetaData());
                doReturn(metadata).when(connection).getMetaData();
                if (mode.equals("connection")) {
                    doThrow(primary).when(metadata).getPrimaryKeys(any(), any(), any());
                } else if (step.equals("keys")) {
                    doReturn(rows).when(metadata).getPrimaryKeys(any(), any(), any());
                } else {
                    doReturn(rows).when(metadata).getColumns(any(), any(), any(), isNull());
                }
                return connection;
            }).when(wrapped).getConnection();

            final KeyDao fallback = JdbcUtil.createDao(KeyDao.class, wrapped);
            final SQLException failure = assertThrows(SQLException.class, () -> fallback.dynamic("fallback_row", "one"));
            final Throwable cause = step.equals("keys") ? failure : failure.getCause();
            assertSame(mode.equals("close") ? close : primary, cause);
            assertEquals(mode.equals("distinct") ? List.of(close) : List.of(), List.of(cause.getSuppressed()));
            if (!mode.equals("connection")) {
                verify(rows).close();
            }
            assertEquals(0L, count("fallback_row"));
        }

        @ParameterizedTest
        @ValueSource(strings = { "S_1", "S%1" })
        void schemaWildcardCharactersStayLiteralForPrimaryKeyLookup(final String schema) throws SQLException {
            execute("CREATE SCHEMA \"" + schema + "\"");
            execute("CREATE SCHEMA SX1");
            final String table = "\"" + schema + "\".key_probe";
            execute("CREATE TABLE " + table + "(code VARCHAR PRIMARY KEY, wrong_id BIGINT DEFAULT 999, "
                    + "right_id BIGINT GENERATED ALWAYS AS IDENTITY, name VARCHAR)");
            execute("CREATE TABLE SX1.key_probe(wrong_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR)");
            final GeneratedColumnDao generated = JdbcUtil.createDao(GeneratedColumnDao.class, ds);
            assertEquals(1L, generated.number(table, "a", "one"));
            assertEquals("2", generated.text(table, "b", "two"));
            assertEquals(List.of(3L, 4L), generated.batch(table, List.of(Map.of("code", "c", "name", "three"), Map.of("code", "d", "name", "four")), 1));
            assertEquals(4L, count(table));
            assertEquals(0L, count("SX1.key_probe"));
        }

        private IdentityRow existingRow(final long id) {
            final IdentityRow row = new IdentityRow();
            row.setId(id);
            row.setName("copy " + id);
            return row;
        }

        @ParameterizedTest
        @CsvSource({ "automatic, 1", "selected, 1", "sql, 1", "mixed, 1", "annotated, 1", "automatic, 3", "mixed, 3", "annotated, 3" })
        void defaultKeyInOneChunkKeepsItsPositionAcrossTheWholeGroup(final String mode, final int batchSize) throws SQLException {
            execute("ALTER TABLE identity_row ALTER COLUMN id BIGINT GENERATED BY DEFAULT AS IDENTITY(START WITH 0)");
            final IdentityRow first = new IdentityRow();
            first.setName("first");
            final IdentityRow second = new IdentityRow();
            second.setName("second");
            final List<IdentityRow> rows = mode.equals("mixed") ? List.of(first, second, existingRow(42L)) : List.of(first, second);
            final List<Long> expected = mode.equals("mixed") ? List.of(0L, 1L, 42L) : List.of(0L, 1L);

            final List<Long> keys = switch (mode) {
                case "selected" -> dao.batchInsert(rows, List.of("name"), batchSize);
                case "sql" -> dao.batchInsert("INSERT INTO identity_row(name) VALUES (:name)", rows, batchSize);
                case "annotated" -> dao.copyBatch("identity_row", rows, batchSize);
                default -> dao.batchInsert(rows, batchSize);
            };
            assertEquals(expected, keys);
            assertEquals(expected, rows.stream().map(IdentityRow::getId).toList());
            assertEquals(1L, count("identity_row WHERE id = 0 AND name = 'first'"));
            assertEquals(1L, count("identity_row WHERE id = 1 AND name = 'second'"));
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 2 })
        void allDefaultKeysKeepTheOriginalEntityIds(final int batchSize) throws SQLException {
            final List<IdentityRow> rows = List.of(existingRow(100L), existingRow(200L));
            final DefaultKeysDao defaults = JdbcUtil.createDao(DefaultKeysDao.class, ds);
            assertEquals(List.of(100L, 200L), defaults.batchInsert(rows, List.of("name"), batchSize));
            assertEquals(List.of(100L, 200L), rows.stream().map(IdentityRow::getId).toList());
            assertEquals(2L, count("identity_row"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void rollbackRestoresEveryKeyIncludingAZeroInItsOwnChunk(final boolean annotated) throws SQLException {
            execute("ALTER TABLE identity_row ALTER COLUMN id BIGINT GENERATED ALWAYS AS IDENTITY(START WITH 0)");
            final List<IdentityRow> rows = List.of(new IdentityRow(), new IdentityRow());
            final SqlTransaction transaction = JdbcUtil.beginTransaction(ds);
            try {
                assertEquals(List.of(0L, 1L), annotated ? dao.copyBatch("identity_row", rows, 1) : dao.batchInsert(rows, 1));
                assertEquals(List.of(0L, 1L), rows.stream().map(IdentityRow::getId).toList());
            } finally {
                transaction.rollback();
            }
            assertNull(rows.getFirst().getId());
            assertNull(rows.getLast().getId());
            assertEquals(0L, count("identity_row"));
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 10 })
        void scalarBatchKeysKeepNullAndZeroSlotsIfAnyKeyIsSet(final int batchSize) throws SQLException {
            execute("CREATE TABLE text_row(log_id BIGINT GENERATED ALWAYS AS (CAST(name AS BIGINT)), name VARCHAR)");
            final AuditInserts audit = auditDao(false);
            assertEquals(Arrays.asList(null, 1L, 0L), audit.numericTextKeys(Arrays.asList(null, "1", "0"), batchSize));
            assertEquals(List.of(), audit.numericTextKeys(Arrays.asList(null, "0"), batchSize));
            assertEquals(5L, count("text_row"));
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 3 })
        void aScalarBatchReturnsOnlyTheKeysActuallySuppliedByTheDriver(final int batchSize) throws SQLException {
            assertEquals(List.of(1L, 2L), dao.conditionalBatch(List.of("yes", "no", "yes"), batchSize));
            assertEquals(2L, count("identity_row"));
        }

        @Test
        void crossTableEntityArgumentsNeverReceiveTheDestinationId() throws SQLException {
            final IdentityRow row = existingRow(999L);
            dao.copy(row);
            assertEquals(999L, row.getId());
            assertEquals(2L, dao.copyTo("other_row", row));
            assertEquals(999L, row.getId());
            assertEquals(1L, dao.copyTo("identity_row", row));
            assertEquals(1L, row.getId());
            assertEquals(3L, dao.copyTo("PUBLIC.other_row", row));
            assertEquals(1L, row.getId());
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 10 })
        void crossTableEntityBatchesKeepInputIds(final int batchSize) throws SQLException {
            final List<IdentityRow> rows = List.of(existingRow(998L), existingRow(999L));
            assertEquals(List.of(1L), dao.copyBatch("other_row", rows.subList(0, 1), batchSize));
            assertEquals(List.of(2L, 3L), dao.copyBatch("other_row", rows, batchSize));
            dao.copyBatchVoid(rows, batchSize);
            assertEquals(998L, rows.get(0).getId());
            assertEquals(999L, rows.get(1).getId());
            assertEquals(List.of(1L, 2L), dao.copyBatch("identity_row", rows, batchSize));
            assertEquals(1L, rows.get(0).getId());
            assertEquals(2L, rows.get(1).getId());
            assertEquals(5L, count("other_row"));
        }

        @Test
        void crossTableCompositeKeysAreRejectedBeforeWriting() throws SQLException {
            execute("CREATE TABLE composite_other(a BIGINT DEFAULT 7, b BIGINT GENERATED ALWAYS AS IDENTITY, name VARCHAR, PRIMARY KEY(a, b))");
            final SQLException error = assertThrows(SQLException.class, () -> dao.dynamic("composite_other", "ambiguous"));
            assertTrue(error.getMessage().contains("composite"));
            assertEquals(0L, count("composite_other"));
        }

        @Test
        void crossTableMultipleGeneratedValuesWithoutAKeyAreNotSilentlyConverted() throws SQLException {
            execute("CREATE TABLE ambiguous_other(created TIMESTAMP DEFAULT CURRENT_TIMESTAMP, sequence_value BIGINT GENERATED ALWAYS AS IDENTITY, name VARCHAR)");
            final SQLException error = assertThrows(SQLException.class, () -> dao.dynamic("ambiguous_other", "ambiguous"));
            assertTrue(error.getMessage().contains("generated-key columns"));
            final List<IdentityRow> rows = List.of(existingRow(998L), existingRow(999L));
            assertThrows(SQLException.class, () -> dao.copyBatch("ambiguous_other", rows, 1));
            assertEquals(1L, count("ambiguous_other"));
            assertEquals(998L, rows.get(0).getId());
            assertEquals(999L, rows.get(1).getId());
        }

        @Test
        void crossTableEntityCopiesIgnoreCompositeAndCustomExtractors() throws SQLException {
            final NullableRow composite = new NullableRow();
            composite.setTenantId(7L);
            composite.setRowId(999L);
            composite.setPayload("copy");
            final CompositeAuditDao compositeDao = JdbcUtil.createDao(CompositeAuditDao.class, ds);
            compositeDao.copy(composite);
            compositeDao.copyBatch(List.of(composite, composite));
            assertEquals(7L, composite.getTenantId());
            assertEquals(999L, composite.getRowId());

            final IdentityRow custom = existingRow(998L);
            assertEquals(4L, JdbcUtil.createDao(CustomKeyDao.class, ds).copy(custom));
            assertEquals(998L, custom.getId());
        }

        @Test
        void crossTableCopiesDoNotRegisterAnEntityIdRollback() throws SQLException {
            final IdentityRow row = existingRow(999L);
            final SqlTransaction transaction = JdbcUtil.beginTransaction(ds);
            try {
                assertEquals(1L, dao.copyTo("other_row", row));
                assertEquals(999L, row.getId());
                row.setId(1000L);
            } finally {
                transaction.rollback();
            }
            assertEquals(1000L, row.getId());
            assertEquals(0L, count("other_row"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void crossTableScalarAndOptionalKeysIgnoreTheCompositeDaoId(final boolean recordId) throws SQLException {
            final AuditInserts audit = auditDao(recordId);
            assertEquals(1L, audit.log("named"));
            assertEquals(2L, audit.logOptional("positional").get());
            assertEquals(3, audit.logNarrow("converted"));
            audit.logObject("object");
            audit.logInterface("interface");
            assertEquals(5L, count("other_row"));
        }

        @ParameterizedTest
        @CsvSource({ "false, 1", "false, 2", "false, 10", "true, 1", "true, 2", "true, 10" })
        void crossTableBatchKeysCoverNamedPositionalAndChunkedCalls(final boolean recordId, final int batchSize) throws SQLException {
            final AuditInserts audit = auditDao(recordId);
            assertEquals(List.of(), audit.logBatch(null, batchSize));
            assertEquals(List.of(), audit.logBatch(List.of(), batchSize));
            assertEquals(List.of(1L), audit.logBatch(List.of("one"), batchSize));
            assertEquals(List.of(2L, 3L, 4L), audit.logBatch(List.of("two", "three", "four"), batchSize));
            assertEquals(List.of(5), audit.logNamedBatch(List.of(Map.of("name", "five")), batchSize));
            assertEquals(List.of(6, 7, 8), audit.logNamedBatch(List.of(Map.of("name", "six"), Map.of("name", "seven"), Map.of("name", "eight")), batchSize));
            assertEquals(8L, count("other_row"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void crossTableMissingAndZeroKeysUseTheReturnedValue(final boolean recordId) throws SQLException {
            execute("CREATE TABLE plain_row(name VARCHAR)");
            execute("CREATE TABLE zero_row(log_id BIGINT GENERATED ALWAYS AS IDENTITY(START WITH 0), name VARCHAR)");
            final AuditInserts audit = auditDao(recordId);
            assertFalse(audit.noKey("no key").isPresent());
            assertEquals(List.of(), audit.noKeys(List.of("no", "keys")));
            assertFalse(audit.zeroKey("zero").isPresent());
            execute("ALTER TABLE zero_row ALTER COLUMN log_id RESTART WITH 0");
            assertEquals(List.of(), audit.zeroKeys(List.of("zero again")));
            assertEquals(List.of(1L, 2L), audit.zeroKeys(List.of("one", "two")));
            assertEquals(3L, count("plain_row"));
            assertEquals(4L, count("zero_row"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void dynamicDestinationsKeepTheEntityIdStrategyOnlyForTheDaoTable(final boolean recordId) throws SQLException {
            execute("CREATE TABLE nullable_row(tenant_id BIGINT DEFAULT 7, row_id BIGINT GENERATED ALWAYS AS IDENTITY, match_key VARCHAR, payload VARCHAR, name VARCHAR)");
            final AuditInserts audit = auditDao(recordId);
            final Object first = audit.dynamic("nullable_row", "own table");
            if (recordId) {
                assertEquals(new CompositeKey(7L, 1L), first);
            } else {
                assertEquals(7L, ((EntityId) first).<Long> get("tenantId"));
                assertEquals(1L, ((EntityId) first).<Long> get("rowId"));
            }
            assertEquals(1L, audit.dynamic("other_row", "other table"));
            final Object second = audit.dynamic("PUBLIC.nullable_row", "own table again");
            if (recordId) {
                assertEquals(new CompositeKey(7L, 2L), second);
            } else {
                assertEquals(2L, ((EntityId) second).<Long> get("rowId"));
            }
        }

        @Test
        void customEntityExtractorDoesNotReadOtherTablesKeys() throws SQLException {
            execute("CREATE TABLE text_row(log_id VARCHAR GENERATED ALWAYS AS (name), name VARCHAR)");
            final CustomKeyDao custom = JdbcUtil.createDao(CustomKeyDao.class, ds);
            assertEquals(1001L, custom.ownTable("own"));
            assertEquals(1L, custom.log("other"));
            assertEquals(List.of(2L, 3L), custom.logBatch(List.of("other again", "another"), 1));
            assertEquals("a text key", custom.textKey("a text key"));
            assertEquals(1002L, custom.ownTable("own again"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void crossTableTextKeysAreNotReadThroughTheDaoIdType(final boolean recordId) throws SQLException {
            execute("CREATE TABLE text_row(log_id VARCHAR GENERATED ALWAYS AS (name), name VARCHAR)");
            assertEquals("a nonnumeric key", auditDao(recordId).textKey("a nonnumeric key"));
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void crossTableBatchKeyConversionFailsBeforeCommit(final int batchSize) throws SQLException {
            execute("CREATE TABLE text_row(log_id VARCHAR GENERATED ALWAYS AS (name), name VARCHAR)");
            final AuditInserts audit = auditDao(false);
            assertThrows(NumberFormatException.class, () -> audit.numericTextKeys(List.of("1", "not a number"), batchSize));
            assertEquals(0L, count("text_row"));
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void scalarBatchKeyConversionForTheEntityTableAlsoPrecedesCommit(final int batchSize) throws SQLException {
            execute("CREATE TABLE text_row(id VARCHAR GENERATED ALWAYS AS (name) PRIMARY KEY, name VARCHAR)");
            final TextRowDao text = JdbcUtil.createDao(TextRowDao.class, ds);
            assertThrows(NumberFormatException.class, () -> text.numericKeys(List.of("1", "not a number"), batchSize));
            assertEquals(0L, count("text_row"));
            assertEquals(List.of(2L, 3L), text.numericKeys(List.of("2", "3"), batchSize));
        }

        @Test
        void scalarInsertsSelectTheEntityIdInsteadOfAnotherGeneratedColumn() throws SQLException {
            assertEquals(1L, dao.named("named"));
            assertEquals(2L, dao.positional("positional"));
            assertEquals(3L, dao.optional("opt", "ional").get());
            assertEquals(4L, dao.quoted("quoted"));
            assertEquals("optional", dao.get(3L).get().getName());
        }

        @Test
        void insertDestinationIgnoresCtesAndQuotedInsertText() throws ReflectiveOperationException {
            final Method target = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
            target.setAccessible(true);
            assertEquals("identity_row", target.invoke(null,
                    "WITH seed AS (INSERT INTO other_row(name) VALUES ('INSERT INTO decoy') RETURNING name) INSERT INTO identity_row(name) SELECT name FROM seed"));
            assertEquals("identity_row", target.invoke(null, "(INSERT INTO identity_row(name) VALUES ('INTO other_row'))"));
        }

        @Test
        void insertDestinationWithoutIntoIsTheFirstNameAfterInsertAndItsModifiers() throws ReflectiveOperationException {
            final Method target = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
            target.setAccessible(true);

            assertEquals("identity_row", target.invoke(null, "INSERT identity_row(name) VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "INSERT LOW_PRIORITY IGNORE identity_row (name) VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "insert identity_row (name) value (?)"));
            assertEquals("`identity_row`", target.invoke(null, "INSERT `identity_row` SET name = ?"));
            assertEquals("dbo.identity_row", target.invoke(null, "INSERT TOP (5) PERCENT dbo.identity_row (name) SELECT name FROM src"));
            assertEquals("[dbo].[identity_row]", target.invoke(null, "INSERT [dbo] . [identity_row] WITH (TABLOCK) (name) OUTPUT inserted.id VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "INSERT identity_row DEFAULT VALUES"));
            assertEquals("identity_row", target.invoke(null, "WITH c AS (SELECT 'x' AS name) INSERT identity_row (name) SELECT name FROM c"));
            assertEquals("identity_row", target.invoke(null, "/* INSERT INTO other_row */ INSERT identity_row (name) VALUES ('INTO other_row')"));

            assertEquals("identity_row", target.invoke(null, "INSERT /*+ hint */ identity_row (name) VALUES (?)"));

            assertEquals("identity_row", target.invoke(null, "INSERT IGNORE INTO identity_row (name) VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "INSERT OR REPLACE INTO identity_row (name) VALUES (?)"));
            assertEquals("identity_row",
                    target.invoke(null, "INSERT ALL INTO identity_row (name) VALUES ('a') INTO other_row (name) VALUES ('b') SELECT 1 FROM dual"));
            assertEquals(null, target.invoke(null, "INSERT INTO"));
            assertEquals(null, target.invoke(null, "UPDATE identity_row SET name = ?"));
        }

        @Test
        void insertDestinationWithoutIntoIgnoresOutputIntoAndLaterStatements() throws ReflectiveOperationException {
            final Method target = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
            target.setAccessible(true);

            assertEquals("identity_row", target.invoke(null, "INSERT identity_row (name) OUTPUT inserted.id INTO audit_log(user_id) VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "INSERT TOP (5) identity_row OUTPUT inserted.id INTO audit_log SELECT name FROM src"));
            assertEquals("identity_row", target.invoke(null, "INSERT identity_row SET name = ?; INSERT INTO other_row (name) VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "INSERT identity_row SET name = ?;"));
            assertEquals("identity_row", target.invoke(null, "INSERT INTO identity_row (name) VALUES (?); INSERT INTO other_row (name) VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "SET NOCOUNT ON; INSERT identity_row (name) VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "INSERT identity_row (name) OUTPUT inserted.id VALUES (?)"));
            assertEquals("output", target.invoke(null, "INSERT output (name) VALUES (?)"));
        }

        @Test
        void insertDestinationWithoutIntoTakesTopForSqlServersModifierOnlyBeforeItsGroup() throws ReflectiveOperationException {
            final Method target = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
            target.setAccessible(true);

            assertEquals("top", target.invoke(null, "INSERT top (a) VALUES (?)"));
            assertEquals("top", target.invoke(null, "INSERT top (a) VALUE (?)"));
            assertEquals("top", target.invoke(null, "INSERT top (a) SELECT a FROM src"));
            assertEquals("top", target.invoke(null, "INSERT top SET a = ?"));
            assertEquals("top", target.invoke(null, "INSERT IGNORE top SET a = ?"));
            assertEquals("`top`", target.invoke(null, "INSERT `top` (a) VALUES (?)"));
            assertEquals("top.t", target.invoke(null, "INSERT top.t (a) VALUES (?)"));
            assertEquals("percent", target.invoke(null, "INSERT percent (a) VALUES (?)"));

            assertEquals("users", target.invoke(null, "INSERT TOP (5) users (name) VALUES (?)"));
            assertEquals("users", target.invoke(null, "INSERT TOP (5) PERCENT users (name) SELECT name FROM src"));
            assertEquals("users", target.invoke(null, "INSERT TOP(5) INTO users (name) SELECT name FROM src"));
            assertEquals("users", target.invoke(null, "INSERT TOP ((SELECT 5)) PERCENT INTO users (name) SELECT name FROM src"));

            assertEquals("top", target.invoke(null, "INSERT top (a) OUTPUT inserted.a VALUES (1)"));
            assertEquals("users", target.invoke(null, "INSERT TOP (5) users OUTPUT inserted.id SELECT name FROM src"));
        }

        @Test
        void insertDestinationWithoutIntoIgnoresALaterInsertAndAQueryInParenthesesAfterTop() throws ReflectiveOperationException {
            final Method target = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
            target.setAccessible(true);

            assertEquals("users", target.invoke(null, "INSERT users (a) EXEC p INSERT INTO audit (x) VALUES (1)"));
            assertEquals("users", target.invoke(null, "INSERT users (a) EXECUTE p INSERT audit (x) VALUES (1)"));
            assertEquals("users", target.invoke(null, "INSERT INTO users (a) EXEC p INSERT INTO audit (x) VALUES (1)"));
            assertEquals("audit", target.invoke(null, "EXEC p INSERT INTO audit (x) VALUES (1)"));

            assertEquals("top", target.invoke(null, "INSERT top (a) (SELECT 1) UNION (SELECT 2)"));
            assertEquals("top", target.invoke(null, "INSERT top (a) (SELECT 1)"));
            assertEquals("top", target.invoke(null, "INSERT top (a) (SELECT 1) INSERT INTO audit (x) VALUES (1)"));
            assertEquals("users", target.invoke(null, "INSERT TOP (5) users (name) EXEC p"));
            assertEquals("users", target.invoke(null, "INSERT TOP ((SELECT 5)) users (name) SELECT name FROM src"));
        }

        @Test
        void insertDestinationIsTheWholeTableVariableName() throws ReflectiveOperationException {
            final Method target = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
            target.setAccessible(true);

            assertEquals("@tv", target.invoke(null, "INSERT @tv (a) VALUES (?)"));
            assertEquals("@tv", target.invoke(null, "INSERT INTO @tv (a) VALUES (?)"));
            assertEquals("@tv", target.invoke(null, "INSERT @tv (a) OUTPUT inserted.a VALUES (?)"));
            assertEquals("identity_row", target.invoke(null, "INSERT identity_row (name) OUTPUT inserted.id INTO @log VALUES (?)"));
        }

        @Test
        void entityInsertWithoutIntoIntoAnotherTableDoesNotWriteBackItsKey() throws SQLException {
            final NoIntoDao noIntoDao = JdbcUtil.createDao(NoIntoDao.class, addingIntoBeforeH2(ds));

            final IdentityRow row = new IdentityRow();
            row.setName("copied");
            noIntoDao.copyRow(row);
            assertEquals(null, row.getId());
            assertEquals(1L, count("other_row"));
            assertEquals(0L, count("identity_row"));
        }

        @Test
        void entityInsertWithoutIntoWritesItsGeneratedKeyBack() throws SQLException {
            final NoIntoDao noIntoDao = JdbcUtil.createDao(NoIntoDao.class, addingIntoBeforeH2(ds));

            final IdentityRow row = new IdentityRow();
            row.setName("single");
            noIntoDao.insertRow(row);
            assertEquals(1L, row.getId());

            final IdentityRow returned = new IdentityRow();
            returned.setName("returned");
            assertEquals(2L, noIntoDao.insertRowReturningId(returned));
            assertEquals(2L, returned.getId());

            final IdentityRow first = new IdentityRow();
            first.setName("batch 1");
            final IdentityRow second = new IdentityRow();
            second.setName("batch 2");
            noIntoDao.insertRows(List.of(first, second));
            assertEquals(3L, first.getId());
            assertEquals(4L, second.getId());
            assertEquals("batch 2", dao.get(4L).get().getName());
        }

        private javax.sql.DataSource addingIntoBeforeH2(final javax.sql.DataSource target) {
            return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(DaoImplGeneratedKeyTest.class.getClassLoader(),
                    new Class<?>[] { javax.sql.DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
                        final Object result = invokeUnwrapped(target, dsMethod, dsArgs);

                        if (!(result instanceof final Connection conn)) {
                            return result;
                        }

                        return java.lang.reflect.Proxy.newProxyInstance(DaoImplGeneratedKeyTest.class.getClassLoader(), new Class<?>[] { Connection.class },
                                (connProxy, method, args) -> {
                                    if (method.getName().startsWith("prepare") && args != null && args[0] instanceof final String sql) {
                                        args[0] = sql.replaceFirst("^INSERT (?!INTO )", "INSERT INTO ");
                                    }

                                    return invokeUnwrapped(conn, method, args);
                                });
                    });
        }

        private Object invokeUnwrapped(final Object target, final Method method, final Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        }

        @Test
        void namedAndPositionalBatchesKeepKeySelectionAcrossChunks() throws SQLException {
            assertEquals(List.of(1L, 2L), dao.positionalBatch(List.of("a", "b"), 1));
            assertEquals(List.of(3L, 4L), dao.namedBatch(List.of(Map.of("name", "c"), Map.of("name", "d")), 1));
        }

        @Test
        void runtimeTableFragmentsSelectKeysForTheirActualDestination() throws SQLException {
            assertEquals(1L, dao.dynamic("identity_row", "entity"));
            assertEquals(1L, dao.dynamic("other_row", "other"));
            assertEquals(2L, dao.dynamic("identity_row", "entity again"));
            assertEquals(3L, dao.dynamic("PUBLIC.identity_row", "qualified entity"));
            assertEquals(1L, dao.otherSchema("same name, different schema"));
            assertEquals(1L, dao.dynamic("\"identity_row\"", "same spelling, different quoted case"));
        }

        @Test
        void qualifiedEntityTableUsesItsDeclaredKeyColumns() throws SQLException {
            final QualifiedDao qualified = JdbcUtil.createDao(QualifiedDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().targetTableName("PUBLIC.identity_row").build());

            assertEquals(1L, qualified.insertName("qualified"));
            final KeyDao unqualifiedSql = JdbcUtil.createDao(KeyDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().targetTableName("PUBLIC.identity_row").build());
            assertEquals(2L, unqualifiedSql.named("unqualified SQL for the qualified DAO"));
        }
    }

    // ---- Additional insertTargetTable, defensive byte[] rollback, primitive insert, VM error & snapshot tests ----

    @Table("gk_bin_entity")
    public static class DefensiveBinEntity {
        @Id
        private byte[] id;
        private String name;

        public byte[] getId() {
            return id == null ? null : id.clone();
        }

        public void setId(final byte[] id) {
            this.id = id == null ? null : id.clone();
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface DefensiveBinEntityDao extends UncheckedCrudDao<DefensiveBinEntity, byte[], DefensiveBinEntityDao> {
    }

    @Table("gk_prim_item")
    public static class PrimitiveInsertItem {
        @Id
        private Long id;
        private String name;
        private String code;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    public interface PrimitiveInsertDao extends CrudDao<PrimitiveInsertItem, Long, PrimitiveInsertDao> {
        @Query("INSERT INTO gk_prim_item (name, code) SELECT :name, :code FROM gk_prim_item WHERE 1 = 0")
        long insertNoOp(PrimitiveInsertItem entity) throws SQLException;
    }

    @Table("gk_vm_err")
    @AccessFieldByMethod
    public static class VmErrorRestoreEntity {
        static final AtomicBoolean THROW_ON_NULL_RESTORE = new AtomicBoolean();

        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            if (id == null && THROW_ON_NULL_RESTORE.compareAndSet(true, false)) {
                throw new StackOverflowError("restore-vm-error");
            }
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    static final AtomicLong VM_ERROR_NEXT_ID = new AtomicLong(100L);

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    public interface VmErrorBatchInsertDao extends CrudDao<VmErrorRestoreEntity, Long, VmErrorBatchInsertDao> {
        @Override
        default Long generateId() {
            return VM_ERROR_NEXT_ID.getAndIncrement();
        }
    }

    @AccessFieldByMethod
    public static class CountingIdEntity {
        @Id
        Long id;
        @Transient
        final transient AtomicInteger idGetterCalls = new AtomicInteger();

        public Long getId() {
            idGetterCalls.incrementAndGet();
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    @Test
    void insertTargetTableHandlesTopTableExecAndExecute() throws Exception {
        final Method insertTargetTable = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
        insertTargetTable.setAccessible(true);

        assertEquals("top", insertTargetTable.invoke(null, "INSERT top (a) EXEC dbo.p"));
        assertEquals("top", insertTargetTable.invoke(null, "INSERT top (a) EXECUTE dbo.p"));
        assertEquals("users", insertTargetTable.invoke(null, "INSERT TOP (10) users (a) EXEC dbo.p"));
    }

    @Nested
    @Tag("integration")
    class GeneratedKeyEdgeCaseIntegrationTests {
        private JdbcDataSource h2;
        private Connection keeper;

        @BeforeEach
        void setUp() throws SQLException {
            h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:gk_edge_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = h2.getConnection();
            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE gk_bin_entity (id VARBINARY(16) DEFAULT X'09080706' PRIMARY KEY, name VARCHAR(64))");
                st.execute("CREATE TABLE gk_prim_item (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64), code VARCHAR(64))");
                st.execute("CREATE TABLE gk_vm_err (id BIGINT PRIMARY KEY, name VARCHAR(64) NOT NULL)");
            }
        }

        @AfterEach
        void tearDown() throws SQLException {
            if (keeper != null) {
                try (Statement st = keeper.createStatement()) {
                    st.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @Test
        void rollbackRestoresGeneratedByteArrayIdEvenWithDefensiveCopyingGetter() {
            final DefensiveBinEntityDao binDao = JdbcUtil.createDao(DefensiveBinEntityDao.class, h2);
            final DefensiveBinEntity entity = new DefensiveBinEntity();
            entity.setName("binary-rollback");

            try (SqlTransaction tran = JdbcUtil.beginTransaction(h2)) {
                final byte[] generated = binDao.insert(entity);
                assertArrayEquals(new byte[] { 9, 8, 7, 6 }, generated);
                assertArrayEquals(new byte[] { 9, 8, 7, 6 }, entity.getId());
                tran.rollback();
            }

            assertNull(entity.getId());
        }

        @Test
        void customEntityInsertReturningPrimitiveLong_whenNoRowInsertedAndEntityIdNull_returnsZeroWithoutNpe() throws SQLException {
            final PrimitiveInsertDao dao = JdbcUtil.createDao(PrimitiveInsertDao.class, h2);
            final PrimitiveInsertItem entity = new PrimitiveInsertItem();
            entity.setName("ghost");
            entity.setCode("G0");
            assertEquals(0L, dao.insertNoOp(entity));
            assertNull(entity.getId());
        }

        @Test
        void batchInsert_virtualMachineErrorDuringRestoreGeneratedIdsPropagatesAndRollsBack() throws SQLException {
            VM_ERROR_NEXT_ID.set(100L);
            final VmErrorBatchInsertDao dao = JdbcUtil.createDao(VmErrorBatchInsertDao.class, h2);

            final VmErrorRestoreEntity first = new VmErrorRestoreEntity();
            first.setName("ok");

            final VmErrorRestoreEntity second = new VmErrorRestoreEntity();
            second.setName(null);

            VmErrorRestoreEntity.THROW_ON_NULL_RESTORE.set(true);
            try {
                final StackOverflowError vmError = assertThrows(StackOverflowError.class, () -> dao.batchInsert(List.of(first, second), 10));
                assertEquals("restore-vm-error", vmError.getMessage());
                assertTrue(Arrays.stream(vmError.getSuppressed()).anyMatch(SQLException.class::isInstance),
                        "Original SQLException must be attached as suppressed on VirtualMachineError");
            } finally {
                VmErrorRestoreEntity.THROW_ON_NULL_RESTORE.set(false);
            }

            try (Statement st = keeper.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM gk_vm_err")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
        }

        @Test
        void enclosingIdSnapshotGenerate_invokesIdGetterOnceBeforeGeneratorAndRestoresOnRollback() throws Exception {
            final Class<?> snapshotClass = Class.forName(DaoImpl.class.getName() + "$EnclosingIdSnapshot");
            final Constructor<?> ctor = snapshotClass.getDeclaredConstructor(DataSource.class, java.util.Collection.class, List.class, BeanInfo.class);
            ctor.setAccessible(true);
            final Method generate = snapshotClass.getDeclaredMethod("generate", Throwables.Runnable.class);
            generate.setAccessible(true);

            final BeanInfo beanInfo = ParserUtil.getBeanInfo(CountingIdEntity.class);
            final CountingIdEntity entity = new CountingIdEntity();
            entity.idGetterCalls.set(0);

            final AtomicInteger callsInsideGenerator = new AtomicInteger(-1);
            try (SqlTransaction tx = JdbcUtil.beginTransaction(h2)) {
                final Object snapshot = ctor.newInstance(h2, List.of(entity), List.of("id"), beanInfo);
                final Throwables.Runnable<SQLException> generator = () -> {
                    callsInsideGenerator.set(entity.idGetterCalls.get());
                    entity.setId(99L);
                };
                generate.invoke(snapshot, generator);
                assertEquals(1, callsInsideGenerator.get(), "EnclosingIdSnapshot.generate must capture initial IDs with a single getter pass");
                assertEquals(2, entity.idGetterCalls.get(), "afterWrite records written value in one additional getter pass");
                assertEquals(99L, entity.id);
                tx.rollback();
            }
            assertNull(entity.id, "Rolling back enclosing transaction must restore initial null ID via copyInitialValues()");
        }
    }

    // ---- Composite-ID isDefaultIdTester and custom INSERT branch coverage ----

    @Table("gk_comp_bean_row")
    public static class CompBeanRow {
        @Id
        private long partA;
        @Id
        private String partB;
        private String label;

        public long getPartA() {
            return partA;
        }

        public void setPartA(final long partA) {
            this.partA = partA;
        }

        public String getPartB() {
            return partB;
        }

        public void setPartB(final String partB) {
            this.partB = partB;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public static class CompBeanKey {
        private long partA;
        private String partB;

        public CompBeanKey() {
        }

        public CompBeanKey(final long partA, final String partB) {
            this.partA = partA;
            this.partB = partB;
        }

        public long getPartA() {
            return partA;
        }

        public void setPartA(final long partA) {
            this.partA = partA;
        }

        public String getPartB() {
            return partB;
        }

        public void setPartB(final String partB) {
            this.partB = partB;
        }
    }

    public interface CompBeanKeyDao extends CrudDao<CompBeanRow, CompBeanKey, CompBeanKeyDao> {
    }

    public static class SubIdentityRow extends IdentityRow {
    }

    @Table("gk_final_row")
    public static final class FinalIdentityRow {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface FinalEntityMarkerInsertDao extends Dao<FinalIdentityRow, FinalEntityMarkerInsertDao> {
        @Query("INSERT INTO gk_final_row (name) VALUES (:name)")
        void insertBySerializable(@Bind("name") Serializable arg) throws SQLException;
    }

    public interface MayInsertEntityVariantsDao extends CrudDao<IdentityRow, Long, MayInsertEntityVariantsDao> {
        @Query("INSERT INTO identity_row (name) VALUES (:name)")
        void insertSubclass(SubIdentityRow row) throws SQLException;

        @Query("INSERT INTO identity_row (name) VALUES (:name)")
        void insertMap(Map<String, Object> values) throws SQLException;

        @Query(value = "INSERT INTO identity_row (name) VALUES (?)", collectionAsSingleParameter = true)
        void insertCollectionAsSingle(java.util.Collection<String> values) throws SQLException;

        @Query(value = "INSERT INTO identity_row (name) VALUES (?)", collectionAsSingleParameter = true)
        void insertMarkerInterface(Runnable marker) throws SQLException;
    }

    public interface InvalidBatchInsertThreeParamsDao extends CrudDao<IdentityRow, Long, InvalidBatchInsertThreeParamsDao> {
        @Query(value = "INSERT INTO identity_row (name) VALUES (?)", batch = true)
        void badBatchInsert(List<String> rows, int batchSize, String extra) throws SQLException;
    }

    public interface InvalidOptionalWildcardInsertDao extends CrudDao<IdentityRow, Long, InvalidOptionalWildcardInsertDao> {
        @Query("INSERT INTO identity_row (name) VALUES (:name)")
        Optional<?> insertWildcard(IdentityRow row) throws SQLException;
    }

    public interface InvalidBatchWildcardInsertDao extends CrudDao<IdentityRow, Long, InvalidBatchWildcardInsertDao> {
        @Query(value = "INSERT INTO identity_row (name) VALUES (:name)", batch = true)
        List<?> batchInsertWildcard(List<IdentityRow> rows) throws SQLException;
    }

    @Table("gk_no_auto_prim")
    public static class NoAutoPrimRow {
        @Id
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface NoAutoPrimInsertDao extends CrudDao<NoAutoPrimRow, Long, NoAutoPrimInsertDao> {
        @Query("INSERT INTO gk_no_auto_prim (id, name) VALUES (:id, :name)")
        Optional<Long> insertReturningOptional(NoAutoPrimRow row) throws SQLException;

        @Query(value = "INSERT INTO gk_no_auto_prim (id, name) VALUES (:id, :name)", batch = true)
        ArrayList<Long> batchInsertReturningArrayList(List<NoAutoPrimRow> rows) throws SQLException;
    }

    public interface NoAutoBoxedInsertDao extends CrudDao<IdentityRow, Long, NoAutoBoxedInsertDao> {
        @Query("INSERT INTO gk_no_auto_boxed (name) VALUES (:name)")
        long insertReturningPrimitiveLong(IdentityRow row) throws SQLException;

        @Query(value = "INSERT INTO gk_no_auto_boxed (name) VALUES (:name)", batch = true)
        ArrayList<Long> batchInsertAuditReturningArrayList(List<String> names) throws SQLException;
    }

    @Nested
    class CustomInsertAndCompositeKeyBranchTests {

        @Test
        void compositeBeanKey_isDefaultIdTester_handlesNullPartialEntityIdAndFullBeanKeys() throws SQLException {
            final DataSource ds = mock(DataSource.class);
            final Connection conn = mock(Connection.class);
            final java.sql.PreparedStatement ps = mock(java.sql.PreparedStatement.class);
            final ResultSet genKeys = mock(ResultSet.class);
            final java.sql.ResultSetMetaData keyMeta = mock(java.sql.ResultSetMetaData.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.prepareStatement(anyString(), any(String[].class))).thenReturn(ps);
            when(ps.getConnection()).thenReturn(conn);
            when(ps.executeUpdate()).thenReturn(1);
            when(ps.getGeneratedKeys()).thenReturn(genKeys);
            when(genKeys.getMetaData()).thenReturn(keyMeta);

            final CompBeanKeyDao dao = JdbcUtil.createDao(CompBeanKeyDao.class, ds);

            // 1. Partial generated key (1 column -> EntityId with non-default partA=7)
            when(keyMeta.getColumnCount()).thenReturn(1);
            when(keyMeta.getColumnLabel(1)).thenReturn("part_a");
            when(genKeys.next()).thenReturn(true, false);
            when(genKeys.getObject(1)).thenReturn(7L);
            when(genKeys.getLong(1)).thenReturn(7L);
            final CompBeanRow rowPartial = new CompBeanRow();
            rowPartial.setPartB("B1");
            rowPartial.setLabel("partial");
            final CompBeanKey partialResult = dao.insert(rowPartial);
            assertEquals(7L, partialResult.getPartA());
            assertEquals("B1", partialResult.getPartB());

            // 2. Partial generated key with default value (partA=0 -> EntityId isDefault=true)
            when(genKeys.next()).thenReturn(true, false);
            when(genKeys.getObject(1)).thenReturn(0L);
            when(genKeys.getLong(1)).thenReturn(0L);
            final CompBeanRow rowPartialDefault = new CompBeanRow();
            rowPartialDefault.setPartA(5L);
            rowPartialDefault.setPartB("B2");
            rowPartialDefault.setLabel("partial-default");
            final CompBeanKey partialDefaultResult = dao.insert(rowPartialDefault);
            assertEquals(5L, partialDefaultResult.getPartA());
            assertEquals("B2", partialDefaultResult.getPartB());

            // 3. Full generated composite key bean with all default values (partA=0, partB=null)
            when(keyMeta.getColumnCount()).thenReturn(2);
            when(keyMeta.getColumnLabel(1)).thenReturn("part_a");
            when(keyMeta.getColumnLabel(2)).thenReturn("part_b");
            when(genKeys.next()).thenReturn(true, false);
            when(genKeys.getObject(1)).thenReturn(0L);
            when(genKeys.getLong(1)).thenReturn(0L);
            when(genKeys.getObject(2)).thenReturn(null);
            when(genKeys.getString(2)).thenReturn(null);
            final CompBeanRow rowFullDefault = new CompBeanRow();
            rowFullDefault.setPartA(9L);
            rowFullDefault.setPartB("B3");
            rowFullDefault.setLabel("full-default");
            final CompBeanKey fullDefaultResult = dao.insert(rowFullDefault);
            assertEquals(9L, fullDefaultResult.getPartA());
            assertEquals("B3", fullDefaultResult.getPartB());

            // 4. Full generated composite key bean with non-default values
            when(genKeys.next()).thenReturn(true, false);
            when(genKeys.getObject(1)).thenReturn(11L);
            when(genKeys.getLong(1)).thenReturn(11L);
            when(genKeys.getObject(2)).thenReturn("GEN");
            when(genKeys.getString(2)).thenReturn("GEN");
            final CompBeanRow rowFull = new CompBeanRow();
            rowFull.setLabel("full");
            final CompBeanKey fullResult = dao.insert(rowFull);
            assertEquals(11L, fullResult.getPartA());
            assertEquals("GEN", fullResult.getPartB());
        }

        @Test
        void customInsertValidation_rejectsThreeParamBatchAndWildcardReturnTypes_andAcceptsMayInsertVariants() {
            final DataSource ds = mock(DataSource.class);

            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidBatchInsertThreeParamsDao.class, ds));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidOptionalWildcardInsertDao.class, ds));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidBatchWildcardInsertDao.class, ds));

            final FinalEntityMarkerInsertDao finalDao = JdbcUtil.createDao(FinalEntityMarkerInsertDao.class, ds);
            final MayInsertEntityVariantsDao variantsDao = JdbcUtil.createDao(MayInsertEntityVariantsDao.class, ds);
            assertTrue(finalDao != null && variantsDao != null);
        }

        @Test
        @Tag("integration")
        void customInsert_withoutGeneratedKeys_handlesOptionalDefaultFilterNullEntityIdAndArrayListReturn() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:gk_no_gen_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE gk_no_auto_prim (id BIGINT PRIMARY KEY, name VARCHAR(64))");
                st.execute("CREATE TABLE gk_no_auto_boxed (name VARCHAR(64))");

                final NoAutoPrimInsertDao primDao = JdbcUtil.createDao(NoAutoPrimInsertDao.class, ds);

                // Non-default explicit ID without generated key -> Optional present
                final NoAutoPrimRow explicit = new NoAutoPrimRow();
                explicit.setId(42L);
                explicit.setName("explicit");
                assertEquals(Optional.of(42L), primDao.insertReturningOptional(explicit));

                // Default (0L) ID without generated key -> Optional.empty via !isDefaultIdTester filter
                final NoAutoPrimRow defaultZero = new NoAutoPrimRow();
                defaultZero.setId(0L);
                defaultZero.setName("zero");
                assertEquals(Optional.empty(), primDao.insertReturningOptional(defaultZero));

                // Batch insert declaring ArrayList<Long> when generated keys come back empty (List.of())
                final NoAutoPrimRow batchRow = new NoAutoPrimRow();
                batchRow.setId(100L);
                batchRow.setName("b1");
                final ArrayList<Long> batchIds = primDao.batchInsertReturningArrayList(List.of(batchRow));
                assertEquals(List.of(100L), batchIds);

                // Custom single insert returning primitive long when entity ID is null and no key returned -> 0L
                final NoAutoBoxedInsertDao boxedDao = JdbcUtil.createDao(NoAutoBoxedInsertDao.class, ds);
                final IdentityRow nullIdRow = new IdentityRow();
                nullIdRow.setName("no-key");
                assertEquals(0L, boxedDao.insertReturningPrimitiveLong(nullIdRow));

                // Non-entity batch insert returning ArrayList<Long> when finishBatch returns List.of() -> converts to ArrayList
                final ArrayList<Long> auditIds = boxedDao.batchInsertAuditReturningArrayList(List.of("a1"));
                assertTrue(auditIds instanceof ArrayList);
                assertTrue(auditIds.isEmpty());

                st.execute("SHUTDOWN");
            }
        }
    }
}
