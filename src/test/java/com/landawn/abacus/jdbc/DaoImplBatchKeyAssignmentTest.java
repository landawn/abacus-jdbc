package com.landawn.abacus.jdbc;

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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.util.ExceptionUtil;
import com.landawn.abacus.util.u;

class DaoImplBatchKeyAssignmentTest extends DaoImplAnnotatedQueryTestSupport {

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

    private static void insert(final PartDao dao, final List<Part> parts, final boolean annotated) throws SQLException {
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

    public interface PartDao extends CrudDao<Part, Long, PartDao> {
        @Query("INSERT INTO part (id, name) VALUES (?, ?)")
        <T> void addColumns(T[] columns) throws SQLException;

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
}
