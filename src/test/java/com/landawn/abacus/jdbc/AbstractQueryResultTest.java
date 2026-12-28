package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import javax.sql.DataSource;
import javax.sql.rowset.serial.SerialBlob;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.OptionalBoolean;
import com.landawn.abacus.util.u.OptionalByte;
import com.landawn.abacus.util.u.OptionalChar;
import com.landawn.abacus.util.u.OptionalDouble;
import com.landawn.abacus.util.u.OptionalFloat;
import com.landawn.abacus.util.u.OptionalInt;
import com.landawn.abacus.util.u.OptionalLong;
import com.landawn.abacus.util.u.OptionalShort;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

class AbstractQueryResultTest extends AbstractQueryTestSupport {

    @Test
    void ifExists_emptyResults_skipBothConsumersAndMetadata() throws SQLException {
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet second = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(first, second);
        final Jdbc.RowConsumer consumer = Mockito.mock(Jdbc.RowConsumer.class);
        final Jdbc.BiRowConsumer withLabels = Mockito.mock(Jdbc.BiRowConsumer.class);

        try (TestQuery reusable = query.closeAfterExecution(false)) {
            reusable.ifExists(consumer);
            reusable.ifExists(withLabels);
        }

        Mockito.verifyNoInteractions(consumer, withLabels);
        verify(second, never()).getMetaData();
        verify(first).close();
        verify(second).close();
        verify(preparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void noneMatch_labelAwareFilter_returnsTheOppositeOfTheMatch(final boolean matches) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("name");
        when(rs.next()).thenReturn(true, false);

        assertEquals(!matches, query.noneMatch((row, labels) -> {
            assertEquals(List.of("name"), labels);
            return matches;
        }));
        verify(rs, Mockito.times(matches ? 1 : 2)).next();
        verify(rs).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "integer", "decimal", "date", "time", "timestamp", "bytes", "string", "type" })
    void emptyResultDiffersFromASqlNullAndBothCursorsAreClosed(final String kind) throws SQLException {
        final ResultSet empty = Mockito.mock(ResultSet.class);
        final ResultSet nullRow = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(empty, nullRow);
        when(nullRow.next()).thenReturn(true, false);
        when(nullRow.wasNull()).thenReturn(true);
        final Throwables.Function<TestQuery, Nullable<?>, SQLException> read = switch (kind) {
            case "integer" -> TestQuery::queryForBigInteger;
            case "decimal" -> TestQuery::queryForBigDecimal;
            case "date" -> TestQuery::queryForDate;
            case "time" -> TestQuery::queryForTime;
            case "timestamp" -> TestQuery::queryForTimestamp;
            case "bytes" -> TestQuery::queryForBytes;
            case "string" -> TestQuery::queryForString;
            case "type" -> q -> q.queryForSingleValue(Type.of(String.class));
            default -> throw new AssertionError(kind);
        };
        try (TestQuery reusable = query.closeAfterExecution(false)) {
            assertTrue(read.apply(reusable).isEmpty());
            verify(empty).close();
            final Nullable<?> value = read.apply(reusable);
            assertTrue(value.isPresent());
            assertNull(value.get());
            verify(nullRow).close();
            verify(preparedStatement, never()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "byte", "float", "double" })
    void primitiveScalar_emptyCursorReturnsAnEmptyOptionalAndClosesTheQuery(final String type) throws SQLException {
        final ResultSet empty = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(empty);

        switch (type) {
            case "byte" -> assertEquals(OptionalByte.empty(), query.queryForByte());
            case "float" -> assertEquals(OptionalFloat.empty(), query.queryForFloat());
            case "double" -> assertEquals(OptionalDouble.empty(), query.queryForDouble());
            default -> throw new AssertionError(type);
        }

        verify(empty).next();
        verify(empty).close();
        verify(preparedStatement).close();
    }

    @Test
    void nonNullScalarAllowsNoResultButRejectsANullRowAndClosesBothCursors() throws SQLException {
        final ResultSet empty = Mockito.mock(ResultSet.class);
        final ResultSet nullRow = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(empty, nullRow);
        when(nullRow.next()).thenReturn(true, false);
        try (TestQuery reusable = query.closeAfterExecution(false)) {
            assertTrue(reusable.queryForSingleNonNull(Type.of(String.class)).isEmpty());
            verify(empty).close();
            assertThrows(NullPointerException.class, () -> reusable.queryForSingleNonNull(Type.of(String.class)));
            verify(nullRow).close();
            verify(preparedStatement, never()).close();
        }
    }

    // queryForBoolean() — SQL NULL maps to a PRESENT OptionalBoolean.of(false), not empty().
    @Tag("2025")
    @Test
    public void testQueryForBoolean_SqlNull_PresentWithFalse() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getBoolean(1)).thenReturn(false);

