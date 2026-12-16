package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.RecordDao;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.EntityId;

import lombok.Data;

class DaoImplWriteBindingTest extends DaoImplAnnotatedQueryTestSupport {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void update_selectingTheIdBindsItInBothSetAndWhere(final boolean batch) throws SQLException {
        final RecordDao dao = create(RecordDao.class);
        final Record entity = new Record();
        entity.setId(57L);
        entity.setName("updated");
        final List<String> fields = List.of("name", "id", "score = score + 1");
        when(statement.executeUpdate()).thenReturn(1);
        when(statement.executeBatch()).thenReturn(new int[] { 1 });

        assertEquals(1, batch ? dao.batchUpdate(List.of(entity), fields, 10) : dao.update(entity, fields));

        verify(statement).setString(1, "updated");
        verify(statement).setLong(2, 57L);
        verify(statement).setLong(3, 57L);
        verify(statement).close();
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void update_expressionAndDatabaseColumnLeaveOnlyValuesAndTheIdToBind(final boolean byId) throws SQLException {
        final RecordDao dao = create(RecordDao.class);
        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("name", "new name");
        changes.put("score", Filters.expr("score + 1"));
        changes.put("last_editor", "alice");
        when(statement.executeUpdate()).thenReturn(1);

        assertEquals(1, byId ? dao.update(changes, 25L) : dao.update(changes, Filters.eq("id", 25L)));

        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertEquals("UPDATE COVERAGE_RECORD SET NAME = ?, SCORE = SCORE + 1, LAST_EDITOR = ? WHERE ID = ?", sql.getValue().toUpperCase(Locale.ROOT));
        verify(statement).setString(1, "new name");
        verify(statement).setString(2, "alice");
        verify(statement).setLong(3, 25L);
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void update_compositeIdBindsInEntityOrderEvenWhenTheKeyOrderDiffers(final boolean useEntityId) throws SQLException {
        when(statement.executeUpdate()).thenReturn(1);
        final Map<String, Object> values = Map.of("description", "pencil");

        if (useEntityId) {
            final EntityId id = EntityId.of("lineNumber", 3, "orderNumber", 19L);
            assertEquals(1, create(EntityKeyDao.class).update(values, id));
        } else {
            assertEquals(1, create(RecordKeyDao.class).update(values, new Key(3, 19L)));
        }

        verify(statement).setString(1, "pencil");
        verify(statement).setLong(2, 19L);
        verify(statement).setInt(3, 3);
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void delete_compositeEntityBindsBothKeyColumnsAndOmitsDescription(final boolean batch) throws SQLException {
        final RecordKeyDao dao = create(RecordKeyDao.class);
        final Line line = new Line();
        line.setOrderNumber(32L);
        line.setLineNumber(7);
        line.setDescription("not a key");
        when(statement.executeUpdate()).thenReturn(1);
        when(statement.executeBatch()).thenReturn(new int[] { 1 });

        assertEquals(1, batch ? dao.batchDelete(List.of(line), 4) : dao.delete(line));
        verify(statement).setLong(1, 32L);
        verify(statement).setInt(2, 7);
        verify(statement, never()).setString(anyInt(), anyString());
        verify(statement).close();
    }

    @Test
    void deleteById_bindsEachRecordComponentByName() throws SQLException {
        final RecordKeyDao dao = create(RecordKeyDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        assertEquals(1, dao.deleteById(new Key(7, 32L)));

        verify(statement).setLong(1, 32L);
        verify(statement).setInt(2, 7);
        verify(connection).close();
    }

    @Test
    void deleteById_resolvesTheArrayComponentDeclaredByAnIntermediateDao() throws SQLException {
        final BinaryLineDao dao = create(BinaryLineDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        assertEquals(1, dao.deleteById(new Byte[] { 2, 3 }));

        verify(statement).setBytes(1, new byte[] { 2, 3 });
        verify(statement).close();
    }

    @Test
    void arrayIdsRequireAResolvedCompatibleComponentType() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> create(ArrayIdDao.class)).getMessage().contains("Failed to resolve"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> create(WrongArrayIdDao.class)).getMessage().contains("id property type"));
        verifyNoInteractions(statement);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void delete_entityOrConditionBindsOnlyTheIdentifier(final boolean byEntity) throws SQLException {
        final RecordDao dao = create(RecordDao.class);
        final Record entity = new Record();
        entity.setId(75L);
        entity.setName("ignored");
        when(statement.executeUpdate()).thenReturn(1);

        assertEquals(1, byEntity ? dao.delete(entity) : dao.delete(Filters.eq("id", 75L)));

        verify(statement).setLong(1, 75L);
        verify(statement).executeUpdate();
        verify(statement).close();
    }

    @Test
    void batchWrite_emptyInputsReturnZeroWithoutAcquiringAConnection() throws SQLException {
        final RecordDao dao = create(RecordDao.class);

        assertEquals(0, dao.batchUpdate(List.of(), 4));
        assertEquals(0, dao.batchUpdate(List.of(), List.of("name"), 4));
        assertEquals(0, dao.batchDelete(List.of(), 4));
        assertEquals(0, dao.batchDeleteByIds(List.of(), 4));

        verifyNoInteractions(source, statement);
    }

    @Test
    void write_aliasesCannotAssignTheSameTargetTwice() throws SQLException {
        final RecordDao dao = create(RecordDao.class);
        final Record entity = new Record();
        entity.setId(18L);

        final var duplicate = List.of("name", "NAME");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.insert(entity, duplicate)).getMessage().contains("Duplicate write target"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.update(entity, duplicate)).getMessage().contains("Duplicate write target"));
        final Map<String, Object> changes = Map.of("name", "one", "NAME", "two");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.update(changes, 18L)).getMessage().contains("Duplicate write target"));
        verifyNoInteractions(source, statement);
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"order\"", "[count]", "`rank`", "stats.total" })
    void batchUpdate_qualifiedAndDelimitedAssignmentsDoNotPreventCheckingMappedColumns(final String target) throws SQLException {
        final RecordDao dao = create(RecordDao.class);
        final List<String> changes = List.of(target + " = 1", "name", "NAME = 'value'");

        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), changes, 2));
        assertTrue(error.getMessage().contains("Duplicate write target"), error::getMessage);
        verifyNoInteractions(source, statement);
    }

    @Test
    void write_invalidColumnIsRejectedEvenWhenBatchIsEmpty() throws SQLException {
        final RecordDao dao = create(RecordDao.class);

        assertThrows(IllegalArgumentException.class, () -> dao.batchSave(List.of(), List.of("name", " "), 5));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(List.of(), List.of("notAField"), 5));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("name", "notAField"), 5));
        verifyNoInteractions(source, statement);
    }

    @Test
    void save_allDefaultCompositeComponentsAreOmitted() throws SQLException {
        final PlainLineDao dao = create(PlainLineDao.class);
        final Line line = new Line();
        line.setDescription("new");

        dao.save(line);

        verify(statement).setString(1, "new");
        verify(statement).executeUpdate();
        verify(statement).close();
    }

    @Data
    @Table("order_line")
    public static class Line {
        @Id
        private long orderNumber;
        @Id
        private int lineNumber;
        private String description;
    }

    public record Key(int lineNumber, long orderNumber) {
    }

    public interface RecordKeyDao extends CrudDao<Line, Key, RecordKeyDao> {
    }

    public interface EntityKeyDao extends CrudDao<Line, EntityId, EntityKeyDao> {
    }

    public interface PlainLineDao extends Dao<Line, PlainLineDao> {
    }

    @Data
    public static class BinaryLine {
        @Id
        private Byte[] id;
        private String description;
    }

    public interface ArrayIdDao<K> extends CrudDao<BinaryLine, K[], ArrayIdDao<K>> {
    }

    public interface BinaryLineDao extends ArrayIdDao<Byte> {
    }

    public interface WrongArrayIdDao extends ArrayIdDao<String> {
    }
}
