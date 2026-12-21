package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.Throwables;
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
}
