package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.List;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.u.OptionalBoolean;
import com.landawn.abacus.util.u.OptionalByte;
import com.landawn.abacus.util.u.OptionalChar;
import com.landawn.abacus.util.u.OptionalDouble;
import com.landawn.abacus.util.u.OptionalFloat;
import com.landawn.abacus.util.u.OptionalInt;
import com.landawn.abacus.util.u.OptionalLong;
import com.landawn.abacus.util.u.OptionalShort;

class DaoImplReadOperationsTest extends DaoImplReadOperationsTestSupport {
    private static final long ID = 37L;
    private static final Condition BY_ID = Filters.eq("id", ID);

    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final ResultSet rows = mock(ResultSet.class);

    @BeforeEach
    void setUpDriver() throws SQLException {
        final DatabaseMetaData database = mock(DatabaseMetaData.class);
        when(database.getDatabaseProductName()).thenReturn("H2");
        when(database.getDatabaseProductVersion()).thenReturn("2");
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(database);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);
        when(statement.executeQuery()).thenReturn(rows);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(COLUMNS.size());
        for (int i = 0; i < COLUMNS.size(); i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(COLUMNS.get(i));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callbackReads")
    void collectionRead_onlyAcceptedRowsReachTheMapperOrConsumer(final String name, final ReadOperation operation) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getInt("score")).thenReturn(21, 9);
        when(rows.getString("name")).thenReturn("first", "second");

        assertEquals(operation.filtered() ? List.of("first") : List.of("first", "second"), operation.action().apply(dao, BY_ID));
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("singleReads")
    void singleRead_emptyCursorDoesNotCallTheMapper(final DaoStyle style, final String name, final SingleOperation operation) throws SQLException {
        final var dao = dao(style);

        assertEquals(Optional.empty(), operation.action().apply(dao, BY_ID));
        verify(rows, never()).getString("name");
        verify(rows, never()).getString(1);
        verify(statement).setFetchSize(operation.unique() ? 2 : 1);
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("collectionReads")
    void collectionRead_cursorFailure_preservesCauseAndClosesAllResources(final DaoStyle style, final String name, final ReadOperation operation)
            throws SQLException {
        final var dao = dao(style);
        final SQLException failure = new SQLException("cursor failed", "08006");
        when(rows.next()).thenThrow(failure);

        assertFailure(style == DaoStyle.UNCHECKED || operation.streaming(), failure, () -> operation.action().apply(dao, BY_ID));
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("singleReads")
    void singleRead_mapperFailure_keepsTheFetchHintAndClosesAllResources(final DaoStyle style, final String name, final SingleOperation operation)
            throws SQLException {
        final var dao = dao(style);
        final SQLException failure = new SQLException("conversion failed", "22018");
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("name")).thenThrow(failure);
        when(rows.getString(1)).thenThrow(failure);

        assertFailure(style == DaoStyle.UNCHECKED, failure, () -> operation.action().apply(dao, BY_ID));
        verify(statement).setFetchSize(operation.unique() ? 2 : 1);
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("paginationForms")
    void paginate_emptyFirstPage_bindsOnceAndReleasesTheCursor(final DaoStyle style, final PaginationForm form) throws SQLException {
        final var dao = dao(style);
        try (var pages = paginate(dao, form, (q, previous) -> {
            assertNull(previous);
            q.setLong(1, ID);
        }, rs -> rs.next() ? List.of(rs.getLong(1)) : List.of())) {
            verify(statement, never()).executeQuery();
            assertTrue(pages.limit(2).toList().isEmpty());
        }
        verifyRead();
    }

    @ParameterizedTest(name = "{0} by {1}")
    @MethodSource("scalarReads")
    void scalarRead_bindsTheRequestedIdAndUsesTheTypedGetter(final String operation, final String selector, final Object expected,
            final Throwables.Function<CrudDao<Record, Long, ?>, Object, SQLException> read) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBoolean(1)).thenReturn(true);
        when(rows.getString(1)).thenReturn("Z");
        when(rows.getByte(1)).thenReturn((byte) 7);
        when(rows.getShort(1)).thenReturn((short) 808);
        when(rows.getInt(1)).thenReturn(91);
        when(rows.getLong(1)).thenReturn(5_000_000_000L);
        when(rows.getFloat(1)).thenReturn(3.25f);
        when(rows.getDouble(1)).thenReturn(-4.75d);
        when(rows.getDate(1)).thenReturn(Date.valueOf("2024-02-29"));
        when(rows.getTime(1)).thenReturn(Time.valueOf("01:23:45"));
        when(rows.getTimestamp(1)).thenReturn(Timestamp.valueOf("2024-02-29 01:23:45.123456789"));
        when(rows.getBytes(1)).thenReturn(new byte[] { 0, -1 });

        final Object actual = read.apply(dao);
        if (expected instanceof final byte[] bytes) {
            assertArrayEquals(bytes, (byte[]) actual);
        } else {
            assertEquals(expected, actual);
        }
        verifyRead();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void queryForUniqueNonNull_duplicateRowsRejectSecondValueForIdOrCondition(final boolean byId) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("first");

        final Jdbc.RowMapper<String> mapper = rs -> rs.getString(1);
        assertThrows(DuplicateResultException.class,
                byId ? () -> dao.queryForUniqueNonNull("name", ID, mapper) : () -> dao.queryForUniqueNonNull("name", BY_ID, mapper));
        verify(rows).getString(1);
        verifyRead();
    }

