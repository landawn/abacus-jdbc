package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;

class DaoImplAnnotatedResultTest extends DaoImplAnnotatedQueryTestSupport {
    private static final String SELECT = "SELECT id FROM coverage_record WHERE score >= ?";

    @ParameterizedTest(name = "{0}")
    @MethodSource("scalars")
    void primitiveOptionals_readTheRequestedTypeAndOnlyProbeForDuplicatesWhenRequired(final String type, final Object expected, final ScalarRead first,
            final ScalarRead unique) throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBoolean(1)).thenReturn(true);
        when(rows.getString(1)).thenReturn("Z");
        when(rows.getByte(1)).thenReturn((byte) 7);
        when(rows.getShort(1)).thenReturn((short) 808);
        when(rows.getInt(1)).thenReturn(91);
        when(rows.getLong(1)).thenReturn(5_000_000_000L);
        when(rows.getFloat(1)).thenReturn(3.25f);
        when(rows.getDouble(1)).thenReturn(-4.75d);

        assertEquals(expected, first.apply(dao));
        verify(rows).next();
        assertEquals(expected, unique.apply(dao));
        verify(rows, times(3)).next();
        verify(statement, times(2)).setInt(1, 7);
        verify(rows, times(2)).close();
        verify(statement, times(2)).close();
        verify(connection, times(2)).close();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("existenceQueries")
    void existenceQueries_useRowPresenceAndLeaveTheFirstColumnUnread(final String method, final boolean resultWithRow, final ScalarRead query)
            throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, false);

        assertEquals(resultWithRow, query.apply(dao));
        assertEquals(!resultWithRow, query.apply(dao));

        verify(rows, times(2)).next();
        verify(rows, never()).getBoolean(1);
        verify(rows, never()).getObject(1);
        verify(rows, times(2)).close();
        verify(statement, times(2)).close();
    }

    private static Stream<Arguments> existenceQueries() {
        return Stream.of(Arguments.of("exists", true, (ScalarRead) d -> d.exists(7)), Arguments.of("exist", true, (ScalarRead) d -> d.exist(7)),
                Arguments.of("existsForScore", true, (ScalarRead) d -> d.existsForScore(7)),
                Arguments.of("existForScore", true, (ScalarRead) d -> d.existForScore(7)), Arguments.of("notExists", false, (ScalarRead) d -> d.notExists(7)),
                Arguments.of("notExist", false, (ScalarRead) d -> d.notExist(7)),
                Arguments.of("notExistsForScore", false, (ScalarRead) d -> d.notExistsForScore(7)),
                Arguments.of("notExistForScore", false, (ScalarRead) d -> d.notExistForScore(7)),
                Arguments.of("explicit exists overrides the name", true, (ScalarRead) d -> d.notExistsExplicit(7)));
    }

    @Test
    void similarNamesWithoutAWordBoundary_readTheSelectedBoolean() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true);
        when(rows.getBoolean(1)).thenReturn(false, true);

        assertFalse(dao.existingFlag(7));
        assertTrue(dao.notExistingFlag(7));

        verify(rows, times(2)).getBoolean(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void nullableResults_distinguishAnEmptyCursorFromOneNullRow(final boolean unique) throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(false, true, false);

        assertEquals(u.Nullable.empty(), unique ? dao.uniqueName(7) : dao.singleName(7));
        assertEquals(u.Nullable.of(null), unique ? dao.uniqueName(7) : dao.singleName(7));
        verify(statement, times(2)).setInt(1, 7);
        verify(rows, times(2)).close();
        verify(statement, times(2)).close();
    }

    @Test
    void nullableResults_onlyTheUniqueQueryRejectsASecondRow() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, true, true, false);
        when(rows.getString(1)).thenReturn("first");

        assertEquals(u.Nullable.of("first"), dao.singleName(7));
        verify(rows).next();
        assertThrows(DuplicateResultException.class, () -> dao.uniqueName(7));
        verify(rows, times(3)).next();
        verify(rows, times(2)).close();
        verify(statement, times(2)).close();
    }

    @Test
    void uniquePrimitive_emptyCursorReturnsDefaultAndDuplicateRowsAreRejected() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(false, true, true);
        assertEquals(0, dao.uniqueNumber(7));
        assertThrows(DuplicateResultException.class, () -> dao.uniqueNumber(7));
        verify(rows, times(2)).close();
        verify(statement, times(2)).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void voidSelect_stopsAfterTwoRowsWhenUniqueAndDrainsOtherwise(final boolean unique) throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(statement.execute()).thenReturn(true);
        when(rows.next()).thenReturn(true, true, true, false);
        if (unique) {
            assertThrows(DuplicateResultException.class, () -> dao.lockOne(7));
        } else {
            dao.lockAll(7);
        }
        verify(rows, times(unique ? 2 : 4)).next();
        verify(rows).close();
        verify(statement).close();
        verify(connection).close();
    }

    // A bare method name does not tell which of an application's DAO interfaces returned the extra row.
    @Test
    void voidSelect_secondRowOfUniqueQuery_namesTheDaoInterfaceAndMethod() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(statement.execute()).thenReturn(true);
        when(rows.next()).thenReturn(true, true, false);

        final DuplicateResultException e = assertThrows(DuplicateResultException.class, () -> dao.lockOne(7));

        assertTrue(e.getMessage().contains("ResultDao.lockOne"), e.getMessage());
    }

    @Test
    void voidSelect_driverReportsNoCursor_skipsResultAccess() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(statement.execute()).thenReturn(false);

        dao.lockOne(7);

        verify(statement).execute();
        verify(statement, never()).getResultSet();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void boxedVoidReadsTheCursorAndReturnsNullForOneResult() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(statement.execute()).thenReturn(true);
        when(rows.next()).thenReturn(true, false);

        assertNull(dao.lockBoxed(7));
        verify(rows, times(2)).next();
        verify(rows).close();
        verify(statement).close();
    }

    @Test
    void mappedResults_mergeOnTheConfiguredKeyAndRespectTheMapType() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(columns.getColumnLabel(1)).thenReturn("name");
        when(rows.next()).thenReturn(true, true, true, false);
        when(rows.getString(1)).thenReturn("beta", "alpha", "beta");

        final Map<String, Record> records = dao.byName(7);

        assertInstanceOf(TreeMap.class, records);
        assertEquals(List.of("alpha", "beta"), new ArrayList<>(records.keySet()));
        assertEquals("beta", records.get("beta").getName());
        verify(statement).setInt(1, 7);
        verify(rows).close();
    }

    @Test
    void mergedResults_findFirstAndListPreserveFirstEncounterOrder() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, true, true, false, true, true, true, false);
        when(rows.getObject(1)).thenReturn(8L, 3L, 8L, 8L, 3L, 8L);

        assertEquals(8L, dao.firstMerged(7).get().getId());
        assertEquals(List.of(8L, 3L), dao.listMerged(7).stream().map(Record::getId).toList());
        verify(rows, times(2)).close();
    }

    @Test
    void mergedResults_cardinalityIsCheckedAfterCombiningRepeatedIdentifiers() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, true, false, true, true, false, true, true, true, false);
        when(rows.getObject(1)).thenReturn(3L, 3L, 3L, 5L, 8L, 3L, 8L);

        assertEquals(3L, dao.mergedOne(7).get().getId());
        assertThrows(DuplicateResultException.class, () -> dao.mergedOne(7));
        assertEquals(List.of(8L, 3L), dao.mergedSet(7).stream().map(Record::getId).toList());
        verify(rows, times(3)).close();
    }

    @Test
    void mergedResults_secondEntityOfUniqueQuery_namesTheDaoInterfaceAndMethod() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getObject(1)).thenReturn(3L, 5L);

        final DuplicateResultException e = assertThrows(DuplicateResultException.class, () -> dao.mergedOne(7));

        assertTrue(e.getMessage().contains("ResultDao.mergedOne"), e.getMessage());
    }

    @Test
    void findFirst_optionalEntityMapsOnlyTheFirstRow() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getObject(1)).thenReturn(18L, 19L);
        when(rows.getLong(1)).thenReturn(18L, 19L);

        assertEquals(18L, dao.firstRecord(7).get().getId());
        verify(rows).next();
        verify(rows).close();
        verify(connection).close();
    }

    @Test
    void rawDataset_andOptionalEntity_handleAnEmptyCursor() throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        assertEquals(List.of("id"), new ArrayList<>(dao.rawRows(7).columnNames()));
        assertEquals(u.Optional.empty(), dao.oneRecord(7));
        verify(rows, times(2)).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "sorted", "navigable", "immutable", "sequenced", "iterable", "collection", "arrayList" })
    void collectionResults_respectTheDeclaredOrderingAndDuplicates(final String type) throws SQLException {
        final ResultDao dao = create(ResultDao.class);
        when(rows.next()).thenReturn(true, true, true, false);
        when(rows.getString(1)).thenReturn("b", "a", "b");
        final Iterable<String> result = switch (type) {
            case "sorted" -> dao.sorted(7);
            case "navigable" -> dao.navigable(7);
            case "immutable" -> {
                final ImmutableCollection<String> values = dao.immutable(7);
                assertInstanceOf(ImmutableList.class, values);
                yield values;
            }
            case "sequenced" -> dao.sequenced(7);
            case "iterable" -> dao.iterable(7);
            case "collection" -> dao.collection(7);
            case "arrayList" -> dao.arrayList(7);
            default -> throw new AssertionError(type);
        };
        final List<String> expected = switch (type) {
            case "sorted", "navigable" -> List.of("a", "b");
            case "sequenced" -> List.of("b", "a");
            default -> List.of("b", "a", "b");
        };

        final List<String> actual = new ArrayList<>();
        result.forEach(actual::add);
        assertEquals(expected, actual);
        verify(rows).close();
        verify(statement).close();
    }

    private static Stream<Arguments> scalars() {
        return Stream.of(pair("Boolean", u.OptionalBoolean.of(true), d -> d.firstBoolean(7), d -> d.onlyBoolean(7)),
                pair("Char", u.OptionalChar.of('Z'), d -> d.firstChar(7), d -> d.onlyChar(7)),
                pair("Byte", u.OptionalByte.of((byte) 7), d -> d.firstByte(7), d -> d.onlyByte(7)),
                pair("Short", u.OptionalShort.of((short) 808), d -> d.firstShort(7), d -> d.onlyShort(7)),
                pair("Int", u.OptionalInt.of(91), d -> d.firstInt(7), d -> d.onlyInt(7)),
                pair("Long", u.OptionalLong.of(5_000_000_000L), d -> d.firstLong(7), d -> d.onlyLong(7)),
                pair("Float", u.OptionalFloat.of(3.25f), d -> d.firstFloat(7), d -> d.onlyFloat(7)),
                pair("Double", u.OptionalDouble.of(-4.75d), d -> d.firstDouble(7), d -> d.onlyDouble(7)));
    }

    private static Arguments pair(final String name, final Object expected, final ScalarRead first, final ScalarRead unique) {
        return Arguments.of(name, expected, first, unique);
    }

    @FunctionalInterface
    private interface ScalarRead extends Throwables.Function<ResultDao, Object, SQLException> {
    }

    public interface ResultDao extends CrudDao<Record, Long, ResultDao> {
        @Query(SELECT)
        boolean exists(int minScore) throws SQLException;

        @Query(SELECT)
        Boolean exist(int minScore) throws SQLException;

        @Query(SELECT)
        Boolean existsForScore(int minScore) throws SQLException;

        @Query(SELECT)
        boolean existForScore(int minScore) throws SQLException;

        @Query(SELECT)
        Boolean notExists(int minScore) throws SQLException;

        @Query(SELECT)
        boolean notExist(int minScore) throws SQLException;

        @Query(SELECT)
        boolean notExistsForScore(int minScore) throws SQLException;

        @Query(SELECT)
        Boolean notExistForScore(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.exists)
        boolean notExistsExplicit(int minScore) throws SQLException;

        @Query("SELECT active FROM coverage_record WHERE id = ?")
        boolean existingFlag(int id) throws SQLException;

        @Query("SELECT inactive FROM coverage_record WHERE id = ?")
        boolean notExistingFlag(int id) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForSingle)
        u.OptionalBoolean firstBoolean(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForUnique)
        u.OptionalBoolean onlyBoolean(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findFirst)
        u.OptionalChar firstChar(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findOnlyOne)
        u.OptionalChar onlyChar(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForSingle)
        u.OptionalByte firstByte(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForUnique)
        u.OptionalByte onlyByte(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findFirst)
        u.OptionalShort firstShort(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findOnlyOne)
        u.OptionalShort onlyShort(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForSingle)
        u.OptionalInt firstInt(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForUnique)
        u.OptionalInt onlyInt(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findFirst)
        u.OptionalLong firstLong(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findOnlyOne)
        u.OptionalLong onlyLong(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForSingle)
        u.OptionalFloat firstFloat(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.queryForUnique)
        u.OptionalFloat onlyFloat(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findFirst)
        u.OptionalDouble firstDouble(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findOnlyOne)
        u.OptionalDouble onlyDouble(int minScore) throws SQLException;

        @Query(value = "SELECT name FROM coverage_record WHERE score >= ?", op = QueryOperation.queryForSingle)
        u.Nullable<String> singleName(int minScore) throws SQLException;

        @Query(value = "SELECT name FROM coverage_record WHERE score >= ?", op = QueryOperation.queryForUnique)
        u.Nullable<String> uniqueName(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findOnlyOne)
        int uniqueNumber(int minScore) throws SQLException;

        @Query(SELECT + " FOR UPDATE")
        void lockAll(int minScore) throws SQLException;

        @Query(value = SELECT + " FOR UPDATE", op = QueryOperation.queryForUnique)
        void lockOne(int minScore) throws SQLException;

        @Query(value = SELECT + " FOR UPDATE", op = QueryOperation.findOnlyOne)
        Void lockBoxed(int minScore) throws SQLException;

        @Query("SELECT name FROM coverage_record WHERE score >= ?")
        @MappedByKey(value = "name", mapClass = TreeMap.class)
        @MergedById
        Map<String, Record> byName(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findFirst)
        @MergedById
        u.Optional<Record> firstMerged(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.list)
        @MergedById
        List<Record> listMerged(int minScore) throws SQLException;

        @Query(SELECT)
        @MergedById("id")
        SequencedSet<Record> mergedSet(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findOnlyOne)
        @MergedById("id")
        u.Optional<Record> mergedOne(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findFirst)
        u.Optional<Record> firstRecord(int minScore) throws SQLException;

        @Query(value = SELECT, op = QueryOperation.findOnlyOne)
        u.Optional<Record> oneRecord(int minScore) throws SQLException;

        @Query(SELECT)
        @FetchColumnByEntityClass(false)
        Dataset rawRows(int minScore) throws SQLException;

        @Query(SELECT)
        ImmutableSortedSet<String> sorted(int minScore) throws SQLException;

        @Query(SELECT)
        ImmutableNavigableSet<String> navigable(int minScore) throws SQLException;

        @Query(SELECT)
        ImmutableCollection<String> immutable(int minScore) throws SQLException;

        @Query(SELECT)
        SequencedSet<String> sequenced(int minScore) throws SQLException;

        @Query(SELECT)
        Iterable<String> iterable(int minScore) throws SQLException;

        @Query(SELECT)
        Collection<String> collection(int minScore) throws SQLException;

        @Query(SELECT)
        ArrayList<String> arrayList(int minScore) throws SQLException;
    }

    // ---- Single-property handle ownership ----

    private static final Condition ALL_HANDLES = Filters.gt("id", 0);

    public record HandleRow(@Id long id, Blob payload, Clob body, Array items, @Type(clazz = BorrowedBlobType.class) Blob borrowed) {
    }

    public interface CheckedHandleDao extends ReadOnlyDao<HandleRow, CheckedHandleDao> {
    }

    public interface UncheckedHandleDao extends UncheckedReadOnlyDao<HandleRow, UncheckedHandleDao> {
    }

    public static final class BorrowedBlobType extends AbstractType<Blob> {
        public BorrowedBlobType() {
            super("DaoSinglePropertyBorrowedBlob");
        }

        @Override
        public Class<Blob> javaType() {
            return Blob.class;
        }

        @Override
        public Blob get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getBlob("borrowed");
        }

        @Override
        public String stringOf(final Blob value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Blob valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void singlePropertyList_laterRowFailureReleasesTheUndeliveredBlob() throws SQLException {
        final CheckedHandleDao dao = create(CheckedHandleDao.class);
        final Blob blob = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rows.next()).thenReturn(true).thenThrow(failure);
        when(rows.getBlob(1)).thenReturn(blob);

        assertSame(failure, assertThrows(SQLException.class, () -> dao.list("payload", ALL_HANDLES)));
        verify(blob).free();
    }

    @Test
    void singlePropertyList_uncheckedListReleasesTheClobWhenClosingFails() throws SQLException {
        final UncheckedHandleDao dao = create(UncheckedHandleDao.class);
        final Clob clob = mock(Clob.class);
        final SQLException failure = new SQLException("close");
        when(rows.next()).thenReturn(true, false);
        when(rows.getClob(1)).thenReturn(clob);
        doThrow(failure).when(rows).close();

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.list("body", ALL_HANDLES)).getCause());
        verify(clob).free();
    }

    @Test
    void singlePropertyStream_deferredStreamCloseFailureReleasesThePendingArray() throws SQLException {
        final CheckedHandleDao dao = create(CheckedHandleDao.class);
        final Array array = mock(Array.class);
        final LinkageError failure = new LinkageError("close");
        when(rows.next()).thenReturn(true, false);
        doThrow(failure).when(rows).close();

        try (var stream = dao.<Array> stream("items", ALL_HANDLES)) {
            when(rows.getArray(1)).thenAnswer(invocation -> {
                stream.close();
                return array;
            });
            assertSame(failure, assertThrows(LinkageError.class, stream::toList));
        }
        verify(array).free();
    }

    @Test
    void singlePropertyList_successfulListHandsTheArrayToTheCaller() throws SQLException {
        final CheckedHandleDao dao = create(CheckedHandleDao.class);
        final Array array = mock(Array.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getArray(1)).thenReturn(array);

        assertSame(array, dao.<Array> list("items", ALL_HANDLES).get(0));
        verify(array, never()).free();
    }

    @Test
    void singlePropertyStream_leavesDeliveredHandlesWithTheCaller() throws SQLException {
        final CheckedHandleDao dao = create(CheckedHandleDao.class);
        final Blob blob = mock(Blob.class);
        when(rows.next()).thenReturn(true).thenThrow(new SQLException("second row"));
        when(rows.getBlob(1)).thenReturn(blob);

        try (var stream = dao.<Blob> stream("payload", ALL_HANDLES)) {
            final var delivered = new ArrayList<Blob>();
            assertThrows(UncheckedSQLException.class, () -> stream.forEach(delivered::add));
            assertSame(blob, delivered.get(0));
        }
        verify(blob, never()).free();
    }

    @Test
    void singlePropertyList_customPropertyHandlerRetainsItsBorrowedBlobOnFailure() throws SQLException {
        final CheckedHandleDao dao = create(CheckedHandleDao.class);
        final Blob blob = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rows.next()).thenReturn(true).thenThrow(failure);
        when(rows.getBlob("borrowed")).thenReturn(blob);

        assertSame(failure, assertThrows(SQLException.class, () -> dao.list("borrowed", ALL_HANDLES)));
        verify(rows).getBlob("borrowed");
        verify(blob, never()).free();
    }

    // ---- Handles of a rejected read that belong to someone else ----

    public static final class RejectRead implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> dao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            throw new IllegalStateException("rejected");
        }
    }

    @Handler(impl = RejectRead.class)
    public interface RejectedHandleDao extends ReadOnlyDao<HandleRow, RejectedHandleDao> {
        @FetchColumnByEntityClass
        @Query("SELECT payload, borrowed FROM handle_row")
        Dataset annotatedCells() throws SQLException;
    }

    // A driver may return the very handle it was given for the condition. That one is the caller's; any other is freed.
    @ParameterizedTest(name = "{0}, echoed = {1}, cache scope = {2}")
    @CsvSource({ "query,true,false", "query,true,true", "query,false,false", "queryColumns,true,false", "queryColumns,true,true", "queryColumns,false,true",
            "single,true,false", "single,true,true", "single,false,false", "unique,true,false", "unique,false,true", "singleNonNull,true,false",
            "singleNonNull,false,false", "uniqueNonNull,true,true", "uniqueNonNull,false,false", "singleMapper,true,false", "singleMapper,false,false",
            "uniqueMapper,true,true", "uniqueMapper,false,false", "first,true,false", "first,false,false", "first,false,true", "firstColumns,false,false",
            "one,true,true", "one,false,false", "oneByType,false,false", "oneColumns,true,false", "list,true,false", "list,true,true", "list,false,false",
            "listColumns,false,false", "listFiltered,true,false", "listFiltered,false,false" })
    void rejectedBuiltInRead_keepsTheHandleBoundByTheCaller(final String read, final boolean echoed, final boolean cacheScope) throws SQLException {
        final RejectedHandleDao dao = create(RejectedHandleDao.class);
        final Blob input = mock(Blob.class);
        final Blob returned = echoed ? input : mock(Blob.class);
        final Condition cond = Filters.eq("payload", input);
        final Jdbc.RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.GET_BLOB;
        final Jdbc.BiRowMapper<Blob> biMapper = mapper.toBiRowMapper();
        when(columns.getColumnLabel(1)).thenReturn("payload");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(returned);

        try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
                switch (read) {
                    case "query" -> dao.query(cond);
                    case "queryColumns" -> dao.query(List.of("payload"), cond);
                    case "single" -> dao.queryForSingleValue("payload", cond, Blob.class);
                    case "unique" -> dao.queryForUniqueValue("payload", cond, Blob.class);
                    case "singleNonNull" -> dao.queryForSingleNonNull("payload", cond, Blob.class);
                    case "uniqueNonNull" -> dao.queryForUniqueNonNull("payload", cond, Blob.class);
                    case "singleMapper" -> dao.queryForSingleNonNull("payload", cond, mapper);
                    case "uniqueMapper" -> dao.queryForUniqueNonNull("payload", cond, mapper);
                    case "first" -> dao.findFirst(cond, mapper);
                    case "firstColumns" -> dao.findFirst(List.of("payload"), cond, biMapper);
                    case "one" -> dao.findOnlyOne(cond, biMapper);
                    case "oneByType" -> dao.findOnlyOne(cond, Jdbc.BiRowMapper.to(Blob.class));
                    case "oneColumns" -> dao.findOnlyOne(List.of("payload"), cond, mapper);
                    case "list" -> dao.list(cond, mapper);
                    case "listColumns" -> dao.list(List.of("payload"), cond, biMapper);
                    case "listFiltered" -> dao.list(List.of("payload"), cond, rs -> true, mapper);
                    default -> throw new AssertionError(read);
                }
            });
            assertEquals("rejected", failure.getMessage());
        }

        verify(statement).setBlob(1, input);
        verify(input, never()).free();
        if (!echoed) {
            verify(returned).free();
        }
    }

    // A callback lends its handle to the caller's own code, so a rejected read leaves it open.
    @ParameterizedTest
    @ValueSource(strings = { "first", "one", "list" })
    void rejectedBuiltInRead_keepsTheHandleReadByACallback(final String read) throws SQLException {
        final RejectedHandleDao dao = create(RejectedHandleDao.class);
        final Blob lent = mock(Blob.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(lent);

        assertThrows(IllegalStateException.class, () -> {
            switch (read) {
                case "first" -> dao.findFirst(ALL_HANDLES, rs -> rs.getBlob(1));
                case "one" -> dao.findOnlyOne(ALL_HANDLES, (rs, labels) -> rs.getBlob(1));
                case "list" -> dao.list(ALL_HANDLES, rs -> rs.getBlob(1));
                default -> throw new AssertionError(read);
            }
        });
        verify(rows).getBlob(1);
        verify(lent, never()).free();
    }

    public interface RefreshingHandleDao extends ReadOnlyDao<HandleRow, RefreshingHandleDao> {
        @CacheResult
        @Query("SELECT COUNT(*) FROM handle_row")
        int total() throws SQLException;

        @Override
        @RefreshCache
        <V> u.Optional<V> queryForSingleNonNull(String singleSelectPropName, Condition cond, Jdbc.RowMapper<? extends V> rowMapper) throws SQLException;

        @Override
        @RefreshCache
        <R> List<R> list(Condition cond, Jdbc.RowMapper<? extends R> rowMapper) throws SQLException;
    }

    // The read succeeded, but the invalidation that follows it fails, so nobody receives the Blob.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedCacheRefresh_freesTheUndeliveredHandleOfAnOwnedMapper(final boolean list) throws SQLException {
        final IllegalStateException failure = new IllegalStateException("refresh failed");
        final Jdbc.DaoCache cache = mock(Jdbc.DaoCache.class);
        doThrow(failure).when(cache).update(any(), any(), any(), any(), any());
        final RefreshingHandleDao dao = JdbcUtil.createDao(RefreshingHandleDao.class, source, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
        final Blob blob = mock(Blob.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(blob);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> {
            if (list) {
                dao.list(ALL_HANDLES, Jdbc.Columns.ColumnOne.GET_BLOB);
            } else {
                dao.queryForSingleNonNull("payload", ALL_HANDLES, Jdbc.Columns.ColumnOne.GET_BLOB);
            }
        }));
        verify(blob).free();
    }

    // The same when the read runs with a rewritten copy of the condition: here without the line comment of the literal.
    @ParameterizedTest(name = "{0}, cache scope = {1}")
    @CsvSource({ "query,false", "query,true", "queryColumns,false", "queryColumns,true", "single,false", "single,true", "uniqueNonNull,false",
            "singleMapper,true" })
    void rejectedBuiltInRead_withARewrittenLiteral_keepsTheHandleBoundByTheCaller(final String read, final boolean cacheScope) throws SQLException {
        final RejectedHandleDao dao = create(RejectedHandleDao.class);
        final Blob input = mock(Blob.class);
        final Condition cond = Filters.and(Filters.expr("1 = 1 --note\n"), Filters.eq("payload", input));
        when(columns.getColumnLabel(1)).thenReturn("payload");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(input);

        try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
                switch (read) {
                    case "query" -> dao.query(cond);
                    case "queryColumns" -> dao.query(List.of("payload"), cond);
                    case "single" -> dao.queryForSingleValue("payload", cond, Blob.class);
                    case "uniqueNonNull" -> dao.queryForUniqueNonNull("payload", cond, Blob.class);
                    case "singleMapper" -> dao.queryForSingleNonNull("payload", cond, Jdbc.Columns.ColumnOne.GET_BLOB);
                    default -> throw new AssertionError(read);
                }
            });
            assertEquals("rejected", failure.getMessage());
        }

        verify(statement).setBlob(1, input);
        verify(input, never()).free();
    }

    public record BlobKeyRow(@Id Blob id, Blob payload) {
    }

    @Handler(impl = RejectRead.class)
    public interface RejectedBlobKeyDao extends CrudDao<BlobKeyRow, Blob, RejectedBlobKeyDao> {
    }

    @ParameterizedTest(name = "{0}, echoed = {1}")
    @CsvSource({ "single,true", "single,false", "unique,true", "singleNonNull,true", "uniqueNonNull,true", "singleMapper,true", "uniqueMapper,true",
            "uniqueMapper,false" })
    void rejectedReadById_keepsAHandleUsedAsTheId(final String read, final boolean echoed) throws SQLException {
        final RejectedBlobKeyDao dao = create(RejectedBlobKeyDao.class);
        final Blob id = mock(Blob.class);
        final Blob returned = echoed ? id : mock(Blob.class);
        final Jdbc.RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.GET_BLOB;
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(returned);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            switch (read) {
                case "single" -> dao.queryForSingleValue("payload", id, Blob.class);
                case "unique" -> dao.queryForUniqueValue("payload", id, Blob.class);
                case "singleNonNull" -> dao.queryForSingleNonNull("payload", id, Blob.class);
                case "uniqueNonNull" -> dao.queryForUniqueNonNull("payload", id, Blob.class);
                case "singleMapper" -> dao.queryForSingleNonNull("payload", id, mapper);
                case "uniqueMapper" -> dao.queryForUniqueNonNull("payload", id, mapper);
                default -> throw new AssertionError(read);
            }
        });

        assertEquals("rejected", failure.getMessage());
        verify(statement).setBlob(1, id);
        verify(id, never()).free();
        if (!echoed) {
            verify(returned).free();
        }
    }

    // The type handler of a property keeps the ownership of a handle it lends; the driver's own handle beside it is freed.
    @ParameterizedTest
    @ValueSource(strings = { "query", "queryColumns", "annotated" })
    void rejectedDataset_keepsTheHandleLentByACustomPropertyHandler(final String read) throws SQLException {
        final RejectedHandleDao dao = create(RejectedHandleDao.class);
        final Blob owned = mock(Blob.class);
        final Blob lent = mock(Blob.class);
        when(columns.getColumnCount()).thenReturn(2);
        when(columns.getColumnLabel(1)).thenReturn("payload");
        when(columns.getColumnLabel(2)).thenReturn("borrowed");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(owned);
        when(rows.getBlob("borrowed")).thenReturn(lent);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            switch (read) {
                case "query" -> dao.query(ALL_HANDLES);
                case "queryColumns" -> dao.query(List.of("payload", "borrowed"), ALL_HANDLES);
                case "annotated" -> dao.annotatedCells();
                default -> throw new AssertionError(read);
            }
        });

        assertEquals("rejected", failure.getMessage());
        verify(rows).getBlob("borrowed");
        verify(owned).free();
        verify(lent, never()).free();
    }

    // ---- Non-null RowMapper handle release ----

    public interface DocumentDao extends CrudDao<Document, Long, DocumentDao> {
    }

    public interface TransactionalDocumentDao extends CrudDao<Document, Long, TransactionalDocumentDao> {
        @Override
        @Transactional
        <V> u.Optional<V> queryForSingleNonNull(String singleSelectPropName, Condition cond, Jdbc.RowMapper<? extends V> rowMapper) throws SQLException;

        @Override
        @Transactional
        <V> u.Optional<V> queryForUniqueNonNull(String singleSelectPropName, Condition cond, Jdbc.RowMapper<? extends V> rowMapper) throws SQLException;

        @Override
        @Transactional
        <R> u.Optional<R> findFirst(Condition cond, Jdbc.RowMapper<? extends R> rowMapper) throws SQLException;

        @Override
        @Transactional
        <R> List<R> list(Condition cond, Jdbc.RowMapper<? extends R> rowMapper) throws SQLException;
    }

    public static class Document {
        @Id
        private Long id;
        private byte[] content;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public byte[] getContent() {
            return content;
        }

        public void setContent(final byte[] content) {
            this.content = content;
        }
    }

    @Nested
    class NonNullMapperHandleReleaseTests {
        private static final long DOC_ID = 5L;

        private final ResultSet docRows = mock(ResultSet.class);
        private final Blob blob = mock(Blob.class);
        private DocumentDao dao;

        private final DataSource ds = mock(DataSource.class);
        private final Connection conn = mock(Connection.class);

        @BeforeEach
        void createDocumentDao() throws SQLException {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
            when(dbMeta.getDatabaseProductName()).thenReturn("H2");
            when(dbMeta.getDatabaseProductVersion()).thenReturn("2");
            when(ds.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(dbMeta);
            when(conn.prepareStatement(anyString())).thenReturn(stmt);
            when(stmt.getConnection()).thenReturn(conn);
            when(stmt.executeQuery()).thenReturn(docRows);
            when(docRows.getBlob(1)).thenReturn(blob);
            dao = JdbcUtil.createDao(DocumentDao.class, ds);
        }

        private u.Optional<Blob> read(final boolean unique, final boolean byId) throws SQLException {
            final Jdbc.RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.GET_BLOB;

            if (byId) {
                return unique ? dao.queryForUniqueNonNull("content", DOC_ID, mapper) : dao.queryForSingleNonNull("content", DOC_ID, mapper);
            }

            return unique ? dao.queryForUniqueNonNull("content", Filters.eq("id", DOC_ID), mapper)
                    : dao.queryForSingleNonNull("content", Filters.eq("id", DOC_ID), mapper);
        }

        @ParameterizedTest(name = "byId = {0}")
        @ValueSource(booleans = { false, true })
        void duplicateRow_freesTheHandleOfTheFirstRow(final boolean byId) throws SQLException {
            when(docRows.next()).thenReturn(true, true, false);

            assertThrows(DuplicateResultException.class, () -> read(true, byId));
            verify(blob).free();
        }

        @ParameterizedTest(name = "unique = {0}, byId = {1}")
        @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
        void failedClose_freesTheUndeliveredHandle(final boolean unique, final boolean byId) throws SQLException {
            final SQLException failure = new SQLException("close failed");
            when(docRows.next()).thenReturn(true, false);
            doThrow(failure).when(docRows).close();

            assertSame(failure, assertThrows(SQLException.class, () -> read(unique, byId)));
            verify(blob).free();
        }

        // The read succeeded, so only the invocation scope can release the Blob when its commit fails afterwards.
        @ParameterizedTest(name = "unique = {0}")
        @ValueSource(booleans = { false, true })
        void failedCommit_freesTheUndeliveredHandleOfAnOwnedMapper(final boolean unique) throws SQLException {
            final TransactionalDocumentDao txDao = JdbcUtil.createDao(TransactionalDocumentDao.class, ds);
            final Jdbc.RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.GET_BLOB;
            final Condition cond = Filters.eq("id", DOC_ID);
            when(docRows.next()).thenReturn(true, false);
            doThrow(new SQLException("commit failed")).when(conn).commit();

            assertThrows(UncheckedSQLException.class,
                    () -> (unique ? txDao.queryForUniqueNonNull("content", cond, mapper) : txDao.queryForSingleNonNull("content", cond, mapper)).isPresent());
            verify(blob).free();
        }

        @ParameterizedTest(name = "list = {0}")
        @ValueSource(booleans = { false, true })
        void failedCommit_freesTheUndeliveredHandlesOfARowRead(final boolean list) throws SQLException {
            final TransactionalDocumentDao txDao = JdbcUtil.createDao(TransactionalDocumentDao.class, ds);
            final Jdbc.RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.GET_BLOB;
            when(docRows.next()).thenReturn(true, false);
            doThrow(new SQLException("commit failed")).when(conn).commit();

            assertThrows(UncheckedSQLException.class, () -> {
                if (list) {
                    txDao.list(Filters.eq("id", DOC_ID), mapper);
                } else {
                    txDao.findFirst(Filters.eq("id", DOC_ID), mapper);
                }
            });
            verify(blob).free();
        }

        @Test
        void failedCommit_keepsTheHandleLentByACallback() throws SQLException {
            final TransactionalDocumentDao txDao = JdbcUtil.createDao(TransactionalDocumentDao.class, ds);
            when(docRows.next()).thenReturn(true, false);
            doThrow(new SQLException("commit failed")).when(conn).commit();

            assertThrows(UncheckedSQLException.class, () -> txDao.<Blob> queryForSingleNonNull("content", Filters.eq("id", DOC_ID), rs -> rs.getBlob(1)));
            verify(blob, never()).free();
        }

        @ParameterizedTest(name = "unique = {0}, byId = {1}")
        @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
        void deliveredHandle_belongsToTheCaller(final boolean unique, final boolean byId) throws SQLException {
            when(docRows.next()).thenReturn(true, false);

            assertSame(blob, read(unique, byId).orElseThrow());
            verify(blob, never()).free();
        }

        @ParameterizedTest(name = "unique = {0}, byId = {1}")
        @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
        void nullMappedValue_isRejected(final boolean unique, final boolean byId) throws SQLException {
            when(docRows.next()).thenReturn(true, false);
            when(docRows.getBlob(1)).thenReturn(null);

            assertThrows(NullPointerException.class, () -> read(unique, byId));
            verify(docRows).close();
        }
    }

    // ---- Generic intermediate interface result mapping ----

    public interface ArrayRows<T> {
        @Query("SELECT name, UPPER(name) FROM gim_user WHERE id = 1")
        T[] findPair();

        @Query("SELECT name, UPPER(name) FROM gim_user ORDER BY id")
        List<T[]> listPairs();
    }

    public interface ArrayDao extends UncheckedCrudDao<GimUser, Long, ArrayDao>, ArrayRows<String> {
    }

    public interface SingleDetails<T> {
        @Query("SELECT '{\"name\":\"a\"}', NULL FROM gim_user WHERE id = 1")
        T[] findDetails();
    }

    public interface MultipleDetails<T> {
        @Query("SELECT NULL, '{\"name\":\"b\"}' FROM gim_user ORDER BY id")
        List<T[]> listDetails();
    }

    public interface MapArrayDao extends UncheckedCrudDao<GimUser, Long, MapArrayDao>, SingleDetails<Map<String, Object>> {
    }

    public interface MapArrayListDao extends UncheckedCrudDao<GimUser, Long, MapArrayListDao>, MultipleDetails<Map<String, Object>> {
    }

    public interface WholeBase<M, L, O, P, V> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey("id")
        M mapAll();

        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MergedById("id")
        L mergedAll();

        @Query("SELECT id, name FROM gim_user WHERE id = :id")
        @MergedById("id")
        O mergedOne(@Bind("id") long id);

        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @PrefixFieldMapping("n=name")
        P prefixedAll();

        @Query("INSERT INTO gim_user (id, name) VALUES (:id, :name)")
        V insertOne(GimUser user);
    }

    public interface WholeDao
            extends UncheckedCrudDao<GimUser, Long, WholeDao>, WholeBase<Map<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface LinkedMapBase<M> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey(value = "id", mapClass = LinkedHashMap.class)
        M linkedAll();
    }

    public interface LinkedMapDao extends UncheckedCrudDao<GimUser, Long, LinkedMapDao>, LinkedMapBase<LinkedHashMap<Long, GimUser>> {
    }

    public interface DefaultMapClassForLinkedMapDao extends UncheckedCrudDao<GimUser, Long, DefaultMapClassForLinkedMapDao>,
            WholeBase<LinkedHashMap<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface StringKeyMapDao
            extends UncheckedCrudDao<GimUser, Long, StringKeyMapDao>, WholeBase<Map<String, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface StringElementListDao extends UncheckedCrudDao<GimUser, Long, StringElementListDao>,
            WholeBase<Map<Long, GimUser>, List<String>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface JavaOptionalDao extends UncheckedCrudDao<GimUser, Long, JavaOptionalDao>,
            WholeBase<Map<Long, GimUser>, List<GimUser>, java.util.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface JavaStreamDao extends UncheckedCrudDao<GimUser, Long, JavaStreamDao>,
            WholeBase<Map<Long, GimUser>, java.util.stream.Stream<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface StringElementPrefixDao extends UncheckedCrudDao<GimUser, Long, StringElementPrefixDao>,
            WholeBase<Map<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<String>, Long> {
    }

    public interface StringInsertReturnDao extends UncheckedCrudDao<GimUser, Long, StringInsertReturnDao>,
            WholeBase<Map<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, String> {
    }

    public interface BatchInsertBase<R> {
        @Query(value = "INSERT INTO gim_user (id, name) VALUES (:id, :name)", batch = true)
        R insertAll(List<GimUser> users);
    }

    public interface StringBatchInsertReturnDao extends UncheckedCrudDao<GimUser, Long, StringBatchInsertReturnDao>, BatchInsertBase<List<String>> {
    }

    public interface ProcedureBase<T> {
        @Query(value = "call gim_proc()", procedure = true)
        T callProc();
    }

    public interface StringOutParametersProcedureDao
            extends UncheckedCrudDao<GimUser, Long, StringOutParametersProcedureDao>, ProcedureBase<Tuple2<List<GimUser>, String>> {
    }

    public interface CachedBase<C> {
        @CacheResult(enabled = true)
        default C cachedStream() {
            return null;
        }
    }

    public interface CachedStreamDao
            extends UncheckedNonUpdateCrudDao<GimUser, Long, CachedStreamDao>, CachedBase<com.landawn.abacus.util.stream.Stream<GimUser>> {
    }

    public interface NestedBase<M> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey("id")
        M mapAll();
    }

    public interface NestedMid<K, V> extends NestedBase<Map<K, V>> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey("id")
        Map<K, V> mapAllDeclared();

        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MergedById("id")
        Collection<V> merged();

        @Query("SELECT id, name FROM gim_user WHERE id = :id")
        @MergedById("id")
        u.Optional<V> mergedOne(@Bind("id") K id);
    }

    public interface NestedDao extends UncheckedCrudDao<GimUser, Long, NestedDao>, NestedMid<Long, GimUser> {
    }

    public interface NestedMapOnlyMid<K, V> extends NestedBase<Map<K, V>> {
    }

    public interface NestedStringValueDao extends UncheckedCrudDao<GimUser, Long, NestedStringValueDao>, NestedMapOnlyMid<Long, String> {
    }

    @Table("gim_user")
    public static class GimUser {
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

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class GenericIntermediateResultMappingTests {
        private static final String USER = GimUser.class.getName();

        private final JdbcDataSource dataSource = new JdbcDataSource();
        private Connection keeper;

        @BeforeAll
        void createDatabase() throws SQLException {
            dataSource.setURL("jdbc:h2:mem:dao_impl_generic_intermediate_result_mapping_" + System.nanoTime());
            keeper = dataSource.getConnection();

            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE gim_user (id BIGINT PRIMARY KEY, name VARCHAR(64))");
                stmt.execute("INSERT INTO gim_user VALUES (1, 'a'), (2, 'b')");
            }
        }

        @AfterAll
        void closeDatabase() throws SQLException {
            if (keeper != null) {
                try (Statement stmt = keeper.createStatement()) {
                    stmt.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @Test
        void typeVariablesBoundToTheWholeReturnType_areResolved() {
            final WholeDao dao = JdbcUtil.createDao(WholeDao.class, dataSource);

            final Map<Long, GimUser> byId = dao.mapAll();
            assertEquals(HashMap.class, byId.getClass());
            assertEquals(List.of(1L, 2L), new ArrayList<>(new java.util.TreeSet<>(byId.keySet())));
            assertEquals("b", byId.get(2L).getName());

            final List<GimUser> merged = dao.mergedAll();
            assertEquals(2, merged.size());
            assertEquals("a", merged.get(0).getName());

            assertEquals("b", dao.mergedOne(2L).map(GimUser::getName).orElseThrow());
            assertTrue(dao.mergedOne(99L).isEmpty());

            final List<GimUser> prefixed = dao.prefixedAll();
            assertEquals(2, prefixed.size());
            assertEquals("a", prefixed.get(0).getName());

            final GimUser inserted = new GimUser();
            inserted.setId(3L);
            inserted.setName("c");
            assertEquals(3L, dao.insertOne(inserted));
            dao.deleteById(3L);

            final LinkedHashMap<Long, GimUser> linked = JdbcUtil.createDao(LinkedMapDao.class, dataSource).linkedAll();
            assertEquals(List.of(1L, 2L), new ArrayList<>(linked.keySet()));
        }

        @Test
        void typeVariablesBoundThroughANestedIntermediateInterface_areResolved() {
            final NestedDao dao = JdbcUtil.createDao(NestedDao.class, dataSource);

            assertEquals(2, dao.mapAll().size());
            assertEquals("a", dao.mapAll().get(1L).getName());
            assertEquals(2, dao.mapAllDeclared().size());
            assertEquals(2, dao.merged().size());
            assertEquals("b", dao.mergedOne(2L).map(GimUser::getName).orElseThrow());
        }

        @Test
        void boundComponentTypeIsUsedForArrayRowsAndListsOfArrayRows() {
            final ArrayDao dao = JdbcUtil.createDao(ArrayDao.class, dataSource);
            final String[] row = dao.findPair();
            final List<String[]> rows = dao.listPairs();

            assertArrayEquals(new String[] { "a", "A" }, row);
            assertEquals(2, rows.size());
            assertArrayEquals(new String[] { "b", "B" }, rows.get(1));
        }

        @Test
        void arrayRowsUseTheRawClassOfAParameterizedComponent() {
            final MapArrayDao dao = JdbcUtil.createDao(MapArrayDao.class, dataSource);
            final Map<String, Object>[] pair = dao.findDetails();
            assertEquals(Map[].class, pair.getClass());
            assertEquals(Map.of("name", "a"), pair[0]);
            assertEquals(2, pair.length);
        }

        @Test
        void collectionRowsCanContainArraysOfAnInheritedMapType() {
            final MapArrayListDao dao = JdbcUtil.createDao(MapArrayListDao.class, dataSource);
            final List<Map<String, Object>[]> pairs = dao.listDetails();
            assertEquals(2, pairs.size());
            assertEquals(Map[].class, pairs.get(1).getClass());
            assertEquals(Map.of("name", "b"), pairs.get(1)[1]);
        }

        @Test
        void invalidBindings_areRejectedAtDaoCreationWithTheResolvedTypeInTheMessage() {
            final String linked = creationFailure(IllegalArgumentException.class, DefaultMapClassForLinkedMapDao.class);
            assertTrue(linked.contains("The mapClass: java.util.HashMap"), linked);
            assertTrue(linked.contains("is not assignable to the declared return type: java.util.LinkedHashMap"), linked);

            final String stringKey = creationFailure(IllegalArgumentException.class, StringKeyMapDao.class);
            assertTrue(stringKey.contains("annotated by @MappedByKey must be: Map<K, V>"), stringKey);
            assertTrue(stringKey.endsWith("It can't be: java.util.Map<java.lang.String, " + USER + ">"), stringKey);

            final String nestedValue = creationFailure(IllegalArgumentException.class, NestedStringValueDao.class);
            assertTrue(nestedValue.contains("annotated by @MappedByKey must be: Map<K, V>"), nestedValue);
            assertTrue(nestedValue.endsWith("It can't be: java.util.Map<java.lang.Long, java.lang.String>"), nestedValue);

            final String stringElement = creationFailure(IllegalArgumentException.class, StringElementListDao.class);
            assertTrue(stringElement.contains("annotated by @MergedById must be: Optional/List/Collection"), stringElement);
            assertTrue(stringElement.endsWith("It can't be: java.util.List<java.lang.String>"), stringElement);

            final String javaOptional = creationFailure(UnsupportedOperationException.class, JavaOptionalDao.class);
            assertTrue(javaOptional.contains("can't be: class java.util.Optional"), javaOptional);
            final String javaStream = creationFailure(UnsupportedOperationException.class, JavaStreamDao.class);
            assertTrue(javaStream.contains("can't be: interface java.util.stream.Stream"), javaStream);

            final String prefixed = creationFailure(IllegalArgumentException.class, StringElementPrefixDao.class);
            assertTrue(prefixed.contains("annotated by @PrefixFieldMapping must be"), prefixed);
            assertTrue(prefixed.endsWith("It can't be: java.util.List<java.lang.String>"), prefixed);

            final String insertReturn = creationFailure(UnsupportedOperationException.class, StringInsertReturnDao.class);
            assertTrue(insertReturn.contains("only can be: void/Void, the 'ID' type (or a supertype), or Optional<ID>"), insertReturn);
            assertTrue(insertReturn.endsWith("It can't be: class java.lang.String"), insertReturn);

            final String batchInsertReturn = creationFailure(UnsupportedOperationException.class, StringBatchInsertReturnDao.class);
            assertTrue(batchInsertReturn.contains("only can be: void/Void/List<ID>"), batchInsertReturn);
            assertTrue(batchInsertReturn.endsWith("It can't be: java.util.List<java.lang.String>"), batchInsertReturn);

            final String procedure = creationFailure(UnsupportedOperationException.class, StringOutParametersProcedureDao.class);
            assertTrue(procedure.contains("must be Jdbc.OutParamResult (or a supertype)"), procedure);
            assertTrue(procedure.endsWith("Tuple2<java.util.List<" + USER + ">, java.lang.String>"), procedure);

            final String cached = creationFailure(UnsupportedOperationException.class, CachedStreamDao.class);
            assertTrue(cached.endsWith("is not cacheable: com.landawn.abacus.util.stream.Stream<" + USER + ">"), cached);
        }

        @SuppressWarnings({ "rawtypes", "unchecked" })
        private String creationFailure(final Class<? extends RuntimeException> exceptionType, final Class<?> daoInterface) {
            final RuntimeException e = assertThrows(exceptionType, () -> JdbcUtil.createDao((Class) daoInterface, dataSource), daoInterface.getSimpleName());
            final String message = String.valueOf(e.getMessage());

            for (final String typeVariable : List.of("M", "L", "O", "V", "P", "R", "B", "K", "T", "C")) {
                assertFalse(message.endsWith("It can't be: " + typeVariable), message);
                assertFalse(message.endsWith("is not cacheable: " + typeVariable), message);
            }

            return message;
        }
    }

    // ---- @PrefixFieldMapping on Dataset methods ----

    public interface MalformedMappingDao extends UncheckedCrudDao<PfdOwner, Long, MalformedMappingDao> {
        @Query("SELECT id FROM pfd_owner")
        @PrefixFieldMapping("a=address, missing")
        @FetchColumnByEntityClass
        Dataset read();
    }

    public interface PfdOwnerDao extends UncheckedCrudDao<PfdOwner, Long, PfdOwnerDao> {
        @Query("SELECT id, name, '7' AS \"a.zip\" FROM pfd_owner")
        @PrefixFieldMapping("a=address")
        @FetchColumnByEntityClass
        Dataset rootEntry();

        @Query("SELECT id, name, '7' AS \"a.zip\" FROM pfd_owner")
        @FetchColumnByEntityClass
        Dataset noEntry();

        @Query("SELECT id, name, '9' AS \"a.city.code\" FROM pfd_owner")
        @PrefixFieldMapping("a=address")
        @FetchColumnByEntityClass
        Dataset rootEntryNestedPath();
    }

    public interface NestedLevelEntryDao extends UncheckedCrudDao<PfdOwner, Long, NestedLevelEntryDao> {
        @Query("SELECT id, name, '7' AS \"a.c.code\" FROM pfd_owner")
        @PrefixFieldMapping("a=address, c=city")
        @FetchColumnByEntityClass
        Dataset read();
    }

    @Table("pfd_owner")
    public static class PfdOwner {
        @Id
        private Long id;
        private String name;
        private PfdAddress address;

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

        public PfdAddress getAddress() {
            return address;
        }

        public void setAddress(final PfdAddress address) {
            this.address = address;
        }
    }

    public static class PfdAddress {
        private Integer zip;
        private PfdCity city;

        public Integer getZip() {
            return zip;
        }

        public void setZip(final Integer zip) {
            this.zip = zip;
        }

        public PfdCity getCity() {
            return city;
        }

        public void setCity(final PfdCity city) {
            this.city = city;
        }
    }

    public static class PfdCity {
        private Integer code;

        public Integer getCode() {
            return code;
        }

        public void setCode(final Integer code) {
            this.code = code;
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class PrefixFieldMappingDatasetTests {
        private final JdbcDataSource dataSource = new JdbcDataSource();
        private Connection keeper;

        @BeforeAll
        void createDatabase() throws SQLException {
            dataSource.setURL("jdbc:h2:mem:dao_impl_prefix_field_mapping_dataset_" + System.nanoTime());
            keeper = dataSource.getConnection();

            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE pfd_owner (id BIGINT PRIMARY KEY, name VARCHAR(64))");
                stmt.execute("INSERT INTO pfd_owner VALUES (1, 'a')");
            }
        }

        @AfterAll
        void closeDatabase() throws SQLException {
            if (keeper != null) {
                try (Statement stmt = keeper.createStatement()) {
                    stmt.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @Test
        void rootEntry_typesTheMappedColumn() {
            final PfdOwnerDao dao = JdbcUtil.createDao(PfdOwnerDao.class, dataSource);

            final Dataset mapped = dao.rootEntry();
            assertEquals(Integer.valueOf(7), mapped.moveToRow(0).get("a.zip"));
            assertEquals("a", mapped.moveToRow(0).get("NAME"));

            assertEquals("7", dao.noEntry().moveToRow(0).get("a.zip"));
        }

        @Test
        void rootEntry_typesANestedPathBelowThePrefix() {
            final Dataset mapped = JdbcUtil.createDao(PfdOwnerDao.class, dataSource).rootEntryNestedPath();

            assertEquals(Integer.valueOf(9), mapped.moveToRow(0).get("a.city.code"));
        }

        @Test
        void nestedLevelEntry_isRejectedAtDaoCreation() {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(NestedLevelEntryDao.class, dataSource));

            assertTrue(e.getMessage()
                    .startsWith("The field name of the entry: \"c=city\" configured by @PrefixFieldMapping on method: "
                            + NestedLevelEntryDao.class.getName().replace('$', '.') + ".read is not a property of class: "
                            + PfdOwner.class.getName().replace('$', '.') + ". It must name a direct property"),
                    e.getMessage());
        }

        @Test
        void missingEqualsSignIdentifiesTheMalformedEntryAndMethod() {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.createDao(MalformedMappingDao.class, dataSource));
            assertTrue(failure.getMessage().contains("Invalid @PrefixFieldMapping entry: \"missing\""), failure.getMessage());
            assertTrue(failure.getMessage().contains("MalformedMappingDao.read"), failure.getMessage());
        }
    }

    // ---- Uniqueness, camelCase boundaries, and @PrefixFieldMapping / @MappedByKey checks ----

    public static class ResBaseItem {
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

    public abstract static class ResAbstractBaseItem {
        @Id
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    @Table("res_item")
    public static class ResItem extends ResBaseItem {
        private String code;

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    public static class ResSubItem extends ResItem {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    @Table("res_item")
    public static class ResAbstractChildItem extends ResAbstractBaseItem {
    }

    public static class PrefixDog {
        private String name;
        private String bark;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getBark() {
            return bark;
        }

        public void setBark(final String bark) {
            this.bark = bark;
        }
    }

    interface VoidUniqueDao extends Dao<ResItem, VoidUniqueDao> {
        @Query("SELECT id FROM res_item")
        void findOnlyOneItem() throws SQLException;
    }

    interface PrefixBoundaryMethods {
        ResItem findOnlyOne();

        ResItem findOnlyOneUser();

        ResItem findOnlyOneish();

        ResItem queryForUnique();

        ResItem queryForUniqueItem();

        ResItem queryForUniqueish();
    }

    public interface PrefixNullableDao extends CrudDao<ResItem, Long, PrefixNullableDao> {
        @Query("SELECT id, name FROM res_item")
        @PrefixFieldMapping("c=code")
        u.Nullable<ResItem> read() throws SQLException;
    }

    public interface PrefixMapWithoutMappedByKeyDao extends CrudDao<ResItem, Long, PrefixMapWithoutMappedByKeyDao> {
        @Query("SELECT id, name FROM res_item")
        @PrefixFieldMapping("c=code")
        Map<ResItem, String> read() throws SQLException;
    }

    public interface PrefixQueryForSingleOptionalDao extends CrudDao<ResItem, Long, PrefixQueryForSingleOptionalDao> {
        @Query("SELECT id, name FROM res_item")
        @PrefixFieldMapping("c=code")
        u.Optional<ResItem> queryForSingleItem() throws SQLException;
    }

    public interface PrefixQueryForUniqueOptionalDao extends CrudDao<ResItem, Long, PrefixQueryForUniqueOptionalDao> {
        @Query("SELECT id, name FROM res_item")
        @PrefixFieldMapping("c=code")
        u.Optional<ResItem> queryForUniqueItem() throws SQLException;
    }

    public interface PrefixAbstractSupertypeDao extends CrudDao<ResAbstractChildItem, Long, PrefixAbstractSupertypeDao> {
        @Query("SELECT id FROM res_item")
        @PrefixFieldMapping("i=id")
        List<ResAbstractBaseItem> read() throws SQLException;
    }

    public interface PrefixSinglePrefixListDao extends CrudDao<ResItem, Long, PrefixSinglePrefixListDao> {
        @Query("SELECT id, name, code FROM res_item")
        @PrefixFieldMapping("c=code")
        List<ResItem> getItems() throws SQLException;
    }

    public interface PrefixFindFirstListDao extends CrudDao<ResItem, Long, PrefixFindFirstListDao> {
        @Query(value = "SELECT id, name, code FROM res_item", op = QueryOperation.findFirst)
        @PrefixFieldMapping("c=code")
        List<ResItem> fetchItems() throws SQLException;
    }

    public interface PrefixSubtypeAndConcreteSupertypeDao extends CrudDao<ResItem, Long, PrefixSubtypeAndConcreteSupertypeDao> {
        @Query("SELECT id, name, code FROM res_item")
        @PrefixFieldMapping("e=extra")
        List<ResSubItem> readSubtypes() throws SQLException;

        @Query("SELECT id, name FROM res_item")
        @PrefixFieldMapping("n=name")
        List<ResBaseItem> readSupertypes() throws SQLException;
    }

    public interface PrefixValidCollectionAndExplicitListDao extends CrudDao<ResItem, Long, PrefixValidCollectionAndExplicitListDao> {
        @Query("SELECT id, name, code FROM res_item")
        @PrefixFieldMapping("c=code")
        Set<ResItem> readSet() throws SQLException;

        @Query(value = "SELECT id, name, code FROM res_item", op = QueryOperation.list)
        @PrefixFieldMapping("c=code")
        List<ResItem> getItems() throws SQLException;
    }

    static final class PackagePrivateMap<K, V> extends HashMap<K, V> {
        private static final long serialVersionUID = 1L;
    }

    public static final class PrivateCtorMap<K, V> extends HashMap<K, V> {
        private static final long serialVersionUID = 1L;

        private PrivateCtorMap() {
        }
    }

    public interface PackagePrivateMapMappedByKeyDao extends CrudDao<ResItem, Long, PackagePrivateMapMappedByKeyDao> {
        @Query("SELECT id, name FROM res_item")
        @MappedByKey(value = "id", mapClass = PackagePrivateMap.class)
        Map<Long, ResItem> read() throws SQLException;
    }

    public interface PrivateCtorMapMappedByKeyDao extends CrudDao<ResItem, Long, PrivateCtorMapMappedByKeyDao> {
        @Query("SELECT id, name FROM res_item")
        @MappedByKey(value = "id", mapClass = PrivateCtorMap.class)
        Map<Long, ResItem> read() throws SQLException;
    }

    @Test
    void voidUniqueSelectStopsAfterTwoRows() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2.2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.execute()).thenReturn(true);
        when(ps.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, true, true, false);

        final VoidUniqueDao dao = JdbcUtil.createDao(VoidUniqueDao.class, ds);
        assertThrows(DuplicateResultException.class, dao::findOnlyOneItem);
        verify(rs, times(2)).next();
    }

    @Test
    void findFirstFindOnlyOneAndQueryForUniqueCheckCamelCaseBoundaries() throws Exception {
        final Method isFindFirst = DaoImpl.class.getDeclaredMethod("isFindFirst", Method.class, QueryOperation.class);
        final Method isFindOnlyOne = DaoImpl.class.getDeclaredMethod("isFindOnlyOne", Method.class, QueryOperation.class);
        final Method isQueryForUnique = DaoImpl.class.getDeclaredMethod("isQueryForUnique", Method.class, QueryOperation.class);
        isFindFirst.setAccessible(true);
        isFindOnlyOne.setAccessible(true);
        isQueryForUnique.setAccessible(true);

        assertTrue((Boolean) isFindOnlyOne.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOne"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isFindOnlyOne.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOneUser"), QueryOperation.DEFAULT));
        assertFalse((Boolean) isFindOnlyOne.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOneish"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isFindFirst.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOneish"), QueryOperation.DEFAULT));

        assertTrue((Boolean) isQueryForUnique.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUnique"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isQueryForUnique.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUniqueItem"), QueryOperation.DEFAULT));
        assertFalse((Boolean) isQueryForUnique.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUniqueish"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isFindFirst.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUniqueish"), QueryOperation.DEFAULT));
    }

    @Test
    void prefixFieldMappingIgnoredForPrefixResolvingToAProperty() {
        final com.landawn.abacus.parser.ParserUtil.BeanInfo info = com.landawn.abacus.parser.ParserUtil.getBeanInfo(PrefixDog.class);
        final Map<String, String> prefixMap = Map.of("bark", "name", "BARK", "name", "b_ark", "name", "nm", "name");

        assertEquals("bark.x", JdbcUtil.checkPrefix(info, "bark.x", prefixMap, List.of("bark.x")));
        assertEquals("BARK.x", JdbcUtil.checkPrefix(info, "BARK.x", prefixMap, List.of("BARK.x")));
        assertEquals("b_ark.x", JdbcUtil.checkPrefix(info, "b_ark.x", prefixMap, List.of("b_ark.x")));
        assertEquals("name.x", JdbcUtil.checkPrefix(info, "nm.x", prefixMap, List.of("nm.x")));
    }

    @Test
    void prefixFieldMapping_returnTypeValidationAndMappedByKeyPublicConstructorChecks() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2");

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixNullableDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixMapWithoutMappedByKeyDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixQueryForSingleOptionalDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixQueryForUniqueOptionalDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixAbstractSupertypeDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixSinglePrefixListDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixFindFirstListDao.class, ds));

        assertDoesNotThrow(() -> JdbcUtil.createDao(PrefixSubtypeAndConcreteSupertypeDao.class, ds));

        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:prefix_valid_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection keeper = h2.getConnection();
             Statement st = keeper.createStatement()) {
            st.execute("CREATE TABLE res_item (id BIGINT PRIMARY KEY, name VARCHAR(64), code VARCHAR(64))");
            st.execute("INSERT INTO res_item (id, name, code) VALUES (1, 'alpha', 'A1')");

            final PrefixValidCollectionAndExplicitListDao validCollectionDao = JdbcUtil.createDao(PrefixValidCollectionAndExplicitListDao.class, h2);
            final Set<ResItem> itemSet = validCollectionDao.readSet();
            assertEquals(1, itemSet.size());
            final ResItem setItem = itemSet.iterator().next();
            assertEquals("alpha", setItem.getName());
            assertEquals("A1", setItem.getCode());

            final List<ResItem> itemList = validCollectionDao.getItems();
            assertEquals(1, itemList.size());
            assertEquals("alpha", itemList.get(0).getName());
            assertEquals("A1", itemList.get(0).getCode());
        }

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PackagePrivateMapMappedByKeyDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrivateCtorMapMappedByKeyDao.class, ds));
    }

    // ---- Additional query dispatch, prefix/record/generic type & fetch configuration branches ----

    public record ItemRecord(long id, String name) {
    }

    public static class CyclicNode {
        @Id
        private long id;
        private String name;
        private CyclicNode parent;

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

        public CyclicNode getParent() {
            return parent;
        }

        public void setParent(final CyclicNode parent) {
            this.parent = parent;
        }
    }

    public interface PrefixOnNonBeanDatasetDao extends ReadOnlyDao<Object, PrefixOnNonBeanDatasetDao> {
        @PrefixFieldMapping("a=name")
        @Query("SELECT 1")
        Dataset queryDataset() throws SQLException;
    }

    public interface CyclicPrefixInvalidDao extends CrudDao<CyclicNode, Long, CyclicPrefixInvalidDao> {
        @MergedById
        @PrefixFieldMapping("p=nonExistentProp")
        @Query("SELECT id, name FROM cyclic_node")
        List<CyclicNode> listNodes() throws SQLException;
    }

    public interface RecordAndFetchConfigDao extends CrudDao<ResItem, Long, RecordAndFetchConfigDao> {
        @Query("SELECT id, name FROM res_item")
        List<ItemRecord> listRecords() throws SQLException;

        @Query("SELECT id, name FROM res_item")
        Dataset findOnlyOneAsDataset() throws SQLException;

        @Query("SELECT id, name FROM res_item")
        com.landawn.abacus.util.stream.Stream<ResItem> findOnlyOneAsStream();

        @Query("SELECT id, name FROM res_item")
        List<ResItem> findOnlyOneAsList() throws SQLException;

        @Query(value = "SELECT id, name FROM res_item", op = QueryOperation.list)
        List<ResItem> explicitList() throws SQLException;

        @Query(value = "SELECT id, name FROM res_item", op = QueryOperation.query)
        Dataset explicitQuery() throws SQLException;

        @Query("SELECT id, name FROM res_item")
        Dataset defaultDataset() throws SQLException;

        @Query("SELECT name FROM res_item WHERE id = 1")
        u.Optional<String> queryForSingleName() throws SQLException;

        @Query("SELECT name FROM res_item WHERE id = 1")
        u.Optional<String> queryForUniqueName() throws SQLException;

        @Query("SELECT id, name FROM res_item")
        ResItem defaultBeanRow() throws SQLException;
    }

    public interface GenericUnboundBaseDao<E, TD extends GenericUnboundBaseDao<E, TD>> extends Dao<E, TD> {
        default <X> X unboundReturnAndParam(final X input) {
            return input;
        }

        default int zeroArgBoundDaoMethod() {
            return 1;
        }
    }

    public interface ConcreteGenericUnboundDao extends GenericUnboundBaseDao<ResItem, ConcreteGenericUnboundDao> {
    }

    @SuppressWarnings("rawtypes")
    interface CallbackSignatureSamples {
        List<String> listWithBiExtractor(Jdbc.BiResultExtractor<List<String>> extractor);

        boolean existsWithBiExtractor(Jdbc.BiResultExtractor<Boolean> extractor);

        String queryForSingleTitle();

        String queryForUniqueTitle();

        List<String> rawExtractor(Jdbc.ResultExtractor extractor);

        List<String> wildcardExtractor(Jdbc.ResultExtractor<?> extractor);

        List<String> parameterizedExtractor(Jdbc.ResultExtractor<List<String>> extractor);

        Integer incompatibleExtractor(Jdbc.ResultExtractor<List<String>> extractor);

        String rowMapperMethod(Jdbc.RowMapper<String> mapper);
    }

    @Test
    void queryDispatchHelpers_andResultExtractorValidation_andPrefixCyclicAndFetchConfig() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2");

        // Defensive guard in checkPrefixFieldNames for null or non-bean targetClass (L2805-2806)
        final Method checkPrefix = DaoImpl.class.getDeclaredMethod("checkPrefixFieldNames", Map.class, Class.class, boolean.class, String.class);
        checkPrefix.setAccessible(true);
        assertDoesNotThrow(() -> checkPrefix.invoke(null, Map.of("a", "name"), null, false, "m"));
        assertDoesNotThrow(() -> checkPrefix.invoke(null, Map.of("a", "name"), Object.class, false, "m"));

        // Cyclic bean graph in isPropOfBean when property is missing (L2847)
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(CyclicPrefixInvalidDao.class, ds));

        // Record target class, fetchConfiguration branches, queryForSingle/Unique (L2888, L4424, L4431, L4433)
        assertDoesNotThrow(() -> JdbcUtil.createDao(RecordAndFetchConfigDao.class, ds));

        // Unbound method-level type variable in generic DAO (L2951, L3022, L3035)
        final ConcreteGenericUnboundDao genDao = JdbcUtil.createDao(ConcreteGenericUnboundDao.class, ds);
        assertEquals("hello", genDao.unboundReturnAndParam("hello"));
        assertEquals(1, genDao.zeroArgBoundDaoMethod());

        // Direct checks for BiResultExtractor in isListQuery / isExistsQuery, queryForSingle/Unique in isFindFirst (L1806, L1864, L1901)
        final Method isListQuery = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        isListQuery.setAccessible(true);
        assertFalse((Boolean) isListQuery.invoke(null, CallbackSignatureSamples.class.getMethod("listWithBiExtractor", Jdbc.BiResultExtractor.class), Map.of(),
                List.class, QueryOperation.DEFAULT, "m"));

        final Method isExistsQuery = DaoImpl.class.getDeclaredMethod("isExistsQuery", Method.class, Class.class, QueryOperation.class, String.class);
        isExistsQuery.setAccessible(true);
        assertFalse((Boolean) isExistsQuery.invoke(null, CallbackSignatureSamples.class.getMethod("existsWithBiExtractor", Jdbc.BiResultExtractor.class),
                boolean.class, QueryOperation.DEFAULT, "m"));

        final Method isFindFirst = DaoImpl.class.getDeclaredMethod("isFindFirst", Method.class, QueryOperation.class);
        isFindFirst.setAccessible(true);
        assertFalse((Boolean) isFindFirst.invoke(null, CallbackSignatureSamples.class.getMethod("queryForSingleTitle"), QueryOperation.DEFAULT));
        assertFalse((Boolean) isFindFirst.invoke(null, CallbackSignatureSamples.class.getMethod("queryForUniqueTitle"), QueryOperation.DEFAULT));

        // createQueryFunctionByMethod callback branches (L2340, L2506, L2509, L2512)
        final Method createQueryFn = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class,
                List.class, Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        createQueryFn.setAccessible(true);

        final Method rowMapperMethod = CallbackSignatureSamples.class.getMethod("rowMapperMethod", Jdbc.RowMapper.class);
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> createQueryFn.invoke(null, ResItem.class, rowMapperMethod, Map.of(), "id",
                List.of(), Map.of(), false, true, false, QueryOperation.DEFAULT, false, "m"));
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> createQueryFn.invoke(null, ResItem.class, rowMapperMethod, Map.of(), "",
                List.of("id"), Map.of(), false, true, false, QueryOperation.DEFAULT, false, "m"));
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> createQueryFn.invoke(null, ResItem.class, rowMapperMethod, Map.of(), "",
                List.of(), Map.of("a", "name"), false, true, false, QueryOperation.DEFAULT, false, "m"));

        org.junit.jupiter.api.Assertions
                .assertNotNull(createQueryFn.invoke(null, ResItem.class, CallbackSignatureSamples.class.getMethod("rawExtractor", Jdbc.ResultExtractor.class),
                        Map.of(), "", List.of(), Map.of(), false, true, false, QueryOperation.query, false, "m"));
        org.junit.jupiter.api.Assertions.assertNotNull(
                createQueryFn.invoke(null, ResItem.class, CallbackSignatureSamples.class.getMethod("wildcardExtractor", Jdbc.ResultExtractor.class), Map.of(),
                        "", List.of(), Map.of(), false, true, false, QueryOperation.query, false, "m"));
        org.junit.jupiter.api.Assertions.assertNotNull(
                createQueryFn.invoke(null, ResItem.class, CallbackSignatureSamples.class.getMethod("parameterizedExtractor", Jdbc.ResultExtractor.class),
                        Map.of(), "", List.of(), Map.of(), false, true, false, QueryOperation.query, false, "m"));
        final var incompat = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> createQueryFn.invoke(null, ResItem.class, CallbackSignatureSamples.class.getMethod("incompatibleExtractor", Jdbc.ResultExtractor.class),
                        Map.of(), "", List.of(), Map.of(), false, true, false, QueryOperation.query, false, "m"));
        assertInstanceOf(UnsupportedOperationException.class, incompat.getCause());

        // isConcretePrefixTargetBean (L8976)
        final Method isConcrete = DaoImpl.class.getDeclaredMethod("isConcretePrefixTargetBean", Class.class, Class.class);
        isConcrete.setAccessible(true);
        assertFalse((Boolean) isConcrete.invoke(null, List.class, ResItem.class));
        assertFalse((Boolean) isConcrete.invoke(null, CharSequence.class, ResItem.class));
        assertFalse((Boolean) isConcrete.invoke(null, Object.class, ResItem.class));
        assertTrue((Boolean) isConcrete.invoke(null, ResItem.class, ResItem.class));
    }
}