        assertEquals(OptionalBoolean.of(false), query.queryForBoolean());
    }

    // queryForChar() reads the column as a string and returns its first character, so a numeric 65
    // yields '6' rather than the code point 'A' (pins the documented getString-based conversion).
    @Test
    public void testQueryForChar_NumericColumn_ReturnsFirstCharacterOfStringForm() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getInt(1)).thenReturn(65);
        when(rs.getString(1)).thenReturn("65");

        assertEquals(OptionalChar.of('6'), query.queryForChar());
    }

    // queryForChar() — no rows returns OptionalChar.empty() (line 4415)
    @Test
    public void testQueryForChar_NoResult_ReturnsEmpty() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        // OptionalChar.empty() is returned; verify it is absent (isEmpty)
        assertTrue(query.queryForChar().isEmpty());
    }

    // queryForChar() — a row whose column is SQL NULL yields a PRESENT OptionalChar holding (char) 0;
    // empty() is reserved for the no-row case (documented present-with-default contract).
    @Tag("2025")
    @Test
    public void testQueryForChar_SqlNull_PresentWithDefault() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn(null);

        assertEquals(OptionalChar.of((char) 0), query.queryForChar());
    }

    // queryForChar() — an empty string column also maps to a PRESENT (char) 0, per AbstractCharacterType.
    @Tag("2025")
    @Test
    public void testQueryForChar_EmptyString_PresentWithDefault() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn("");

        assertEquals(OptionalChar.of((char) 0), query.queryForChar());
    }

    // queryForByte with result row → covers PC L4464 true branch
    @Test
    public void testQueryForByte_WithResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getByte(1)).thenReturn((byte) 42);

        assertEquals(OptionalByte.of((byte) 42), query.queryForByte());
    }

    // queryForShort with result row → covers PC L4492 true branch
    @Test
    public void testQueryForShort_WithResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getShort(1)).thenReturn((short) 999);

        assertEquals(OptionalShort.of((short) 999), query.queryForShort());
    }

    // queryForInt() — SQL NULL maps to a PRESENT OptionalInt.of(0) (ResultSet.getInt contract), not empty().
    @Tag("2025")
    @Test
    public void testQueryForInt_SqlNull_PresentWithZero() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getInt(1)).thenReturn(0);

        assertEquals(OptionalInt.of(0), query.queryForInt());
    }

    // queryForLong with result row → covers PC L4551 true branch
    @Test
    public void testQueryForLong_WithResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(888L);

        assertEquals(OptionalLong.of(888L), query.queryForLong());
    }

    // queryForFloat with result row → covers PC L4579 true branch
    @Test
    public void testQueryForFloat_WithResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getFloat(1)).thenReturn(3.14f);

        assertEquals(OptionalFloat.of(3.14f), query.queryForFloat());
    }

    // queryForDouble with result row → covers PC L4607 true branch
    @Test
    public void testQueryForDouble_WithResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getDouble(1)).thenReturn(2.718);

        assertEquals(OptionalDouble.of(2.718), query.queryForDouble());
    }

    @Test
    public void testQueryForBigIntegerPropagatesInvalidIntegerText() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn("not-an-integer");

        assertThrows(NumberFormatException.class, query::queryForBigInteger);

        verify(rs).close();
        verify(preparedStatement).close();
    }

    // queryForUniqueValue(Type) - no rows returns Nullable.empty() (L4998)
    @Test
    public void testQueryForUniqueValue_Type_NoResult_ReturnsEmpty() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        final com.landawn.abacus.util.u.Nullable<String> result = query.queryForUniqueValue(Type.of(String.class));

        assertFalse(result.isPresent());
    }

    @Test
    public void testQueryForUniqueNonNull_NullFirstValueWithSecondRowThrowsDuplicate() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true);
        when(rs.getString(1)).thenReturn(null);
        when(rs.getObject(1)).thenReturn("second");

        assertThrows(DuplicateResultException.class, () -> query.queryForUniqueNonNull(String.class));
    }

    // queryForUniqueNonNull(Type) - no rows returns Optional.empty() (L5074)
    @Test
    public void testQueryForUniqueNonNull_Type_NoResult_ReturnsEmpty() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        final com.landawn.abacus.util.u.Optional<String> result = query.queryForUniqueNonNull(Type.of(String.class));

        assertFalse(result.isPresent());
    }

    @Test
    public void testQueryRejectsLiveResultSetReturnedByExtractor() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);

        assertThrows(UnsupportedOperationException.class, () -> query.query(resultSet -> resultSet));

        verify(rs).close();
        verify(preparedStatement).close();
    }

    @Test
    public void testQueryRejectsLiveResultSetReturnedByBiExtractor() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(Mockito.mock(ResultSetMetaData.class));

        assertThrows(UnsupportedOperationException.class, () -> query.query((resultSet, labels) -> resultSet));

        verify(rs).close();
        verify(preparedStatement).close();
    }

    @Test
    public void testQueryForUniqueResult_NullFirstValueWithSecondRowThrowsDuplicate() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true);
        when(rs.getString(1)).thenReturn(null);
        when(rs.getObject(1)).thenReturn("second");

        assertThrows(DuplicateResultException.class, () -> query.queryForUniqueValue(String.class));
    }

    // Documented: a value the target type cannot convert fails with the type handler's own exception, and a unique read
    // converts the first row before it looks for a second one.
    @ParameterizedTest
    @ValueSource(strings = { "singleValue", "singleNonNull", "uniqueValue", "uniqueNonNull" })
    public void queryForValue_unconvertibleValueWithSecondRow_failsWithTheConversionException(final String method) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn("a");
        when(rs.getString(1)).thenReturn("a");
        final Type<BigInteger> type = Type.of(BigInteger.class);

        assertThrows(NumberFormatException.class, () -> {
            switch (method) {
                case "singleValue" -> query.queryForSingleValue(type);
                case "singleNonNull" -> query.queryForSingleNonNull(type);
                case "uniqueValue" -> query.queryForUniqueValue(type);
                default -> query.queryForUniqueNonNull(type);
            }
        });
        verify(rs).close();
    }

    // Closed-query state is checked before null functional-argument validation.
    @Test
    @Tag("2025")
    public void testQueryThenListThenHelpers_ClosedQueryWithNullArg_ThrowsIllegalState() {
        query.close();

        assertThrows(IllegalStateException.class, () -> query.queryThenApply(null));
        assertThrows(IllegalStateException.class, () -> query.queryThenApply(String.class, null));
        assertThrows(IllegalStateException.class, () -> query.queryThenAccept(null));
        assertThrows(IllegalStateException.class, () -> query.queryThenAccept(String.class, null));
        assertThrows(IllegalStateException.class, () -> query.listThenApply(String.class, null));
        assertThrows(IllegalStateException.class, () -> query.listThenApply((Jdbc.RowMapper<String>) rs -> "x", null));
        assertThrows(IllegalStateException.class, () -> query.listThenApply((Jdbc.BiRowMapper<String>) (rs, labels) -> "x", null));
        assertThrows(IllegalStateException.class, () -> query.listThenAccept(String.class, null));
        assertThrows(IllegalStateException.class, () -> query.listThenAccept((Jdbc.RowMapper<String>) rs -> "x", null));
        assertThrows(IllegalStateException.class, () -> query.listThenAccept((Jdbc.BiRowMapper<String>) (rs, labels) -> "x", null));
    }

    // The open-query behavior is unchanged: a null argument still fails fast with
    // IllegalArgumentException, and checkArgNotNull still closes the query before throwing.
    @Test
    @Tag("2025")
    public void testQueryByEntityClass_OpenQueryWithNullArg_StillThrowsIllegalArgumentAndClosesQuery() {
        assertThrows(IllegalArgumentException.class, () -> query.query((Class<?>) null));

        // checkArgNotNull closed the query, so the same call now reports the closed state.
        assertThrows(IllegalStateException.class, () -> query.query((Class<?>) null));
    }

    @Test
    void query2ResultSets_noResults_skipsBothExtractors() throws SQLException {
        when(preparedStatement.execute()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        final Jdbc.BiResultExtractor<String> extractor = (rs, labels) -> {
            throw new AssertionError("no result set to extract");
        };

        final var result = query.query2ResultSets(extractor, extractor);

        assertNull(result._1);
        assertNull(result._2);
        verify(preparedStatement, never()).getResultSet();
        verify(preparedStatement).close();
    }

    @ParameterizedTest(name = "{0} result sets returned")
    @ValueSource(ints = { 0, 1, 2 })
    void query3ResultSets_missingTrailingResults_leaveOnlyThosePositionsNull(final int count) throws SQLException {
        final ResultSet first = Mockito.mock(ResultSet.class);
        final ResultSet second = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(first.getMetaData()).thenReturn(metadata);
        when(second.getMetaData()).thenReturn(metadata);
        when(preparedStatement.execute()).thenReturn(count > 0);
        when(preparedStatement.getResultSet()).thenReturn(first, second);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(count > 1, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);

        final var result = query.query3ResultSets((rs, labels) -> "one", (rs, labels) -> "two", (rs, labels) -> "three");

        assertEquals(count > 0 ? "one" : null, result._1);
        assertEquals(count > 1 ? "two" : null, result._2);
        assertNull(result._3);
        verify(first, Mockito.times(count > 0 ? 1 : 0)).close();
        verify(second, Mockito.times(count > 1 ? 1 : 0)).close();
        verify(preparedStatement).close();
    }

    @Test
    public void testQuery2ResultSetsDrainsTrailingResultsWhenStatementIsReusable() throws SQLException {
        final ResultSet rs1 = Mockito.mock(ResultSet.class);
        final ResultSet rs2 = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(metadata);
        when(rs2.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1, rs2);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true);
        // The third result is first reached during cleanup. A second advance closes it in the driver.
        when(preparedStatement.getMoreResults()).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(false);

        final com.landawn.abacus.util.Tuple.Tuple2<String, String> result = query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second");

        assertEquals("first", result._1);
        assertEquals("second", result._2);
        verify(rs1).close();
        verify(rs2).close();
        verify(preparedStatement, Mockito.times(2)).getMoreResults();
        verify(preparedStatement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
        verify(preparedStatement, never()).close();
    }

    @Test
    public void testQuery2ResultSetsPreservesExtractorFailureWhenDrainFails() throws SQLException {
        final ResultSet rs1 = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        final SQLException extractorFailure = new SQLException("extractor failed");
        final SQLException drainFailure = new SQLException("drain failed");
        when(rs1.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1);
        when(preparedStatement.getMoreResults()).thenThrow(drainFailure);
        query.closeAfterExecution(false);

        final SQLException thrown = assertThrows(SQLException.class, () -> query.query2ResultSets((rs, labels) -> {
            throw extractorFailure;
        }, (rs, labels) -> "second"));

        assertSame(extractorFailure, thrown);
        assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
        verify(rs1).close();
        verify(preparedStatement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
        verify(preparedStatement).getMoreResults();
        verify(preparedStatement, never()).close();
    }

    @Test
    public void testQuery3ResultSetsDrainsTrailingResultsWhenStatementIsReusable() throws SQLException {
        final ResultSet rs1 = Mockito.mock(ResultSet.class);
        final ResultSet rs2 = Mockito.mock(ResultSet.class);
        final ResultSet rs3 = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(metadata);
        when(rs2.getMetaData()).thenReturn(metadata);
        when(rs3.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1, rs2, rs3);
        when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, true);
        when(preparedStatement.getMoreResults()).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(false);

        final com.landawn.abacus.util.Tuple.Tuple3<String, String, String> result = query.query3ResultSets((rs, labels) -> "first", (rs, labels) -> "second",
                (rs, labels) -> "third");

        assertEquals("first", result._1);
        assertEquals("second", result._2);
        assertEquals("third", result._3);
        verify(rs1).close();
        verify(rs2).close();
        verify(rs3).close();
        verify(preparedStatement, Mockito.times(2)).getMoreResults();
        verify(preparedStatement, Mockito.times(2)).getMoreResults(Statement.KEEP_CURRENT_RESULT);
        verify(preparedStatement, never()).close();
    }

    @Test
    public void testQueryAllResultSetsDrainsAfterExtractorFailureWhenStatementIsReusable() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final SQLException extractorFailure = new SQLException("extractor failed");
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(preparedStatement.getMoreResults()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(false);

        final SQLException thrown = assertThrows(SQLException.class, () -> query.queryAllResultSets(resultSet -> {
            throw extractorFailure;
        }));

        assertSame(extractorFailure, thrown);
        verify(preparedStatement).getMoreResults();
        verify(preparedStatement, never()).close();
    }

    @Test
    public void testQueryThenApplyRejectsNullFunctionBeforeQueryExecution() throws SQLException {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class,
                () -> query.queryThenApply((Throwables.Function<? super com.landawn.abacus.util.Dataset, Object, RuntimeException>) null));

        assertTrue(iae.getMessage().contains("func"));
        verify(preparedStatement, never()).executeQuery();
    }

    @Test
    public void testQueryThenApplyClassRejectsNullFunctionBeforeQueryExecution() throws SQLException {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class,
                () -> query.queryThenApply(QueryEntity.class, (Throwables.Function<? super com.landawn.abacus.util.Dataset, Object, RuntimeException>) null));

        assertTrue(iae.getMessage().contains("func"));
        verify(preparedStatement, never()).executeQuery();
    }

    @Test
    public void testQueryThenApplyChecksNullFunctionBeforeEntityType() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.queryThenApply(String.class, (Throwables.Function<? super com.landawn.abacus.util.Dataset, Object, RuntimeException>) null));

        assertTrue(failure.getMessage().contains("func"));
        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement).close();
    }

    @Test
    public void testQueryThenAcceptRejectsNullConsumerBeforeQueryExecution() throws SQLException {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class,
                () -> query.queryThenAccept((Throwables.Consumer<? super com.landawn.abacus.util.Dataset, RuntimeException>) null));

        assertTrue(iae.getMessage().contains("consumer"));
        verify(preparedStatement, never()).executeQuery();
    }

    @Test
    public void testQueryThenAcceptClassRejectsNullConsumerBeforeQueryExecution() throws SQLException {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class,
                () -> query.queryThenAccept(QueryEntity.class, (Throwables.Consumer<? super com.landawn.abacus.util.Dataset, RuntimeException>) null));

        assertTrue(iae.getMessage().contains("consumer"));
        verify(preparedStatement, never()).executeQuery();
    }

    @Test
    public void testQueryThenAcceptChecksNullConsumerBeforeEntityType() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.queryThenAccept(String.class, (Throwables.Consumer<? super com.landawn.abacus.util.Dataset, RuntimeException>) null));

        assertTrue(failure.getMessage().contains("consumer"));
        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement).close();
    }

    @Test
    void queryThenApplyAcceptAndForeach_validateNullCallbackBeforePrimitiveClassMetadata() throws SQLException {
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> pq.queryThenApply(int.class, (Throwables.Function<? super Dataset, Object, RuntimeException>) null));
            assertTrue(ex.getMessage().contains("func"));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> pq.queryThenAccept(int.class, (Throwables.Consumer<? super Dataset, RuntimeException>) null));
            assertTrue(ex.getMessage().contains("consumer"));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> pq.foreach(int.class, (Consumer<DisposableObjArray>) null));
            assertTrue(ex.getMessage().contains("rowConsumer"));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
    }

    @Test
    public void testFindOnlyOneOrNull_Class_NoResult_ReturnsNull() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        assertNull(query.findOnlyOneOrNull(String.class));
    }

    @Test
    public void testFindOnlyOneOrNull_Class_DuplicateResultThrows() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final java.sql.ResultSetMetaData meta = Mockito.mock(java.sql.ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("val");
        when(rs.getString(1)).thenReturn("first");

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOneOrNull(String.class));
    }

    @Test
    public void testFindOnlyOneOrNull_RowMapper_NoResult_ReturnsNull() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        assertNull(query.findOnlyOneOrNull(r -> r.getString(1)));
    }

    @Test
    public void testFindOnlyOneOrNull_RowMapper_DuplicateResultThrows() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true);
        when(rs.getString(1)).thenReturn("value");

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOneOrNull(r -> r.getString(1)));
    }

    // Regression for exception-priority inversion in findOnlyOneOrNull: the duplicate-row check
    // must run BEFORE the null-mapped-value check, so that a query returning 2+ rows (whose first
    // row maps to null) throws DuplicateResultException, not NullPointerException. Mirrors the
    // established ordering of queryForUniqueNonNull / queryForUniqueValue.
    @Test
    @Tag("2025")
    public void testFindOnlyOneOrNull_RowMapper_NullMappingWithDuplicate_ThrowsDuplicateNotNpe() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true);

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOneOrNull(r -> null));
    }

    @Test
    @Tag("2025")
    public void testFindOnlyOneOrNull_RowMapper_NullMappingSingleRow_ThrowsNpe() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);

        // Exactly one row but the mapper yields null -> documented NullPointerException.
        assertThrows(NullPointerException.class, () -> query.findOnlyOneOrNull(r -> null));
    }

    @Test
    @Tag("2025")
    public void testFindOnlyOneOrNull_BiRowMapper_NullMappingWithDuplicate_ThrowsDuplicateNotNpe() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("val");

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOneOrNull((r, labels) -> null));
    }

    @Test
    @Tag("2025")
    public void testFindOnlyOneOrNull_BiRowMapper_NullMappingSingleRow_ThrowsNpe() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("val");

        assertThrows(NullPointerException.class, () -> query.findOnlyOneOrNull((r, labels) -> null));
    }

    // findFirst(RowFilter, RowMapper) returns empty Optional when no row matches filter (L5962 / L6240)
    @Test
    @SuppressWarnings("deprecation")
    public void testFindFirst_RowFilter_RowMapper_NoMatchingRow() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false); // one row but filter rejects it

        final com.landawn.abacus.util.u.Optional<String> result = query.findFirst(r -> false, r -> r.getString(1));

        assertNotNull(result);
        assertFalse(result.isPresent());
    }

    // findFirst(BiRowFilter, BiRowMapper) no match returns empty Optional (L5962 + L6240)
    @Test
    public void testFindFirst_BiRowFilter_BiRowMapper_NoMatchingRow() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(rs.next()).thenReturn(true, false);

        com.landawn.abacus.util.u.Optional<String> result = query.findFirst((r, labels) -> false, (r, labels) -> "val");

        assertNotNull(result);
        assertFalse(result.isPresent());
    }

    // findFirstOrNull(Class) — no rows returns null (line 6079)
    @Test
    public void testFindFirstOrNull_Class_NoResult_ReturnsNull() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        assertNull(query.findFirstOrNull(String.class));
    }

    // findFirstOrNull(RowMapper) — no rows returns null (line 6114)
    @Test
    public void testFindFirstOrNull_RowMapper_NoResult_ReturnsNull() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        assertNull(query.findFirstOrNull(r -> r.getString(1)));
    }

    // findFirstOrNull(RowFilter, RowMapper) — no rows returns null (line 6157)
    @Test
    public void testFindFirstOrNull_RowFilter_RowMapper_NoResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        assertNull(query.findFirstOrNull(r -> true, r -> r.getString(1)));
    }

    // list(RowFilter, RowMapper) — delegates and returns empty list (line 6442)
    @Test
    public void testList_RowFilter_RowMapper_EmptyResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        List<String> result = query.list(r -> true, r -> r.getString(1));
        assertTrue(result.isEmpty());
    }

    // list(BiRowFilter, BiRowMapper) — delegates and returns empty list (line 6587)
    @Test
    public void testList_BiRowFilter_BiRowMapper_EmptyResult() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(rs.next()).thenReturn(false);
        List<String> result = query.list((r, labels) -> true, (r, labels) -> r.getString(1));
        assertTrue(result.isEmpty());
    }

    @Tag("2025")
    @DisplayName("list(null) should throw IllegalArgumentException mentioning targetType")
    @Test
    public void testList_NullTargetType_ThrowsIllegalArgumentException() {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.list((Class<?>) null));
        assertTrue(iae.getMessage().contains("targetType"));
    }

    @Tag("2025")
    @DisplayName("list(Class, int) with null targetType should throw IllegalArgumentException")
    @Test
    @SuppressWarnings("deprecation")
    public void testList_WithLimit_NullTargetType_ThrowsIllegalArgumentException() {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class, () -> query.list((Class<?>) null, 10));
        assertTrue(iae.getMessage().contains("targetType"));
    }

    @Test
    void listWithZeroLimitClosesTheResultWithoutReadingRowsOrMetadata() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeQuery()).thenReturn(rs);

        assertTrue(query.list((row, labels) -> true, (row, labels) -> row.getString(1), 0).isEmpty());

        verify(rs, never()).next();
        verify(rs, never()).getMetaData();
        verify(rs).close();
        verify(preparedStatement).close();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testListRejectsNegativeLimitBeforeExecution() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> query.list(String.class, -1));

        assertTrue(failure.getMessage().contains("maxResult"));
        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement).close();
    }

    // Regression: list(Class) and list(Class, int) built the bean row mapper before execution and outside any cleanup, so a bean
    // class with invalid property metadata threw and left the query (and a DataSource query's connection) open.
    @Test
    @SuppressWarnings("deprecation")
    public void testList_InvalidBeanTargetType_ClosesQuery() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.list(AbstractQueryStreamTest.BlankPaddedColumnBean.class));

        assertTrue(failure.getMessage().contains("whitespace"));
        assertTrue(query.isClosed);
        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement).close();

        final PreparedStatement limitedStatement = Mockito.mock(PreparedStatement.class);
        final TestQuery limitedQuery = new TestQuery(limitedStatement).closeAfterExecution(false);

        assertThrows(IllegalArgumentException.class, () -> limitedQuery.list(AbstractQueryStreamTest.BlankPaddedColumnBean.class, 10));

        assertTrue(limitedQuery.isClosed);
        verify(limitedStatement, never()).executeQuery();
        verify(limitedStatement).close();
    }

    // Regression: listAllResultSets(Class) resolved the bean metadata only once a result set was processed, so a bean class with
    // invalid property metadata failed after the statement had run (and auto-committed its writes), and never when it returned no
    // result set. It must fail before execution, closing the query, as list(Class) does.
    @Test
    public void testListAllResultSets_InvalidBeanTargetType_FailsBeforeExecutionAndClosesQuery() throws SQLException {
        when(preparedStatement.execute()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.listAllResultSets(AbstractQueryStreamTest.BlankPaddedColumnBean.class));

        assertTrue(failure.getMessage().contains("whitespace"));
        assertTrue(query.isClosed);
        verify(preparedStatement, never()).execute();
        verify(preparedStatement).close();
    }

    @Test
    @Tag("2025")
    @SuppressWarnings("deprecation")
    public void testListWithMaxResult_ClosedQueryWithNullArg_ThrowsIllegalStateNotIllegalArgument() {
        query.close();

        assertThrows(IllegalStateException.class, () -> query.list((Class<String>) null, 10));
    }

    // listAllResultSets(Class) with at least one ResultSet → covers NC L6739 (while loop body)
    @Test
    public void testListAllResultSets_Class_WithResultSet() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(rs.next()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);

        final List<List<String>> result = query.listAllResultSets(String.class);

        assertEquals(1, result.size());
        assertTrue(result.get(0).isEmpty());
    }

    @Test
    void listAllResultSets_class_reusesBiRowMapperAcrossDifferentColumnOrders() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs1 = mockSimpleRowResultSet(false, 1, "Alice");
        final ResultSet rs2 = mockSimpleRowResultSet(true, 2, "Bob");

        when(ps.execute()).thenReturn(true);
        when(ps.getResultSet()).thenReturn(rs1, rs2);
        when(ps.getMoreResults()).thenReturn(true, false);
        when(ps.getUpdateCount()).thenReturn(-1);

        final List<List<SimpleRow>> all = new PreparedQuery(ps).listAllResultSets(SimpleRow.class);
        assertEquals(2, all.size());
        assertEquals(1, all.get(0).size());
        assertEquals(1, all.get(0).get(0).getId());
        assertEquals("Alice", all.get(0).get(0).getName());
        assertEquals(1, all.get(1).size());
        assertEquals(2, all.get(1).get(0).getId());
        assertEquals("Bob", all.get(1).get(0).getName());
    }

    private static ResultSet mockSimpleRowResultSet(final boolean reverseColumns, final int id, final String name) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        final AtomicBoolean closed = new AtomicBoolean();
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(rs).close();
        when(rs.isClosed()).thenAnswer(inv -> closed.get());
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        if (reverseColumns) {
            when(md.getColumnLabel(1)).thenReturn("name");
            when(md.getColumnLabel(2)).thenReturn("id");
            when(rs.getString(1)).thenReturn(name);
            when(rs.getInt(2)).thenReturn(id);
            when(rs.getObject(1)).thenReturn(name);
            when(rs.getObject(2)).thenReturn(id);
        } else {
            when(md.getColumnLabel(1)).thenReturn("id");
            when(md.getColumnLabel(2)).thenReturn("name");
            when(rs.getInt(1)).thenReturn(id);
            when(rs.getString(2)).thenReturn(name);
            when(rs.getObject(1)).thenReturn(id);
            when(rs.getObject(2)).thenReturn(name);
        }
        when(rs.next()).thenReturn(true, false);
        return rs;
    }

    public static class SimpleRow {
        private int id;
        private String name;

        public SimpleRow() {
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // listAllResultSets(Class): no result sets → returns empty list (L6685-6709)
    @Test
    public void testListAllResultSets_Class_ReturnsEmptyList() throws SQLException {
        when(preparedStatement.execute()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        List<List<String>> result = query.listAllResultSets(String.class);
        assertTrue(result.isEmpty());
    }

    @Tag("2025")
    @DisplayName("listThenApply(null, func) should throw IllegalArgumentException mentioning targetType")
    @SuppressWarnings("unchecked")
    @Test
    public void testListThenApply_NullTargetType_ThrowsIllegalArgumentException() {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class,
                () -> query.listThenApply((Class<String>) null, (Throwables.Function<List<String>, String, RuntimeException>) list -> "ok"));
        assertTrue(iae.getMessage().contains("targetType"));
    }

    @Tag("2025")
    @DisplayName("listThenAccept(null, consumer) should throw IllegalArgumentException mentioning targetType")
    @SuppressWarnings("unchecked")
    @Test
    public void testListThenAccept_NullTargetType_ThrowsIllegalArgumentException() {
        final IllegalArgumentException iae = assertThrows(IllegalArgumentException.class,
                () -> query.listThenAccept((Class<String>) null, (Throwables.Consumer<List<String>, RuntimeException>) list -> {
                }));
        assertTrue(iae.getMessage().contains("targetType"));
    }

    public static final class QueryEntity {
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(final String value) {
            this.value = value;
        }
    }

    @Nested
    class ResultSetOwnership {
        static final class ResultTestQuery extends AbstractQuery<PreparedStatement, ResultTestQuery> {
            ResultTestQuery(final PreparedStatement stmt) {
                super(stmt);
            }
        }

        private PreparedStatement preparedStatement;
        private ResultTestQuery query;

        @BeforeEach
        public void setUp() throws SQLException {
            preparedStatement = Mockito.mock(PreparedStatement.class);
            final Connection connection = Mockito.mock(Connection.class);

            when(preparedStatement.getConnection()).thenReturn(connection);
            query = new ResultTestQuery(preparedStatement);
        }

        private ResultSet mockSingleEmptyResultSet() throws SQLException {
            final ResultSet rs = Mockito.mock(ResultSet.class);
            final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(1);
            when(metadata.getColumnLabel(1)).thenReturn("value");
            when(metadata.getColumnName(1)).thenReturn("value");
            when(rs.next()).thenReturn(false);

            when(preparedStatement.execute()).thenReturn(true);
            when(preparedStatement.getResultSet()).thenReturn(rs);
            when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
            when(preparedStatement.getUpdateCount()).thenReturn(-1);

            return rs;
        }

        // queryAllResultSets() closes each consumed result set quietly: a close failure is logged and
        // ignored rather than propagated (the Javadoc must not claim otherwise).
        @Test
        public void testQueryAllResultSetsIgnoresConsumedResultSetCloseFailure() throws SQLException {
            final ResultSet rs = mockSingleEmptyResultSet();
            doThrow(new SQLException("close failed")).when(rs).close();

            final List<Dataset> result = query.queryAllResultSets();

            assertEquals(1, result.size());
            assertEquals(0, result.get(0).size());
            verify(rs).close();
            verify(preparedStatement).close();
            assertTrue(query.isClosed);
        }

        // listAllResultSets(Class) has the same quiet-close contract as queryAllResultSets().
        @Test
        public void testListAllResultSetsClassIgnoresConsumedResultSetCloseFailure() throws SQLException {
            final ResultSet rs = mockSingleEmptyResultSet();
            doThrow(new SQLException("close failed")).when(rs).close();

            final List<List<String>> result = query.listAllResultSets(String.class);

            assertEquals(1, result.size());
            assertTrue(result.get(0).isEmpty());
            verify(rs).close();
            verify(preparedStatement).close();
            assertTrue(query.isClosed);
        }

        // When the statement is kept open, the trailing results a read did not reach are drained after the last consumed
        // result set; a drain failure is the only remaining failure and is propagated as the SQLException.
        @Test
        public void testQuery2ResultSetsPropagatesDrainFailureWhenStatementIsReusable() throws SQLException {
            final ResultSet rs = mockSingleEmptyResultSet();
            // A second and third result set follow: query2ResultSets stops before the end of the results.
            when(preparedStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true);
            final SQLException drainFailure = new SQLException("drain failed");
            when(preparedStatement.getMoreResults()).thenThrow(drainFailure);
            query.closeAfterExecution(false);

            final SQLException thrown = assertThrows(SQLException.class, () -> query.query2ResultSets((resultSet, labels) -> 1, (resultSet, labels) -> 2));

            assertSame(drainFailure, thrown);
            verify(rs, Mockito.times(2)).close();
            verify(preparedStatement).getMoreResults();
            verify(preparedStatement, never()).close();
            assertFalse(query.isClosed);
        }

        // queryAllResultSets() reads every result: the statement kept open has nothing left to drain (4.10.0 drained it again).
        @Test
        public void testQueryAllResultSetsDoesNotDrainExhaustedReusableStatement() throws SQLException {
            final ResultSet rs = mockSingleEmptyResultSet();
            when(preparedStatement.getMoreResults()).thenThrow(new SQLException("not expected"));
            query.closeAfterExecution(false);

            assertEquals(1, query.queryAllResultSets().size());

            verify(rs).close();
            verify(preparedStatement, never()).getMoreResults();
            verify(preparedStatement, never()).close();
            assertFalse(query.isClosed);
        }

        // Without closeAfterExecution(false) nothing is drained: the statement is simply closed.
        @Test
        public void testListAllResultSetsClassDoesNotDrainWhenStatementIsClosedAfterExecution() throws SQLException {
            final ResultSet rs = mockSingleEmptyResultSet();

            final List<List<String>> result = query.listAllResultSets(String.class);

            assertEquals(1, result.size());
            verify(rs).close();
            verify(preparedStatement, never()).getMoreResults();
            verify(preparedStatement).close();
        }
    }

    // -------------------------------------------------------------------------
    // Bean / value type validation & empty result metadata optimizations
    // -------------------------------------------------------------------------

    @Test
    public void testFindFirstAndFindOnlyOneValidateBeanMetadataBeforeExecutingQuery() throws SQLException {
        for (final int mode : new int[] { 0, 1, 2, 3 }) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);

            assertThrows(IllegalArgumentException.class, () -> {
                switch (mode) {
                    case 0 -> q.findOnlyOne(AbstractQueryStreamTest.BlankPaddedColumnBean.class);
                    case 1 -> q.findOnlyOneOrNull(AbstractQueryStreamTest.BlankPaddedColumnBean.class);
                    case 2 -> q.findFirst(AbstractQueryStreamTest.BlankPaddedColumnBean.class);
                    default -> q.findFirstOrNull(AbstractQueryStreamTest.BlankPaddedColumnBean.class);
                }
            });

            assertTrue(q.isClosed);
            verify(stmt).close();
            verify(stmt, never()).executeQuery();
        }
    }

    @Test
    public void testEmptyResultSetSkipsMetadataLookupInBiRowOperationsAndNullGeneratedKeysAreHandled() throws SQLException {
        final ResultSet emptyRs = mock(ResultSet.class);
        when(emptyRs.next()).thenReturn(false);
        when(preparedStatement.executeQuery()).thenReturn(emptyRs);
        query.closeAfterExecution(false);

        assertNull(query.findFirstOrNull((rs, labels) -> true, (rs, labels) -> "x"));
        assertEquals(List.of(), query.list((rs, labels) -> true, (rs, labels) -> "x", 5));
        assertEquals(0, query.count((rs, labels) -> true));
        assertFalse(query.anyMatch((rs, labels) -> true));
        assertTrue(query.allMatch((rs, labels) -> true));
        query.forEach((rs, labels) -> {
        });
        query.forEach((rs, labels) -> true, (rs, labels) -> {
        });

        verify(emptyRs, never()).getMetaData();

        when(preparedStatement.getGeneratedKeys()).thenReturn(null);
        when(preparedStatement.executeUpdate()).thenReturn(1);
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        assertFalse(query.insert().isPresent());
        assertFalse(query.insert((rs, labels) -> rs.getLong(1)).isPresent());
        assertEquals(List.of(), query.batchInsert());
        assertEquals(List.of(), query.batchInsert((rs, labels) -> rs.getLong(1)));
        assertEquals(List.of(), query.updateAndReturnGeneratedKeys(rs -> rs.getLong(1))._2);
        assertEquals(List.of(), query.updateAndReturnGeneratedKeys((rs, labels) -> rs.getLong(1))._2);
        assertEquals(List.of(), query.batchUpdateAndReturnGeneratedKeys(rs -> rs.getLong(1))._2);
        assertEquals(List.of(), query.batchUpdateAndReturnGeneratedKeys((rs, labels) -> rs.getLong(1))._2);
    }

    public static final class TypeOrCloseValue {
    }

    @Test
    public void testTargetValueTypeResolutionFailureClosesQueryAndStaysPrimary() throws SQLException {
        final IllegalArgumentException runtimeFailure = new IllegalArgumentException("malformed type handler");
        final java.io.IOException undeclaredFailure = new java.io.IOException("undeclared");

        for (final Throwable failure : new Throwable[] { runtimeFailure, undeclaredFailure }) {
            for (int method = 0; method < 4; method++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final LinkageError closeFailure = new LinkageError("close failed " + method);
                doThrow(closeFailure).when(stmt).close();
                final TestQuery q = new TestQuery(stmt);
                final int m = method;

                try (org.mockito.MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                    types.when(() -> Type.of(TypeOrCloseValue.class)).thenAnswer(inv -> {
                        throw failure;
                    });

                    final Throwable thrown = assertThrows(Throwable.class, () -> {
                        switch (m) {
                            case 0 -> q.queryForSingleValue(TypeOrCloseValue.class);
                            case 1 -> q.queryForSingleNonNull(TypeOrCloseValue.class);
                            case 2 -> q.queryForUniqueValue(TypeOrCloseValue.class);
                            default -> q.queryForUniqueNonNull(TypeOrCloseValue.class);
                        }
                    });

                    assertSame(failure, thrown, "method " + m);
                }

                assertTrue(q.isClosed, "method " + method);
                verify(stmt).close();
                verify(stmt, never()).executeQuery();
                assertTrue(Arrays.asList(failure.getSuppressed()).contains(closeFailure), "method " + method);
            }
        }
    }

    @Test
    void query2ResultSetsFreesHandlesBeforeClosingStatementAndConnectionOnDrainFailure() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        final Array array = mock(Array.class);

        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSetMetaData m1 = mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(m1);
        when(m1.getColumnCount()).thenReturn(1);
        when(m1.getColumnLabel(1)).thenReturn("arr");
        when(rs1.next()).thenReturn(true, false);
        when(rs1.getObject(1)).thenReturn(array);

        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSetMetaData m2 = mock(ResultSetMetaData.class);
        when(rs2.getMetaData()).thenReturn(m2);
        when(m2.getColumnCount()).thenReturn(1);
        when(m2.getColumnLabel(1)).thenReturn("val");
        when(rs2.next()).thenReturn(true, false);
        when(rs2.getObject(1)).thenReturn("ok");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDriverName()).thenReturn("MySQL Connector/J");
        when(dbMeta.getDatabaseProductName()).thenReturn("MySQL");
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rs1, rs2);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getMoreResults()).thenReturn(true).thenThrow(new SQLException("SIGNAL from trailing result"));

        final PreparedQuery pq = JdbcUtil.prepareQuery(ds, "SELECT 1");
        assertThrows(SQLException.class, () -> pq.query2ResultSets(Jdbc.BiResultExtractor.TO_DATASET, Jdbc.BiResultExtractor.TO_DATASET));

        final InOrder order = inOrder(array, stmt, conn);
        order.verify(array).free();
        order.verify(stmt).close();
        order.verify(conn).close();
    }

    @Test
    void callableQueryFreesOutParamHandleBeforeClosingStatementAndConnectionOnDrainFailure() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        final SQLXML xml = mock(SQLXML.class);

        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSetMetaData m1 = mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(m1);
        when(m1.getColumnCount()).thenReturn(1);
        when(m1.getColumnLabel(1)).thenReturn("val");
        when(rs1.next()).thenReturn(true, false);
        when(rs1.getObject(1)).thenReturn("ok");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall(anyString())).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDriverName()).thenReturn("MySQL Connector/J");
        when(dbMeta.getDatabaseProductName()).thenReturn("MySQL");
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rs1);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getMoreResults()).thenThrow(new SQLException("SIGNAL on trailing result"));

        final CallableQuery cq = JdbcUtil.prepareCallableQuery(ds, "{call proc(?)}");
        final ObjIteratorEx<ResultSet> failingIter = new ObjIteratorEx<>() {
            @Override
            public boolean hasNext() {
                return false;
            }

            @Override
            public ResultSet next() {
                throw new NoSuchElementException();
            }

            @Override
            public void closeResource() {
                throw new UncheckedSQLException(new SQLException("SIGNAL on trailing result"));
            }
        };

        assertThrows(SQLException.class, () -> cq.closeAfterExtraction(failingIter, Map.of(1, xml), null, null, Jdbc.ResultShape.OTHER));

        final InOrder order = inOrder(xml, stmt, conn);
        order.verify(xml).free();
        order.verify(stmt).close();
        order.verify(conn).close();
    }

    // -------------------------------------------------------------------------
    // Adapted readers & single-read close failure handle release
    // -------------------------------------------------------------------------

    @Nested
    class AdaptedReader {
        private final PreparedStatement statement = mock(PreparedStatement.class);
        private final PreparedQuery pq = new PreparedQuery(statement);
        private final ResultSet rows = mock(ResultSet.class);
        private final ResultSetMetaData metadata = mock(ResultSetMetaData.class);

        @BeforeEach
        void configureCursor() throws SQLException {
            when(statement.executeQuery()).thenReturn(rows);
            when(rows.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(2);
            when(metadata.getColumnLabel(1)).thenReturn("a");
            when(metadata.getColumnLabel(2)).thenReturn("b");
        }

        @Test
        void emptyLongQueryDoesNotReadAPrimitiveOrConfuseNoRowsWithZero() throws SQLException {
            assertFalse(pq.queryForLong().isPresent());
            verify(rows, never()).getLong(1);
            verify(rows).close();
            verify(statement).close();
        }

        @Test
        void labeledConsumerReusesMetadataWhileAdvancingTheCursor() throws SQLException {
            when(rows.next()).thenReturn(true, true, false);
            when(rows.getInt(1)).thenReturn(5, 8);
            final List<Integer> seen = new ArrayList<>();
            pq.forEach((rs, labels) -> {
                assertEquals(List.of("a", "b"), labels);
                seen.add(rs.getInt(1));
            });
            assertEquals(List.of(5, 8), seen);
            verify(rows).getMetaData();
            verify(rows).close();
        }

        @Test
        void emptyGeneratedKeyCursorNeedsNoMetadataForALabeledCollector() throws SQLException {
            when(statement.getGeneratedKeys()).thenReturn(rows);
            when(statement.executeBatch()).thenReturn(new int[] { 1 });
            assertTrue(pq.batchInsert(BiRowMapper.TO_MAP).isEmpty());
            verify(rows, never()).getMetaData();
            verify(rows).close();
        }

        @Test
        void filteredDatasetExtractorRetainsItsOwnershipThroughBothAdapters() throws SQLException {
            final Array array = mock(Array.class);
            final SQLException failure = new SQLException("cursor close");
            when(rows.next()).thenReturn(true, true, false);
            when(rows.getBoolean(1)).thenReturn(false, true);
            when(rows.getObject(1)).thenReturn("accepted");
            when(rows.getObject(2)).thenReturn(array);
            doThrow(failure).when(rows).close();
            final var reader = Jdbc.ResultExtractor.toDataset(rs -> rs.getBoolean(1), Jdbc.RowExtractor.builder().build()).toBiResultExtractor();

            assertSame(failure, assertThrows(SQLException.class, () -> pq.query(reader)));
            verify(rows).getObject(2);
            verify(array).free();
            verify(statement).close();
        }

        @Test
        void directDatasetAdapterReturnsAnEmptyDatasetForAMissingCursor() throws SQLException {
            assertEquals(0, Jdbc.BiResultExtractor.TO_DATASET.apply(null, List.of()).size());
        }

        @ParameterizedTest
        @ValueSource(strings = { "index", "label", "unfiltered" })
        void streamTransfersBothOwnedAndBorrowedCellsToTheReader(final String mode) throws SQLException {
            final Blob owned = mock(Blob.class);
            final Array loan = mock(Array.class);
            when(rows.next()).thenReturn(true, false);
            when(rows.getBlob(1)).thenReturn(owned);
            final var mapper = BiRowMapper.builder().get("a", ColumnGetter.GET_BLOB).get("b", (rs, index) -> loan).to(Object[].class);
            try (var stream = switch (mode) {
                case "index" -> pq.stream(rs -> true, mapper.toRowMapper());
                case "label" -> pq.stream((rs, labels) -> labels.contains("a"), mapper);
                default -> pq.stream(mapper);
            }) {
                final List<Object[]> result = stream.toList();
                assertEquals(1, result.size());
                assertSame(owned, result.getFirst()[0]);
                assertSame(loan, result.getFirst()[1]);
            }
            verify(rows).close();
            verify(owned, never()).free();
            verify(loan, never()).free();
        }

        @Test
        void failedCursorCloseStillClosesTheStatementIfFreeRaisesAVmError() throws SQLException {
            final Blob key = mock(Blob.class);
            final SQLException cursorFailure = new SQLException("close");
            final InternalError releaseFailure = new InternalError("release");
            when(rows.next()).thenReturn(true, false);
            when(rows.getBlob(1)).thenReturn(key);
            doThrow(cursorFailure).when(rows).close();
            doThrow(releaseFailure).when(key).free();

            assertSame(releaseFailure, assertThrows(InternalError.class, () -> pq.findFirst(ColumnOne.GET_BLOB)));
            assertSame(cursorFailure, releaseFailure.getSuppressed()[0]);
            final var order = inOrder(rows, key, statement);
            order.verify(rows).close();
            order.verify(key).free();
            order.verify(statement).close();
        }
    }

    @Nested
    class SingleReadCloseFailureRelease {
        private PreparedStatement statement;
        private ResultSet rows;
        private Blob blob;
        private SQLException drain;

        @BeforeEach
        void prepare() throws SQLException {
            statement = mock(PreparedStatement.class);
            rows = mock(ResultSet.class);
            blob = mock(Blob.class);
            drain = new SQLException("drain");
            when(statement.executeQuery()).thenReturn(rows);
            when(rows.next()).thenReturn(true, false);
            when(rows.getBlob(1)).thenReturn(blob);
            when(rows.getObject(1)).thenReturn(blob);
            doThrow(drain).when(rows).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "singleValue", "singleNonNull", "uniqueValue", "uniqueNonNull", "findFirst", "findOnlyOne" })
        void ownedHandleIsFreedBeforeTheStatementCloses(final String mode) throws SQLException {
            final PreparedQuery pq = new PreparedQuery(statement);

            assertSame(drain, assertThrows(SQLException.class, () -> {
                switch (mode) {
                    case "singleValue" -> pq.queryForSingleValue(Blob.class);
                    case "singleNonNull" -> pq.queryForSingleNonNull(Blob.class);
                    case "uniqueValue" -> pq.queryForUniqueValue(Blob.class);
                    case "uniqueNonNull" -> pq.queryForUniqueNonNull(Blob.class);
                    case "findFirst" -> pq.findFirst(ColumnOne.GET_BLOB);
                    default -> pq.findOnlyOne(ColumnOne.get(Blob.class));
                }
            }));

            final InOrder order = inOrder(rows, blob, statement);
            order.verify(rows).close();
            order.verify(blob).free();
            order.verify(statement).close();
            verify(blob, times(1)).free();
        }

        @Test
        void explicitTypeHandlerKeepsItsHandle() throws SQLException {
            final PreparedQuery pq = new PreparedQuery(statement);

            assertSame(drain, assertThrows(SQLException.class, () -> pq.queryForSingleValue(Type.of(Blob.class))));

            verify(blob, never()).free();
            verify(statement).close();
        }
    }

    // -------------------------------------------------------------------------
    // ColumnOne handle ownership
    // -------------------------------------------------------------------------

    @Nested
    @SuppressWarnings("deprecation")
    class ColumnOneHandleOwnership {
        private static final RowMapper<Object> USER_MAPPER = rs -> rs.getObject(1);

        private PreparedStatement mockStmt;
        private PreparedStatement mockPreparedStatement;
        private ResultSet mockResultSet;
        private ResultSetMetaData mockResultSetMetaData;
        private PreparedQuery pq;

        @BeforeEach
        void setUpMocks() throws SQLException {
            mockStmt = mock(PreparedStatement.class);
            mockPreparedStatement = mock(PreparedStatement.class);
            mockResultSet = mock(ResultSet.class);
            mockResultSetMetaData = mock(ResultSetMetaData.class);
            when(mockStmt.executeQuery()).thenReturn(mockResultSet, mockResultSet, mockResultSet);
            when(mockStmt.getResultSet()).thenReturn(mockResultSet, mockResultSet, mockResultSet);
            when(mockResultSet.getMetaData()).thenReturn(mockResultSetMetaData, mockResultSetMetaData, mockResultSetMetaData);
            when(mockResultSetMetaData.getColumnCount()).thenReturn(1, 1, 1, 1, 1, 1);
            when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("name", "name", "name", "name", "name");
            pq = new PreparedQuery(mockStmt);
        }

        @ParameterizedTest
        @ValueSource(strings = { "findOnlyOne", "findFirstFiltered", "list", "filteredLimited", "stream" })
        void explicitHandlersKeepTheirHandlesAndClassReadersReleaseThem(final String mode) throws SQLException {
            final RowMapper<Blob> explicit = ColumnOne.get(Type.of(Blob.class));
            final RowMapper<Blob> owned = ColumnOne.get(Blob.class);
            for (final RowMapper<Blob> mapper : List.of(explicit, owned)) {
                final Blob handle = mock(Blob.class);
                final IllegalStateException failure = new IllegalStateException("close");
                final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
                    throw failure;
                });
                when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
                when(mockResultSet.next()).thenReturn(true, false);
                when(mockResultSet.getBlob(1)).thenReturn(handle);
                if (mode.equals("stream")) {
                    try (Stream<Blob> rows = read.stream(rs -> true, mapper)) {
                        when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                            rows.close();
                            return handle;
                        });
                        assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
                    }
                } else {
                    assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                        switch (mode) {
                            case "findOnlyOne" -> read.findOnlyOne(mapper);
                            case "findFirstFiltered" -> read.findFirst(rs -> true, mapper);
                            case "list" -> read.list(mapper);
                            default -> read.list(rs -> true, mapper, 1);
                        }
                    }));
                }
                verify(handle, mapper == explicit ? never() : times(1)).free();
            }
        }

        @Test
        @SuppressWarnings("unchecked")
        void aCustomTypeCanLendAHandleToAColumnMapper() throws SQLException {
            final Type<Blob> type = mock(Type.class);
            final Blob borrowed = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(type.get(any(ResultSet.class), eq(1))).thenReturn(borrowed);
            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(ColumnOne.get(type)));
            verify(type).get(any(ResultSet.class), eq(1));
            verify(borrowed, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "list", "limited", "filtered", "filteredLimited", "listThenApply", "listThenAccept" })
        void aLaterRowFailureReleasesHandlesReadByColumnOneGetObject(final String mode) throws SQLException {
            final Array first = mock(Array.class);
            final SQLException failure = new SQLException("second row");
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getObject(1)).thenReturn(first).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> list(mode, ColumnOne.GET_OBJECT)));
            verify(first).free();
            verify(mockResultSet).close();
        }

        @Test
        void aFailedCloseReleasesTheListOfBlobsReadByColumnOneGetBlob() throws SQLException {
            final Blob blob = mock(Blob.class);
            final SQLException failure = new SQLException("close");
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getBlob(1)).thenReturn(blob);
            doThrow(failure).when(mockResultSet).close();

            assertSame(failure, assertThrows(SQLException.class, () -> pq.list(ColumnOne.GET_BLOB)));
            verify(blob).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "list", "limited", "filtered" })
        void aUserRowMapperKeepsItsHandlesOnALaterRowFailure(final String mode) throws SQLException {
            final Array first = mock(Array.class);
            final SQLException failure = new SQLException("second row");
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getObject(1)).thenReturn(first).thenThrow(failure);

            assertSame(failure, assertThrows(SQLException.class, () -> list(mode, USER_MAPPER)));
            verify(first, never()).free();
        }

        @Test
        void aLimitedQueryChecksDeclinedBlobsAgainstAllDeliveredRows() throws SQLException {
            final SerialBlob shared = new SerialBlob(new byte[] { 1 });
            final SerialBlob equal = new SerialBlob(new byte[] { 1 });
            when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
            when(mockResultSet.next()).thenReturn(true, true, true);
            when(mockResultSet.getBlob(1)).thenReturn(shared, equal);
            when(mockResultSet.getBlob(2)).thenReturn(shared, shared);

            final var rows = pq.list(RowMapper.toCollection(ColumnGetter.GET_BLOB, size -> new HashSet<>()), 2);
            assertSame(shared, rows.get(0).iterator().next());
            assertSame(equal, rows.get(1).iterator().next());
            assertEquals(1, shared.length());
            verify(mockResultSet, times(2)).next();
        }

        @Test
        void columnOneListsStillDeliverEveryMatchingRowUpToTheLimit() throws SQLException {
            when(mockResultSet.next()).thenReturn(true, true, true, false);
            when(mockResultSet.getString(2)).thenReturn("keep", "skip", "keep");
            when(mockResultSet.getObject(1)).thenReturn("a", "c");

            assertEquals(List.of("a", "c"), pq.closeAfterExecution(false).list(rs -> "keep".equals(rs.getString(2)), ColumnOne.GET_OBJECT));

            when(mockResultSet.next()).thenReturn(true, true, true, false);
            when(mockResultSet.getObject(1)).thenReturn("x", "y", "z");
            assertEquals(List.of("x", "y"), pq.list(ColumnOne.GET_OBJECT, 2));
            assertEquals(List.of(), pq.list(ColumnOne.GET_OBJECT, 0));
        }

        @ParameterizedTest
        @ValueSource(strings = { "findOnlyOne", "findOnlyOneOrNull" })
        void aDuplicateRowReleasesTheBlobReadByColumnOneGetBlob(final String mode) throws SQLException {
            final Blob blob = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(blob);

            assertThrows(DuplicateResultException.class, () -> {
                if (mode.equals("findOnlyOne")) {
                    pq.findOnlyOne(ColumnOne.GET_BLOB);
                } else {
                    pq.findOnlyOneOrNull(ColumnOne.GET_BLOB);
                }
            });
            verify(blob).free();
            verify(mockResultSet).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "findFirst", "findFirstOrNull", "findFirstFiltered", "findFirstOrNullFiltered", "findOnlyOne" })
        void aFailedCloseReleasesTheSingleHandleReadByColumnOneGetObject(final String mode) throws SQLException {
            final Array handle = mock(Array.class);
            final SQLException failure = new SQLException("close");
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getObject(1)).thenReturn(handle);
            doThrow(failure).when(mockResultSet).close();

            assertSame(failure, assertThrows(SQLException.class, () -> findSingle(mode, ColumnOne.GET_OBJECT)));
            verify(handle).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "findFirst", "findFirstOrNullFiltered", "findOnlyOne" })
        void aUserRowMapperKeepsItsSingleHandleOnAFailedClose(final String mode) throws SQLException {
            final Array handle = mock(Array.class);
            final SQLException failure = new SQLException("close");
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getObject(1)).thenReturn(handle);
            doThrow(failure).when(mockResultSet).close();

            assertSame(failure, assertThrows(SQLException.class, () -> findSingle(mode, USER_MAPPER)));
            verify(handle, never()).free();
        }

        @Test
        void singleRowReadsStillDeliverTheValueAndSkipFilteredRows() throws SQLException {
            pq.closeAfterExecution(false);
            when(mockResultSet.next()).thenReturn(true, true, false);
            when(mockResultSet.getString(2)).thenReturn("skip", "keep");
            when(mockResultSet.getObject(1)).thenReturn("second");
            assertEquals("second", pq.findFirstOrNull(rs -> "keep".equals(rs.getString(2)), ColumnOne.GET_OBJECT));

            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getObject(1)).thenReturn("only");
            assertEquals("only", pq.findOnlyOne(ColumnOne.GET_OBJECT).get());

            when(mockResultSet.next()).thenReturn(false);
            assertNull(pq.findFirstOrNull(ColumnOne.GET_OBJECT));
            assertNull(pq.findOnlyOneOrNull(USER_MAPPER));

            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getObject(1)).thenReturn(null);
            assertThrows(NullPointerException.class, () -> pq.findFirstOrNull(ColumnOne.GET_OBJECT));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aDeferredQueryCloseFailureReleasesTheStreamedHandleReadByColumnOneGetObject(final boolean filtered) throws SQLException {
            final Array handle = mock(Array.class);
            final IllegalStateException failure = new IllegalStateException("query close");
            when(mockResultSet.next()).thenReturn(true, false);
            final PreparedQuery streamed = new PreparedQuery(mockPreparedStatement).onClose(() -> {
                throw failure;
            });
            when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);

            try (Stream<Object> rows = filtered ? streamed.stream(rs -> true, ColumnOne.GET_OBJECT) : streamed.stream(ColumnOne.GET_OBJECT)) {
                when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
                    rows.close();
                    return handle;
                });
                assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
            }
            verify(mockResultSet).close();
            verify(handle).free();
        }

        @Test
        void streamingDatasetsThroughTheBiExtractorReadsTheColumnLabelsOnce() throws SQLException {
            when(mockStmt.execute()).thenReturn(true);
            when(mockStmt.getMoreResults()).thenReturn(false);
            when(mockStmt.getUpdateCount()).thenReturn(-1);
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getObject(1)).thenReturn("v");

            try (Stream<Dataset> datasets = pq.streamAllResultSets(Jdbc.BiResultExtractor.TO_DATASET)) {
                final List<Dataset> all = datasets.toList();
                assertEquals(1, all.size());
                assertEquals(List.of("name"), all.get(0).columnNames());
            }
            verify(mockResultSet, times(1)).getMetaData();
        }

        private List<?> list(final String mode, final RowMapper<Object> mapper) throws SQLException {
            return switch (mode) {
                case "list" -> pq.list(mapper);
                case "limited" -> pq.list(mapper, 10);
                case "filtered" -> pq.list(rs -> true, mapper);
                case "filteredLimited" -> pq.list(rs -> true, mapper, 10);
                case "listThenApply" -> pq.listThenApply(mapper, rows -> rows);
                case "listThenAccept" -> {
                    pq.listThenAccept(mapper, rows -> {
                    });
                    yield null;
                }
                default -> throw new AssertionError(mode);
            };
        }

        private Object findSingle(final String mode, final RowMapper<Object> mapper) throws SQLException {
            return switch (mode) {
                case "findFirst" -> pq.findFirst(mapper);
                case "findFirstOrNull" -> pq.findFirstOrNull(mapper);
                case "findFirstFiltered" -> pq.findFirst(rs -> true, mapper);
                case "findFirstOrNullFiltered" -> pq.findFirstOrNull(rs -> true, mapper);
                case "findOnlyOne" -> pq.findOnlyOne(mapper);
                default -> throw new AssertionError(mode);
            };
        }
    }

    // -------------------------------------------------------------------------
    // Getter-based row handle ownership
    // -------------------------------------------------------------------------

    @Nested
    class GetterRowOwnership {
        private PreparedStatement mockStmt;
        private PreparedStatement mockPreparedStatement;
        private ResultSet mockResultSet;
        private ResultSetMetaData mockResultSetMetaData;
        private PreparedQuery pq;

        @BeforeEach
        void setUpMocks() throws SQLException {
            mockStmt = mock(PreparedStatement.class);
            mockPreparedStatement = mock(PreparedStatement.class);
            mockResultSet = mock(ResultSet.class);
            mockResultSetMetaData = mock(ResultSetMetaData.class);
            when(mockStmt.executeQuery()).thenReturn(mockResultSet, mockResultSet, mockResultSet);
            when(mockStmt.getResultSet()).thenReturn(mockResultSet, mockResultSet, mockResultSet);
            when(mockResultSet.getMetaData()).thenReturn(mockResultSetMetaData, mockResultSetMetaData, mockResultSetMetaData);
            when(mockResultSetMetaData.getColumnCount()).thenReturn(1, 1, 1, 1, 1, 1);
            when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("name", "name", "name", "name", "name");
            pq = new PreparedQuery(mockStmt);
        }

        private static RowMapper<?> rowMapper(final String kind) {
            return switch (kind) {
                case "toArray" -> RowMapper.toArray(ColumnGetter.GET_BLOB);
                case "toList" -> RowMapper.toList(ColumnGetter.GET_BLOB);
                case "builderToArray" -> RowMapper.builder().get(1, ColumnGetter.GET_BLOB).toArray();
                case "builderToList" -> RowMapper.builder().get(1, ColumnGetter.GET_BLOB).toList();
                default -> RowMapper.toCollection(ColumnGetter.GET_BLOB, size -> new ArrayList<>());
            };
        }

        private static BiRowMapper<?> biRowMapper(final String kind) {
            return switch (kind) {
                case "toArray" -> BiRowMapper.toArray(ColumnGetter.GET_BLOB);
                case "toList" -> BiRowMapper.toList(ColumnGetter.GET_BLOB);
                default -> BiRowMapper.toCollection(ColumnGetter.GET_BLOB, size -> new ArrayList<>());
            };
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "toCollection" })
        void aDuplicateRowReleasesTheCompletedRowOfAMapperCreatedContainer(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(handle);

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(rowMapper(kind)));
            verify(handle, kind.equals("toCollection") ? never() : times(1)).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "findFirst", "findOnlyOne", "list", "stream" })
        void aFailedCloseReleasesTheCompletedRow(final String mode) throws SQLException {
            final Blob handle = mock(Blob.class);
            final IllegalStateException failure = new IllegalStateException("close");
            final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
                throw failure;
            });
            when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getBlob(1)).thenReturn(handle);
            final RowMapper<?> mapper = RowMapper.toList(ColumnGetter.GET_BLOB);

            if (mode.equals("stream")) {
                try (Stream<?> rows = read.stream(mapper)) {
                    when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                        rows.close();
                        return handle;
                    });
                    assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
                }
            } else {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                    switch (mode) {
                        case "findFirst" -> read.findFirst(mapper);
                        case "findOnlyOne" -> read.findOnlyOne(mapper);
                        default -> read.list(mapper);
                    }
                }));
            }
            verify(handle).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "toCollection" })
        void aDuplicateRowReleasesTheCompletedRowOfABiMapperCreatedContainer(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(handle);

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(biRowMapper(kind)));
            verify(handle, kind.equals("toCollection") ? never() : times(1)).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "default", "named", "owned", "class", "borrowedDefault", "borrowed", "exactOwned", "exactBorrowed" })
        void scalarOwnershipFollowsTheGetterForTheActualLabel(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(handle);
            final ColumnGetter<Blob> borrowed = (rs, index) -> handle;
            final BiRowMapper<Blob> mapper = switch (kind) {
                case "default" -> BiRowMapper.builder(ColumnGetter.GET_BLOB).to(Blob.class);
                case "named" -> BiRowMapper.builder().get("name", ColumnGetter.GET_BLOB).to(Blob.class);
                case "owned" -> BiRowMapper.builder().get("name", ColumnGetter.owned(ResultSet::getBlob)).to(Blob.class);
                case "class" -> BiRowMapper.builder().getObject("name", Blob.class).to(Blob.class);
                case "borrowedDefault" -> BiRowMapper.builder(borrowed).get("NAME", ColumnGetter.GET_BLOB).to(Blob.class);
                case "exactOwned" -> BiRowMapper.builder().get("name", ColumnGetter.GET_BLOB).get("NAME", borrowed).to(Blob.class);
                case "exactBorrowed" -> BiRowMapper.builder().get("name", borrowed).get("NAME", ColumnGetter.GET_BLOB).to(Blob.class);
                default -> BiRowMapper.builder().get("name", borrowed).to(Blob.class);
            };
            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(mapper));
            verify(handle, kind.equals("borrowed") || kind.equals("exactBorrowed") ? never() : times(1)).free();
        }

        @SuppressWarnings("deprecation")
        @ParameterizedTest
        @ValueSource(strings = { "list", "adapter", "delivered" })
        void aScalarBuilderTransfersItsHandleOnlyOnDelivery(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.getBlob(1)).thenReturn(handle);
            final BiRowMapper<Blob> mapper = BiRowMapper.builder().get("name", ColumnGetter.GET_BLOB).to(Blob.class);
            if (kind.equals("delivered")) {
                when(mockResultSet.next()).thenReturn(true, false);
                assertSame(handle, pq.list(mapper).getFirst());
                verify(handle, never()).free();
            } else {
                final SQLException failure = new SQLException("advance");
                when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
                if (kind.equals("adapter")) {
                    assertSame(failure, assertThrows(SQLException.class, () -> pq.list(mapper.toRowMapper())));
                } else {
                    assertSame(failure, assertThrows(SQLException.class, () -> pq.list(mapper)));
                }
                verify(handle).free();
            }
        }

        @Test
        void aFailedListKeepsAHandleLentByAMixedScalarBuilderGetter() throws SQLException {
            final Blob external = mock(Blob.class);
            final SQLException failure = new SQLException("next");
            when(mockResultSet.next()).thenReturn(true, true).thenThrow(failure);
            when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));
            final ColumnGetter<Blob> borrowed = (rs, columnIndex) -> external;
            final BiRowMapper<Blob> mapper = BiRowMapper.builder().get("name", borrowed).to(Blob.class);

            assertSame(failure, assertThrows(SQLException.class, () -> pq.list(mapper)));
            verify(external, never()).free();
        }

        @Test
        void aMixedScalarValueThatIsACollectionIsNotTraversedOnFailure() throws SQLException {
            final Blob external = mock(Blob.class);
            final List<Blob> value = List.of(external);
            when(mockResultSet.next()).thenReturn(true, true);
            final ColumnGetter<Object> borrowed = (rs, columnIndex) -> value;
            final BiRowMapper<Object> mapper = BiRowMapper.builder().get("name", borrowed).to(Object.class);

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(mapper));
            verify(external, never()).free();
        }

        @Test
        void aMixedScalarBuilderReleasesAHandleFromAResolvedGetObjectGetter() throws SQLException {
            final Blob owned = mock(Blob.class);
            final Blob external = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(owned);
            final ColumnGetter<Blob> borrowedDefault = (rs, columnIndex) -> external;
            final BiRowMapper<Blob> mapper = BiRowMapper.builder(borrowedDefault).get("name", ColumnGetter.GET_OBJECT).to(Blob.class);

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(mapper));
            verify(owned).free();
            verify(external, never()).free();
        }

        @Test
        void onlyBuildersThatMayBorrowHandlesNeedMixedCleanup() {
            for (final Class<?> type : List.of(Object[].class, List.class, Map.class)) {
                assertFalse(BiRowMapper.builder().getInt("id").to(type) instanceof Jdbc.MixedColumns);
                assertFalse(BiRowMapper.builder(ColumnGetter.GET_BLOB).to(type) instanceof Jdbc.MixedColumns);
                assertFalse(BiRowMapper.builder().get("name", ColumnGetter.owned(ResultSet::getBlob)).to(type) instanceof Jdbc.MixedColumns);
                assertTrue(BiRowMapper.builder().get("name", ResultSet::getBlob).to(type) instanceof Jdbc.MixedColumns);
                assertTrue(BiRowMapper.builder(ResultSet::getBlob).getInt("id").to(type) instanceof Jdbc.MixedColumns);
            }
        }

        private static ColumnGetter<Blob> lending(final Blob external) {
            return (rs, columnIndex) -> rs.getBlob(columnIndex) == null ? null : external;
        }

        private static RowMapper<?> customGetterRowMapper(final String kind, final ColumnGetter<?> getter) {
            return switch (kind) {
                case "toArray" -> RowMapper.toArray(getter);
                case "toList" -> RowMapper.toList(getter);
                case "builderToArray" -> RowMapper.builder().get(1, getter).toArray();
                case "builderToList" -> RowMapper.builder().get(1, getter).toList();
                case "builderDefaultToArray" -> RowMapper.builder(getter).toArray();
                case "builderDefaultToList" -> RowMapper.builder(getter).toList();
                case "biToArrayAdapter" -> BiRowMapper.toArray(getter).toRowMapper();
                default -> BiRowMapper.toList(getter).toRowMapper();
            };
        }

        private static BiRowMapper<?> customGetterBiRowMapper(final String kind, final ColumnGetter<?> getter) {
            return switch (kind) {
                case "toArray" -> BiRowMapper.toArray(getter);
                case "toList" -> BiRowMapper.toList(getter);
                case "builderToArray" -> BiRowMapper.builder().get("name", getter).to(Object[].class);
                case "builderToList" -> BiRowMapper.builder().get("name", getter).to(List.class);
                case "rowToArrayAdapter" -> RowMapper.toArray(getter).toBiRowMapper();
                default -> RowMapper.toList(getter).toBiRowMapper();
            };
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "builderDefaultToArray", "builderDefaultToList", "biToArrayAdapter",
                "biToListAdapter" })
        void aDuplicateRowKeepsAHandleSuppliedByACustomGetter(final String kind) throws SQLException {
            final Blob external = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(customGetterRowMapper(kind, lending(external))));
            verify(external, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "rowToArrayAdapter", "rowToListAdapter" })
        void aDuplicateRowKeepsAHandleSuppliedByACustomGetterOfABiMapper(final String kind) throws SQLException {
            final Blob external = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(customGetterBiRowMapper(kind, lending(external))));
            verify(external, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList" })
        void mixedRowsReleaseOnlyTheBuiltInGettersHandles(final String kind) throws SQLException {
            final Blob owned = mock(Blob.class);
            final Blob external = mock(Blob.class);
            when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
            when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("data");
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(owned);
            when(mockResultSet.getBlob(2)).thenReturn(mock(Blob.class));
            final ColumnGetter<Blob> custom = lending(external);
            final RowMapper<?> mapper = switch (kind) {
                case "builderToArray" -> RowMapper.builder(ColumnGetter.GET_BLOB).get(2, custom).toArray();
                case "builderToList" -> RowMapper.builder(ColumnGetter.GET_BLOB).get(2, custom).toList();
                case "toArray" -> RowMapper.toArray((rs, columnIndex) -> columnIndex == 1 ? rs.getBlob(1) : custom.get(rs, columnIndex));
                default -> RowMapper.toList((rs, columnIndex) -> columnIndex == 1 ? rs.getBlob(1) : custom.get(rs, columnIndex));
            };

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(mapper));
            verify(owned, kind.startsWith("builder") ? times(1) : never()).free();
            verify(external, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "findFirst", "findOnlyOne", "list", "stream" })
        void aFailedCloseKeepsAHandleSuppliedByACustomGetter(final String mode) throws SQLException {
            final Blob external = mock(Blob.class);
            final IllegalStateException failure = new IllegalStateException("close");
            final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
                throw failure;
            });
            when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));
            final RowMapper<?> mapper = RowMapper.toList(lending(external));

            if (mode.equals("stream")) {
                try (Stream<?> rows = read.stream(mapper)) {
                    when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                        rows.close();
                        return mock(Blob.class);
                    });
                    assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
                }
            } else {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                    switch (mode) {
                        case "findFirst" -> read.findFirst(mapper);
                        case "findOnlyOne" -> read.findOnlyOne(mapper);
                        default -> read.list(mapper);
                    }
                }));
            }
            verify(external, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "findFirst", "findOnlyOne", "list", "stream", "adapter", "labelledMap", "map" })
        void aFailedCloseOfMixedRowsReleasesOnlyOwnedHandles(final String mode) throws SQLException {
            final Blob owned = mock(Blob.class);
            final Blob external = mock(Blob.class);
            final IllegalStateException failure = new IllegalStateException("close");
            final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
                throw failure;
            });
            when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
            when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
            when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("data");
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getBlob(1)).thenReturn(owned);
            final ColumnGetter<Blob> borrowed = (rs, index) -> external;
            final RowMapper<?> mapper = RowMapper.builder().get(1, ColumnGetter.GET_BLOB).get(2, borrowed).toArray();

            assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                switch (mode) {
                    case "findFirst" -> read.findFirst(mapper);
                    case "findOnlyOne" -> read.findOnlyOne(mapper);
                    case "adapter" -> read.list(mapper.toBiRowMapper().toRowMapper());
                    case "map" -> read.list(RowMapper.builder().get(1, ColumnGetter.GET_BLOB).get(2, borrowed).toMap());
                    case "labelledMap" -> read.list(BiRowMapper.builder(ColumnGetter.GET_BLOB).get("data", borrowed).to(Map.class));
                    case "stream" -> {
                        try (Stream<?> rows = read.stream(mapper)) {
                            when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                                rows.close();
                                return owned;
                            });
                            rows.toList();
                        }
                    }
                    default -> read.list(mapper);
                }
            }));
            verify(owned).free();
            verify(external, never()).free();
        }

        @Test
        void duplicateRowsDoNotReleaseDisplacedMapHandlesTwice() throws SQLException {
            final Blob displaced = mock(Blob.class);
            final Blob retained = mock(Blob.class);
            final Blob external = mock(Blob.class);
            when(mockResultSetMetaData.getColumnCount()).thenReturn(3);
            when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
            when(mockResultSetMetaData.getColumnLabel(3)).thenReturn("extra");
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(displaced);
            when(mockResultSet.getBlob(2)).thenReturn(retained);
            final RowMapper<?> mapper = RowMapper.builder(ColumnGetter.GET_BLOB).get(3, (rs, i) -> external).toMap();

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(mapper));
            verify(displaced).free();
            verify(retained).free();
            verify(external, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "duplicate", "advance", "partial", "borrowedOnly", "overriddenDefault" })
        void mixedRowsProtectBorrowedIdentitiesAndReleaseOtherColumns(final String mode) throws SQLException {
            final Blob external = mock(Blob.class);
            final Blob owned = mock(Blob.class);
            final SQLException failure = new SQLException("read");
            when(mockResultSetMetaData.getColumnCount()).thenReturn(3);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(owned);
            when(mockResultSet.getBlob(2)).thenReturn(external);
            final ColumnGetter<Blob> borrowed = (rs, index) -> external;
            final RowMapper.RowMapperBuilder builder = RowMapper.builder(borrowed).get(1, ColumnGetter.GET_BLOB).get(2, ColumnGetter.GET_BLOB);
            switch (mode) {
                case "partial" -> {
                    when(mockResultSet.getBlob(2)).thenThrow(failure);
                    assertSame(failure, assertThrows(SQLException.class, () -> pq.list(builder.get(1, borrowed).toList())));
                }
                case "advance", "borrowedOnly" -> {
                    when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
                    final RowMapper<?> mapper = mode.equals("advance") ? builder.toArray() : RowMapper.toList(borrowed);
                    assertSame(failure, assertThrows(SQLException.class, () -> pq.list(mapper)));
                }
                case "overriddenDefault" -> {
                    when(mockResultSet.getBlob(2)).thenReturn(owned);
                    assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(builder.getString(3).toArray()));
                }
                default -> assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(builder.toList()));
            }
            verify(external, never()).free();
            verify(owned, mode.equals("partial") || mode.equals("borrowedOnly") ? never() : times(1)).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "biToArrayAdapter" })
        void anExplicitTypeGetterMayLendItsHandle(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(handle);

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(customGetterRowMapper(kind, ColumnGetter.forType(Type.<Blob> of(Blob.class)))));
            verify(handle, never()).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "builderDefaultToArray", "biToArrayAdapter", "biToListAdapter",
                "builderGetObject" })
        void aDuplicateRowReleasesTheRowOfAClassBasedGetter(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(handle);

            final RowMapper<?> mapper = kind.equals("builderGetObject") ? RowMapper.builder().getObject(1, Blob.class).toList()
                    : customGetterRowMapper(kind, ColumnGetter.forType(Blob.class));
            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(mapper));
            verify(handle, times(1)).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList", "rowToArrayAdapter", "rowToListAdapter" })
        void aDuplicateRowReleasesTheRowOfABuiltInGetterOfABiMapper(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, true);
            when(mockResultSet.getBlob(1)).thenReturn(handle);

            assertThrows(DuplicateResultException.class, () -> pq.findOnlyOne(customGetterBiRowMapper(kind, ColumnGetter.GET_BLOB)));
            verify(handle, times(1)).free();
        }

        @ParameterizedTest
        @ValueSource(strings = { "toArray", "toList" })
        void aDeliveredRowIsNotReleased(final String kind) throws SQLException {
            final Blob handle = mock(Blob.class);
            when(mockResultSet.next()).thenReturn(true, false);
            when(mockResultSet.getBlob(1)).thenReturn(handle);

            final List<?> rows = pq.list(rowMapper(kind));
            assertEquals(1, rows.size());
            verify(handle, never()).free();
        }
    }

    // -------------------------------------------------------------------------
    // Undelivered handle release order (before statement/connection close)
    // -------------------------------------------------------------------------

    @Nested
    class UndeliveredHandleReleaseOrder {
        private Connection connection;
        private CallableStatement statement;
        private CallableQuery cq;

        @BeforeEach
        void prepareDataSourceQuery() throws SQLException {
            final DataSource dataSource = mock(DataSource.class);
            connection = mock(Connection.class);
            statement = mock(CallableStatement.class);
            final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.prepareCall("{call sample(?, ?)}")).thenReturn(statement);
            when(connection.getMetaData()).thenReturn(metadata);
            when(statement.getConnection()).thenReturn(connection);
            when(metadata.getDatabaseProductName()).thenReturn("H2");
            when(metadata.supportsMultipleOpenResults()).thenReturn(false);
            cq = JdbcUtil.prepareCallableQuery(dataSource, "{call sample(?, ?)}");
        }

        private void stubNoResults() throws SQLException {
            when(statement.execute()).thenReturn(false);
            when(statement.getUpdateCount()).thenReturn(-1);
        }

        private void stubResults(final ResultSet first, final ResultSet... rest) throws SQLException {
            when(statement.execute()).thenReturn(true);
            when(statement.getResultSet()).thenReturn(first, rest);
            when(statement.getMoreResults()).thenReturn(rest.length > 0, rest.length > 1, false);
            when(statement.getUpdateCount()).thenReturn(-1);
        }

        private static ResultSet resultWithHandle(final Object handle) throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(2);
            when(metadata.getColumnLabel(1)).thenReturn("item");
            when(metadata.getColumnLabel(2)).thenReturn("note");
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn(handle);
            return rs;
        }

        private Object readOutputs(final String mode) throws SQLException {
            final Jdbc.BiResultExtractor<String> extractor = (rs, labels) -> "row";
            return switch (mode) {
                case "execute" -> cq.executeAndGetOutParameters();
                case "first" -> cq.queryAndGetOutParameters();
                case "all" -> cq.queryAllResultSetsAndGetOutParameters();
                case "two" -> cq.query2ResultSetsAndGetOutParameters(extractor, extractor);
                case "three" -> cq.query3ResultSetsAndGetOutParameters(extractor, extractor, extractor);
                case "list" -> cq.listAndGetOutParameters(String.class);
                case "listAll" -> cq.listAllResultSetsAndGetOutParameters(String.class);
                default -> throw new AssertionError(mode);
            };
        }

        @ParameterizedTest
        @ValueSource(strings = { "execute", "first", "all", "two", "three", "list", "listAll" })
        void failedOutGetterFreesEarlierOutputsBeforeClosingStatementAndConnection(final String mode) throws SQLException {
            final Array array = mock(Array.class);
            final SQLException read = new SQLException("getInt");
            stubNoResults();
            when(statement.getArray(1)).thenReturn(array);
            when(statement.getInt(2)).thenThrow(read);
            cq.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.INTEGER);

            assertSame(read, assertThrows(SQLException.class, () -> readOutputs(mode)));

            final InOrder order = inOrder(array, statement, connection);
            order.verify(array).free();
            order.verify(statement).close();
            order.verify(connection).close();
            assertEquals(List.of(), List.of(read.getSuppressed()));
        }

        @ParameterizedTest
        @ValueSource(strings = { "first", "all" })
        void failedOutGetterFreesResultRowsBeforeClosingStatementAndConnection(final String mode) throws SQLException {
            final Array array = mock(Array.class);
            final ResultSet rows = resultWithHandle(array);
            final SQLException read = new SQLException("getInt");
            stubResults(rows);
            when(statement.getInt(1)).thenThrow(read);
            cq.registerOutParameter(1, Types.INTEGER);

            assertSame(read, assertThrows(SQLException.class, () -> readOutputs(mode)));

            final InOrder order = inOrder(array, statement, connection);
            order.verify(array).free();
            order.verify(statement).close();
            order.verify(connection).close();
            verify(rows).close();
        }

        @Test
        void failedLaterResultFreesEarlierDatasetsBeforeClosingStatementAndConnection() throws SQLException {
            final Array array = mock(Array.class);
            final SQLXML xml = mock(SQLXML.class);
            final ResultSet first = resultWithHandle(array);
            final ResultSet second = resultWithHandle(xml);
            final SQLException read = new SQLException("second column");
            stubResults(first, second);
            when(second.getObject(2)).thenThrow(read);

            assertSame(read, assertThrows(SQLException.class, cq::queryAllResultSets));

            final InOrder order = inOrder(array, statement, connection);
            order.verify(array).free();
            order.verify(statement).close();
            order.verify(connection).close();
            verify(xml).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void duplicateSingleValueIsFreedBeforeClosingStatementAndConnection(final boolean nonNull) throws SQLException {
            final Array array = mock(Array.class);
            final ResultSet rows = resultWithHandle(array);
            when(rows.next()).thenReturn(true, true, false);
            stubResults(rows);

            assertThrows(DuplicateResultException.class, () -> {
                if (nonNull) {
                    cq.queryForUniqueNonNull(Object.class);
                } else {
                    cq.queryForUniqueValue(Object.class);
                }
            });

            final InOrder order = inOrder(array, rows, statement, connection);
            order.verify(array).free();
            order.verify(rows).close();
            order.verify(statement).close();
            order.verify(connection).close();
        }

        @Test
        void fatalFreeBeforeCloseStillClosesStatementAndConnection() throws SQLException {
            final Array array = mock(Array.class);
            final SQLException read = new SQLException("getInt");
            final InternalError fatal = new InternalError("free");
            final IllegalStateException close = new IllegalStateException("close handler");
            stubNoResults();
            when(statement.getArray(1)).thenReturn(array);
            when(statement.getInt(2)).thenThrow(read);
            doThrow(fatal).when(array).free();
            cq.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.INTEGER).onClose(() -> {
                throw close;
            });

            assertSame(fatal, assertThrows(InternalError.class, cq::executeAndGetOutParameters));

            final InOrder order = inOrder(array, statement, connection);
            order.verify(array).free();
            order.verify(statement).close();
            order.verify(connection).close();
            assertEquals(List.of(read, close), List.of(fatal.getSuppressed()));
        }

        @Test
        void ordinaryFreeFailureBeforeCloseIsSuppressedAndClosesStillRun() throws SQLException {
            final Array array = mock(Array.class);
            final SQLXML xml = mock(SQLXML.class);
            final SQLException read = new SQLException("getInt");
            final SQLException free = new SQLException("free");
            stubNoResults();
            when(statement.getArray(1)).thenReturn(array);
            when(statement.getSQLXML(2)).thenReturn(xml);
            when(statement.getInt(3)).thenThrow(read);
            doThrow(free).when(array).free();
            cq.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.SQLXML).registerOutParameter(3, Types.INTEGER);

            assertSame(read, assertThrows(SQLException.class, cq::executeAndGetOutParameters));

            final InOrder order = inOrder(array, xml, statement, connection);
            order.verify(array).free();
            order.verify(xml).free();
            order.verify(statement).close();
            order.verify(connection).close();
            assertEquals(List.of(free), List.of(read.getSuppressed()));
        }

        @Test
        void handleSharedByResultRowAndOutValueIsFreedOnceBeforeClose() throws SQLException {
            final Array shared = mock(Array.class);
            final SQLException read = new SQLException("getInt");
            stubResults(resultWithHandle(shared));
            when(statement.getArray(1)).thenReturn(shared);
            when(statement.getInt(2)).thenThrow(read);
            cq.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.INTEGER);

            assertSame(read, assertThrows(SQLException.class, cq::queryAndGetOutParameters));

            verify(shared, times(1)).free();
            final InOrder order = inOrder(shared, statement, connection);
            order.verify(shared).free();
            order.verify(statement).close();
            order.verify(connection).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "execute", "first", "list" })
        void closeFailureStillReleasesOutputsAfterTheClose(final String mode) throws SQLException {
            final Array array = mock(Array.class);
            final IllegalStateException close = new IllegalStateException("close handler");
            stubNoResults();
            when(statement.getArray(1)).thenReturn(array);
            cq.registerOutParameter(1, Types.ARRAY).onClose(() -> {
                throw close;
            });

            assertSame(close, assertThrows(IllegalStateException.class, () -> readOutputs(mode)));

            final InOrder order = inOrder(array, statement);
            order.verify(statement).close();
            order.verify(array).free();
            verify(connection).close();
        }

        @Test
        void closeFailureStillReleasesSingleValueAfterTheClose() throws SQLException {
            final SQLXML xml = mock(SQLXML.class);
            final IllegalStateException close = new IllegalStateException("close handler");
            stubResults(resultWithHandle(xml));
            cq.onClose(() -> {
                throw close;
            });

            assertSame(close, assertThrows(IllegalStateException.class, () -> cq.queryForSingleValue(Object.class)));

            final InOrder order = inOrder(xml, statement);
            order.verify(statement).close();
            order.verify(xml).free();
        }

        @Test
        void multiResultCloseFailureWithVmErrorDuringHandleReleaseStillClosesQuery() throws SQLException {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Connection conn = mock(Connection.class);
            final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
            final ResultSet rs1 = mock(ResultSet.class);
            final ResultSet rs2 = mock(ResultSet.class);
            final ResultSetMetaData md = mock(ResultSetMetaData.class);
            final Array array = mock(Array.class);
            final SQLException drainFailure = new SQLException("streaming drain failed");
            final InternalError releaseVmError = new InternalError("free VM error");

            when(ps.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(dbmd);
            when(dbmd.getDriverName()).thenReturn("MySQL Connector/J");
            when(ps.getFetchSize()).thenReturn(Integer.MIN_VALUE);
            when(ps.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
            when(ps.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
            when(ps.execute()).thenReturn(true);
            when(ps.getUpdateCount()).thenReturn(-1);
            when(ps.getMoreResults()).thenReturn(true, true);
            when(ps.getResultSet()).thenReturn(rs1, rs2).thenThrow(drainFailure);

            when(rs1.getMetaData()).thenReturn(md);
            when(rs2.getMetaData()).thenReturn(md);
            when(md.getColumnCount()).thenReturn(1);
            when(md.getColumnLabel(1)).thenReturn("v");
            when(rs1.next()).thenReturn(true, false);
            when(rs1.getObject(1)).thenReturn(array);
            when(rs2.next()).thenReturn(true, false);
            when(rs2.getObject(1)).thenReturn("second");
            doThrow(releaseVmError).when(array).free();

            final PreparedQuery pq = new PreparedQuery(ps);
            final InternalError thrown = assertThrows(InternalError.class,
                    () -> pq.query2ResultSets(Jdbc.BiResultExtractor.toList(Object.class), Jdbc.BiResultExtractor.toList(Object.class)));

            assertSame(releaseVmError, thrown);
            assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
            assertTrue(pq.isClosed);
            final InOrder order = inOrder(array, ps);
            order.verify(array).free();
            order.verify(ps).close();
        }
    }

    public static class SkippableRowBean {
        private int id;
        private String name;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Test
    void asResultExtractorAdaptsSkippableBiResultExtractorForReadAndSkip() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        when(md.getColumnLabel(1)).thenReturn("id");
        when(md.getColumnLabel(2)).thenReturn("name");
        when(rs.next()).thenReturn(true, false);
        when(rs.getInt(1)).thenReturn(7);
        when(rs.getString(2)).thenReturn("seven");

        final Jdbc.BiResultExtractor<List<SkippableRowBean>> biExtractor = Jdbc.BiResultExtractor.toList(SkippableRowBean.class);
        assertTrue(biExtractor instanceof Jdbc.SkippableBiResultExtractor<?>);

        final List<SkippableRowBean> rows = new PreparedQuery(ps).query(biExtractor);
        assertEquals(1, rows.size());
        assertEquals(7, rows.getFirst().getId());
        assertEquals("seven", rows.getFirst().getName());

        final ResultSet rsSkip = mock(ResultSet.class);
        when(rsSkip.getMetaData()).thenReturn(md);
        when(rsSkip.next()).thenReturn(true, true, false);
        final Jdbc.ResultExtractor<List<SkippableRowBean>> adapted = AbstractQuery.asResultExtractor(biExtractor);
        assertTrue(adapted instanceof Jdbc.SkippableResultExtractor<?>);
        final List<SkippableRowBean> skipped = ((Jdbc.SkippableResultExtractor<List<SkippableRowBean>>) adapted).read(rsSkip, true, JdbcUtil.NOT_CANCELLED);
        assertTrue(skipped.isEmpty());
        verify(rsSkip, times(3)).next();
        verify(rsSkip, never()).getInt(1);
    }

    @Test
    void extractTupleResultKeepsSingleColumnNonListValueDirectly() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn("val");
        when(rs.next()).thenReturn(true, false);
        when(rs.getString(1)).thenReturn("scalar");

        final Jdbc.BiResultExtractor<String> singleScalar = (Jdbc.OwnedBiResultExtractor<String> & Jdbc.SingleColumn) (r, labels) -> r.next() ? r.getString(1)
                : null;
        final List<Object> owned = new ArrayList<>();
        final String extracted = AbstractQuery.extractTupleResult(rs, singleScalar, owned, null);

        assertEquals("scalar", extracted);
        assertEquals(1, owned.size());
        assertSame(extracted, owned.getFirst());
        verify(rs).close();
    }

    @Test
    void readMappedRowFinishesActiveBatchProjectionScopeOnSuccessAndFailure() throws SQLException {
        final PreparedStatement psOk = mock(PreparedStatement.class);
        final ResultSet rsOk = mock(ResultSet.class);
        when(psOk.executeQuery()).thenReturn(rsOk);
        when(rsOk.next()).thenReturn(true, false);
        when(rsOk.getString(1)).thenReturn("ok");

        final PreparedStatement psFail = mock(PreparedStatement.class);
        final ResultSet rsFail = mock(ResultSet.class);
        final SQLException readFailure = new SQLException("boom");
        when(psFail.executeQuery()).thenReturn(rsFail);
        when(rsFail.next()).thenReturn(true);
        when(rsFail.getString(1)).thenThrow(readFailure);

        try (BatchProjection.Handles handles = new BatchProjection.Handles();
             BatchProjection projection = new BatchProjection(null, ParserUtil.getBeanInfo(SkippableRowBean.class), new PropInfo[0], handles)) {
            assertEquals("ok", new PreparedQuery(psOk).findFirst(r -> r.getString(1)).orElseThrow());
            assertSame(readFailure, assertThrows(SQLException.class, () -> new PreparedQuery(psFail).findFirst(r -> r.getString(1))));
        }

        verify(rsOk).close();
        verify(psOk).close();
        verify(rsFail).close();
        verify(psFail).close();
    }
}