    @ParameterizedTest(name = "unique = {0}")
    @ValueSource(booleans = { false, true })
    void mappedIdRead_missingRow_doesNotInvokeTheMapper(final boolean unique) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        final Jdbc.RowMapper<String> mapper = rs -> {
            throw new AssertionError("no row to map");
        };

        assertEquals(Optional.empty(), unique ? dao.queryForUniqueNonNull("name", ID, mapper) : dao.queryForSingleNonNull("name", ID, mapper));
        verifyRead();
    }

    @Test
    void exists_andFindFirst_emptyCursor_preserveAbsence() throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        assertFalse(dao.exists(BY_ID));
        verifyRead();
        clearInvocations(source, connection, statement, rows);
        assertEquals(Optional.empty(), dao.findFirst(BY_ID));
        verifyRead();
    }

    private CrudDao<Record, Long, ?> dao(final DaoStyle style) throws SQLException {
        final CrudDao<Record, Long, ?> dao = switch (style) {
            case MAPPED -> JdbcUtil.createDao(RecordDao.class, source);
            case DRIVER_TYPES -> JdbcUtil.createDao(RawRecordDao.class, source);
            case UNCHECKED -> JdbcUtil.createDao(UncheckedRecordDao.class, source);
        };
        // Exclude the connection used for dialect discovery.
        clearInvocations(source, connection, statement, rows);
        return dao;
    }

    private void verifyRead() throws SQLException {
        verify(source).getConnection();
        verify(statement).setLong(1, ID);
        verify(statement).executeQuery();
        verify(rows).close();
        verify(statement).close();
        verify(connection).close();
    }

    private static void assertFailure(final boolean unchecked, final SQLException failure, final Executable operation) {
        if (unchecked) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, operation).getCause());
        } else {
            assertSame(failure, assertThrows(SQLException.class, operation));
        }
    }

    private static Stream<Arguments> scalarReads() {
        return Stream.of(scalar("boolean", OptionalBoolean.of(true), d -> d.queryForBoolean("score", ID), d -> d.queryForBoolean("score", BY_ID)),
                scalar("char", OptionalChar.of('Z'), d -> d.queryForChar("name", ID), d -> d.queryForChar("name", BY_ID)),
                scalar("byte", OptionalByte.of((byte) 7), d -> d.queryForByte("score", ID), d -> d.queryForByte("score", BY_ID)),
                scalar("short", OptionalShort.of((short) 808), d -> d.queryForShort("score", ID), d -> d.queryForShort("score", BY_ID)),
                scalar("int", OptionalInt.of(91), d -> d.queryForInt("score", ID), d -> d.queryForInt("score", BY_ID)),
                scalar("long", OptionalLong.of(5_000_000_000L), d -> d.queryForLong("id", ID), d -> d.queryForLong("id", BY_ID)),
                scalar("float", OptionalFloat.of(3.25f), d -> d.queryForFloat("score", ID), d -> d.queryForFloat("score", BY_ID)),
                scalar("double", OptionalDouble.of(-4.75d), d -> d.queryForDouble("score", ID), d -> d.queryForDouble("score", BY_ID)),
                scalar("string", Nullable.of("Z"), d -> d.queryForString("name", ID), d -> d.queryForString("name", BY_ID)),
                scalar("date", Nullable.of(Date.valueOf("2024-02-29")), d -> d.queryForDate("name", ID), d -> d.queryForDate("name", BY_ID)),
                scalar("time", Nullable.of(Time.valueOf("01:23:45")), d -> d.queryForTime("name", ID), d -> d.queryForTime("name", BY_ID)),
                scalar("timestamp", Nullable.of(Timestamp.valueOf("2024-02-29 01:23:45.123456789")), d -> d.queryForTimestamp("name", ID),
                        d -> d.queryForTimestamp("name", BY_ID)),
                scalar("bytes", new byte[] { 0, -1 }, d -> d.queryForBytes("name", ID).orElseNull(), d -> d.queryForBytes("name", BY_ID).orElseNull()),
                scalar("single value", Nullable.of("Z"), d -> d.queryForSingleValue("name", ID, String.class),
                        d -> d.queryForSingleValue("name", BY_ID, String.class)),
                scalar("unique value", Nullable.of("Z"), d -> d.queryForUniqueValue("name", ID, String.class),
                        d -> d.queryForUniqueValue("name", BY_ID, String.class)),
                scalar("single non-null", Optional.of("Z"), d -> d.queryForSingleNonNull("name", ID, String.class),
                        d -> d.queryForSingleNonNull("name", BY_ID, String.class)),
                scalar("unique non-null", Optional.of("Z"), d -> d.queryForUniqueNonNull("name", ID, String.class),
                        d -> d.queryForUniqueNonNull("name", BY_ID, String.class)),
                scalar("mapped single", Optional.of("Z"), d -> d.queryForSingleNonNull("name", ID, rs -> rs.getString(1)),
                        d -> d.queryForSingleNonNull("name", BY_ID, rs -> rs.getString(1))),
                scalar("mapped unique", Optional.of("Z"), d -> d.queryForUniqueNonNull("name", ID, rs -> rs.getString(1)),
                        d -> d.queryForUniqueNonNull("name", BY_ID, rs -> rs.getString(1))))
                .flatMap(s -> s);
    }

    private static Stream<Arguments> scalar(final String operation, final Object expected,
            final Throwables.Function<CrudDao<Record, Long, ?>, Object, SQLException> byId,
            final Throwables.Function<CrudDao<Record, Long, ?>, Object, SQLException> byCondition) {
        return Stream.of(Arguments.of(operation, "id", expected, byId), Arguments.of(operation, "condition", expected, byCondition));
    }
}
