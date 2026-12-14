package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.CrudDao;

class DaoImplGeneratedKeyMetadataTest extends DaoImplAnnotatedQueryTestSupport {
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
    void suppliedPrimaryKey_selectsTheOnlyIdentityOrComputedColumn(final String identity, final String computed, final String checksum, final String expected)
            throws SQLException {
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
            "TOP (name) OUTPUT inserted.id INTO tracking, TOP", "audit OUTPUT inserted.id INTO tracking, audit", "@audit OUTPUT inserted.id INTO @log, @audit",
            "x OUTPUT inserted.id INTO @log, x" })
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
}
