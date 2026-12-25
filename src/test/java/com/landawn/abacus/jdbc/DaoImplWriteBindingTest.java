package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractCollection;
import java.util.AbstractList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.RecordDao;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.NonUpdateDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao;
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

    // ---- Delimited update targets ----

    @Test
    void aRepeatedDelimitedRawTargetIsRejected() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> dao.update(new CodeItem(1L, "a", "b"), List.of("\"Code\" = 'x'", "\"Code\" = 'y'")));
        assertTrue(failure.getMessage().contains("Duplicate write target"), failure.getMessage());
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void aDelimitedRawTargetMatchingADelimitedMappedColumnIsRejected() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> dao.update(new CodeItem(1L, "a", "b"), List.of("code", "\"Code\" = 'x'")));
        assertTrue(failure.getMessage().contains("Duplicate write target"), failure.getMessage());
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void delimitedTargetsThatDifferInCaseOrFromAnUnquotedColumnAreAccepted() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        dao.update(new CodeItem(1L, "a", "b"), List.of("\"Code\" = 'x'", "\"code\" = 'y'", "name", "\"Name\" = 'z'"));
        verify(connection).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"a=b\"", "`a=b`", "[a=b]", "\"a\"\"=b\"", "[a]]=b]", "`a``=b`" })
    void aRepeatedDelimitedTargetContainingAnEqualsSignIsRejected(final String column) throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);
        final UncheckedCodeItemDao unchecked = create(UncheckedCodeItemDao.class);
        final List<String> targets = List.of(column + " = 'x'", column + "= 'y'");
        final CodeItem item = new CodeItem(1L, "a", "b");

        for (final Executable call : List.<Executable> of(() -> dao.update(item, targets),
                () -> dao.batchUpdate(List.of(item, new CodeItem(2L, "c", "d")), targets), () -> unchecked.update(item, targets),
                () -> unchecked.batchUpdate(List.of(item), targets, 1))) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, call);
            assertTrue(failure.getMessage().contains("Duplicate write target '" + column + "'"), failure.getMessage());
        }
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void delimitedTargetsThatDifferOnlyAfterAnEqualsSignAreAccepted() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        dao.update(new CodeItem(1L, "a", "b"), List.of("\"a=b\" = 'x'", "\"a=c\" = 'y'", "[a=b] = 'z'"));
        verify(connection).prepareStatement(anyString());
    }

    public interface CodeItemDao extends CrudDao<CodeItem, Long, CodeItemDao> {
    }

    public interface UncheckedCodeItemDao extends UncheckedCrudDao<CodeItem, Long, UncheckedCodeItemDao> {
    }

    @Table("code_item")
    public static class CodeItem {
        @Id
        private Long id;
        @Column("\"Code\"")
        private String code;
        private String name;

        public CodeItem() {
        }

        CodeItem(final Long id, final String code, final String name) {
            this.id = id;
            this.code = code;
            this.name = name;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // ---- Batch insert collection view snapshots ----

    private static final String BATCH_VIEW_INSERT = "INSERT INTO batch_view (score) VALUES (:score)";

    public interface BatchViewScoreDao extends CrudDao<BatchViewScore, Long, BatchViewScoreDao> {
        @Query(value = BATCH_VIEW_INSERT, batch = true)
        List<Long> insertPending(Collection<BatchViewScore> rows) throws SQLException;
    }

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    public interface BatchViewIdGeneratingDao extends CrudDao<BatchViewScore, Long, BatchViewIdGeneratingDao> {
        @Override
        default Long generateId() {
            return 42L;
        }
    }

    @Data
    @Table("batch_view")
    public static class BatchViewScore {
        @Id
        private Long id;
        private int score;
    }

    @Nested
    class BatchInsertViewTests {
        @ParameterizedTest
        @ValueSource(strings = { "default", "columns", "sql", "annotated", "mixed", "listView" })
        void generatedKeysRetainInputOrderWhenRowsLeaveTheCollection(final String mode) throws SQLException {
            final JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:batch_view_" + System.nanoTime());

            try (Connection conn = db.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE batch_view (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, score INT)");
                final BatchViewScoreDao dao = JdbcUtil.createDao(BatchViewScoreDao.class, db);
                final List<BatchViewScore> scores = List.of(new BatchViewScore(), new BatchViewScore(), new BatchViewScore());
                scores.get(1).setScore(1);
                scores.get(2).setScore(2);
                if ("mixed".equals(mode)) {
                    scores.get(1).setId(900L);
                }

                final Collection<BatchViewScore> pending = "listView".equals(mode) ? pendingList(scores) : pending(scores);
                final List<Long> keys = switch (mode) {
                    case "columns" -> dao.batchInsert(pending, List.of("score"), 1);
                    case "sql" -> dao.batchInsert(BATCH_VIEW_INSERT, pending, 1);
                    case "annotated" -> dao.insertPending(pending);
                    default -> dao.batchInsert(pending, 1);
                };

                assertEquals("mixed".equals(mode) ? 1 : 0, pending.size());
                assertEquals(scores.stream().map(BatchViewScore::getId).toList(), keys);
                assertEquals(JdbcUtil.prepareQuery(conn, "SELECT id FROM batch_view ORDER BY score").list(Long.class), keys);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "default", "columns", "sql", "annotated", "mixed" })
        void generatedKeysMatchBoundRowsWhenIterationOrderVaries(final String mode) throws SQLException {
            final JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:batch_order_" + System.nanoTime());

            try (Connection conn = db.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE batch_view (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, score INT)");
                final BatchViewScoreDao dao = JdbcUtil.createDao(BatchViewScoreDao.class, db);
                final List<BatchViewScore> scores = List.of(new BatchViewScore(), new BatchViewScore(), new BatchViewScore(), new BatchViewScore(),
                        new BatchViewScore());
                for (int i = 0; i < scores.size(); i++) {
                    scores.get(i).setScore(i);
                }

                if ("mixed".equals(mode)) {
                    scores.get(1).setId(900L);
                }

                final var rows = new AbstractCollection<BatchViewScore>() {
                    private int traversals;

                    @Override
                    public Iterator<BatchViewScore> iterator() {
                        final int offset = traversals++;
                        return IntStream.range(0, size()).mapToObj(i -> scores.get((i + offset) % size())).iterator();
                    }

                    @Override
                    public int size() {
                        return scores.size();
                    }
                };

                final List<Long> keys = switch (mode) {
                    case "columns" -> dao.batchInsert(rows, List.of("score"), 2);
                    case "sql" -> dao.batchInsert(BATCH_VIEW_INSERT, rows, 2);
                    case "annotated" -> dao.insertPending(rows);
                    default -> dao.batchInsert(rows, 2);
                };

                assertEquals(1, rows.traversals);
                assertEquals(JdbcUtil.prepareQuery(conn, "SELECT id FROM batch_view ORDER BY score").list(Long.class),
                        scores.stream().map(BatchViewScore::getId).toList());
                assertEquals(scores.stream().map(BatchViewScore::getId).toList(), keys);
            }
        }

        @Test
        void unorderedBatchRejectsNullRowsBeforeInserting() throws SQLException {
            final JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:batch_invalid_" + System.nanoTime());

            try (Connection conn = db.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE batch_view (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, score INT)");
                final BatchViewScoreDao dao = JdbcUtil.createDao(BatchViewScoreDao.class, db);
                final Collection<BatchViewScore> rows = new LinkedHashSet<>();
                rows.add(new BatchViewScore());
                rows.add(null);

                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(rows, 1));
                assertThrows(IllegalArgumentException.class, () -> dao.insertPending(rows));
                assertEquals(0L, JdbcUtil.prepareQuery(conn, "SELECT COUNT(*) FROM batch_view").queryForLong().orElseThrow());
            }
        }

        @Test
        void applicationAssignedKeysMustNotRemoveRowsBeforeTheInsert() throws SQLException {
            final JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:batch_view_" + System.nanoTime());

            try (Connection conn = db.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE batch_view (id BIGINT PRIMARY KEY, score INT)");
                final BatchViewIdGeneratingDao dao = JdbcUtil.createDao(BatchViewIdGeneratingDao.class, db);
                final Collection<BatchViewScore> pending = pending(List.of(new BatchViewScore()));
                assertEquals(List.of(42L), dao.batchInsert(pending, 1));
                assertTrue(pending.isEmpty());
                assertEquals(42L, JdbcUtil.prepareQuery(conn, "SELECT id FROM batch_view").queryForLong().orElseThrow());
            }
        }

        private Collection<BatchViewScore> pending(final List<BatchViewScore> scores) {
            return new AbstractCollection<>() {
                @Override
                public Iterator<BatchViewScore> iterator() {
                    return scores.stream().filter(score -> score.getId() == null || score.getId() == 900L).iterator();
                }

                @Override
                public int size() {
                    return (int) scores.stream().filter(score -> score.getId() == null || score.getId() == 900L).count();
                }
            };
        }

        private List<BatchViewScore> pendingList(final List<BatchViewScore> scores) {
            final Collection<BatchViewScore> pending = pending(scores);
            return new AbstractList<>() {
                @Override
                public BatchViewScore get(final int index) {
                    return pending.stream().skip(index).findFirst().orElseThrow();
                }

                @Override
                public int size() {
                    return pending.size();
                }
            };
        }
    }

    // ---- Blank namedInsertSql rejection ----

    @Table("bn_item")
    public static class BnItem {
        @Id
        private long id;
        private String name;

        public BnItem() {
        }

        BnItem(final long id, final String name) {
            this.id = id;
            this.name = name;
        }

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

    public interface BnNonUpdateDao extends NonUpdateDao<BnItem, BnNonUpdateDao> {
    }

    public interface BnUncheckedNonUpdateDao extends UncheckedNonUpdateDao<BnItem, BnUncheckedNonUpdateDao> {
    }

    public interface BnNonUpdateCrudDao extends NonUpdateCrudDao<BnItem, Long, BnNonUpdateCrudDao> {
    }

    public interface BnUncheckedNonUpdateCrudDao extends UncheckedNonUpdateCrudDao<BnItem, Long, BnUncheckedNonUpdateCrudDao> {
    }

    public interface BnCrudDao extends CrudDao<BnItem, Long, BnCrudDao> {
    }

    public interface BnUncheckedCrudDao extends UncheckedCrudDao<BnItem, Long, BnUncheckedCrudDao> {
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class BlankNamedInsertSqlTests {
        private static final String INSERT_SQL = "INSERT INTO bn_item (id, name) VALUES (:id, :name)";
        private static final String UPDATE_SQL = "UPDATE bn_item SET name = :name WHERE id = :id";
        private static final String[] BLANKS = { " ", " \t\r\n " };

        private DataSource ds;

        @BeforeAll
        void initDb() throws SQLException {
            ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:dao_impl_blank_named_insert_sql;DB_CLOSE_DELAY=-1", "sa", "");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE bn_item (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            }
        }

        @AfterAll
        void closeDb() {
            ((com.zaxxer.hikari.HikariDataSource) ds).close();
        }

        @BeforeEach
        void cleanTable() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("TRUNCATE TABLE bn_item");
            }
        }

        private long count() throws SQLException {
            return JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM bn_item").queryForLong().orElseThrow();
        }

        @Test
        void nonUpdateDaoSaveRejectsBlankNamedInsertSql() throws SQLException {
            final BnNonUpdateDao dao = JdbcUtil.createDao(BnNonUpdateDao.class, ds);
            final BnUncheckedNonUpdateDao uncheckedDao = JdbcUtil.createDao(BnUncheckedNonUpdateDao.class, ds);
            final List<BnItem> items = List.of(new BnItem(1, "a"));

            for (final String blank : BLANKS) {
                assertThrows(IllegalArgumentException.class, () -> dao.save(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, items));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, items, 10));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, List.of()));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, null, 10));

                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.save(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchSave(blank, items));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchSave(blank, List.of(), 10));
            }

            for (final String missing : new String[] { null, "" }) {
                assertThrows(IllegalArgumentException.class, () -> dao.save(missing, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(missing, items));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(missing, List.of()));
            }

            assertThrows(UnsupportedOperationException.class, () -> dao.save(UPDATE_SQL, new BnItem(1, "a")));
            assertThrows(UnsupportedOperationException.class, () -> dao.batchSave(UPDATE_SQL, items));
            assertThrows(UnsupportedOperationException.class, () -> dao.batchSave(UPDATE_SQL, List.of()));
            assertEquals(0, count());

            dao.save(INSERT_SQL, new BnItem(1, "a"));
            dao.batchSave(INSERT_SQL, List.of(new BnItem(2, "b"), new BnItem(3, "c")));
            dao.batchSave(INSERT_SQL, List.of());
            uncheckedDao.batchSave("  " + INSERT_SQL + "  ", List.of(new BnItem(4, "d")));
            assertEquals(4, count());
        }

        @Test
        void nonUpdateCrudDaoInsertRejectsBlankNamedInsertSql() throws SQLException {
            final BnNonUpdateCrudDao dao = JdbcUtil.createDao(BnNonUpdateCrudDao.class, ds);
            final BnUncheckedNonUpdateCrudDao uncheckedDao = JdbcUtil.createDao(BnUncheckedNonUpdateCrudDao.class, ds);
            final List<BnItem> items = List.of(new BnItem(1, "a"));

            for (final String blank : BLANKS) {
                assertThrows(IllegalArgumentException.class, () -> dao.insert(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, items));
                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, items, 10));
                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, List.of()));
                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, null, 10));
                assertThrows(IllegalArgumentException.class, () -> dao.save(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, List.of()));

                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.insert(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchInsert(blank, items));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchInsert(blank, List.of(), 10));
            }

            for (final String missing : new String[] { null, "" }) {
                assertThrows(IllegalArgumentException.class, () -> dao.insert(missing, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(missing, List.of()));
            }

            assertThrows(IllegalArgumentException.class, () -> dao.insert(" ", null));

            assertThrows(UnsupportedOperationException.class, () -> dao.insert(UPDATE_SQL, new BnItem(1, "a")));
            assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(UPDATE_SQL, items));
            assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(UPDATE_SQL, List.of()));
            assertEquals(0, count());

            assertEquals(1L, dao.insert(INSERT_SQL, new BnItem(1, "a")));
            assertEquals(List.of(2L, 3L), dao.batchInsert(INSERT_SQL, List.of(new BnItem(2, "b"), new BnItem(3, "c"))));
            assertEquals(List.of(), dao.batchInsert(INSERT_SQL, List.of()));
            assertEquals(List.of(4L), uncheckedDao.batchInsert("  " + INSERT_SQL + "  ", List.of(new BnItem(4, "d"))));
            assertEquals(4, count());
        }

        @Test
        void ordinaryDaoRejectsBlankNamedInsertSql() throws SQLException {
            final BnCrudDao dao = JdbcUtil.createDao(BnCrudDao.class, ds);
            final BnUncheckedCrudDao uncheckedDao = JdbcUtil.createDao(BnUncheckedCrudDao.class, ds);
            final List<BnItem> items = List.of(new BnItem(1, "a"));

            for (final String blank : BLANKS) {
                assertThrows(IllegalArgumentException.class, () -> dao.insert(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, items));
                assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, List.of()));
                assertThrows(IllegalArgumentException.class, () -> dao.save(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, items));
                assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, List.of()));

                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.insert(blank, new BnItem(1, "a")));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchInsert(blank, List.of()));
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchSave(blank, List.of()));
            }

            assertEquals(0, count());

            assertEquals(1L, dao.insert(INSERT_SQL, new BnItem(1, "a")));
            dao.batchSave(INSERT_SQL, List.of(new BnItem(2, "b")));
            assertEquals(List.of(), uncheckedDao.batchInsert(INSERT_SQL, List.of()));
            assertEquals(2, count());
        }
    }

    // ---- Map update stream binding ----

    @Table("mu_payload")
    public static class MuPayload {
        @Id
        private long id;
        private Object payload;
        private Object notes;
        private String label;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }

        public Object getNotes() {
            return notes;
        }

        public void setNotes(final Object notes) {
            this.notes = notes;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public interface MuPayloadDao extends CrudDao<MuPayload, Long, MuPayloadDao> {
    }

    public interface UncheckedMuPayloadDao extends UncheckedCrudDao<MuPayload, Long, UncheckedMuPayloadDao> {
    }

    @Nested
    class MapUpdateStreamBindingTests {
        private JdbcDataSource ds;
        private final List<String> setters = new CopyOnWriteArrayList<>();

        @BeforeEach
        void setUp() throws SQLException {
            setters.clear();
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:map_update_stream_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE mu_payload (id BIGINT PRIMARY KEY, payload BLOB, notes CLOB, label VARCHAR(50))");
                st.execute("INSERT INTO mu_payload (id, payload, notes, label) VALUES (1, NULL, NULL, 'old')");
            }
        }

        @AfterEach
        void tearDown() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        private Map<String, Object> streamProps(final byte[] bytes, final String text, final String label) {
            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("payload", new ByteArrayInputStream(bytes));
            props.put("notes", new StringReader(text));
            props.put("label", label);
            return props;
        }

        private void assertBoundAsStreams() {
            assertTrue(setters.contains("setBinaryStream:1"), "InputStream bound as a stream: " + setters);
            assertTrue(setters.contains("setCharacterStream:2"), "Reader bound as a stream: " + setters);
            assertFalse(setters.contains("setObject:1") || setters.contains("setObject:2"), "not bound with setObject: " + setters);
            assertTrue(setters.contains("setString:3"), setters.toString());
        }

        private void assertRow(final byte[] bytes, final String text, final String label) throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT payload, notes, label FROM mu_payload WHERE id = 1")) {
                assertTrue(rs.next());
                assertArrayEquals(bytes, rs.getBytes(1));
                assertEquals(text, rs.getString(2));
                assertEquals(label, rs.getString(3));
            }
        }

        @Test
        void updateMapByCondition_bindsStreamsOfObjectTypedPropertiesAsStreams() throws SQLException {
            final MuPayloadDao dao = JdbcUtil.createDao(MuPayloadDao.class, recordingSettersDataSource());

            assertEquals(1, dao.update(streamProps(new byte[] { 1, 2, 3 }, "text-1", "l1"), Filters.eq("id", 1L)));

            assertBoundAsStreams();
            assertRow(new byte[] { 1, 2, 3 }, "text-1", "l1");
        }

        @Test
        void updateMapById_bindsStreamsOfObjectTypedPropertiesAsStreams() throws SQLException {
            final MuPayloadDao dao = JdbcUtil.createDao(MuPayloadDao.class, recordingSettersDataSource());

            assertEquals(1, dao.update(streamProps(new byte[] { 4, 5 }, "text-2", "l2"), 1L));

            assertBoundAsStreams();
            assertRow(new byte[] { 4, 5 }, "text-2", "l2");
        }

        @Test
        void uncheckedUpdateMap_bindsStreamsOfObjectTypedPropertiesAsStreams() throws SQLException {
            final UncheckedMuPayloadDao dao = JdbcUtil.createDao(UncheckedMuPayloadDao.class, recordingSettersDataSource());

            assertEquals(1, dao.update(streamProps(new byte[] { 6 }, "text-3", "l3"), Filters.eq("id", 1L)));
            assertBoundAsStreams();
            assertRow(new byte[] { 6 }, "text-3", "l3");

            setters.clear();
            assertEquals(1, dao.update(streamProps(new byte[] { 7, 8 }, "text-4", "l4"), 1L));
            assertBoundAsStreams();
            assertRow(new byte[] { 7, 8 }, "text-4", "l4");
        }

        @Test
        void updateMap_otherValuesOfObjectTypedPropertyKeepTheObjectBinding() throws SQLException {
            final MuPayloadDao dao = JdbcUtil.createDao(MuPayloadDao.class, recordingSettersDataSource());

            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("payload", new byte[] { 9, 9 });
            props.put("notes", "plain");
            props.put("label", "l5");

            assertEquals(1, dao.update(props, Filters.eq("id", 1L)));
            assertTrue(setters.contains("setObject:1") && setters.contains("setObject:2"), setters.toString());
            assertFalse(setters.contains("setBinaryStream:1") || setters.contains("setCharacterStream:2"), setters.toString());
            assertTrue(setters.contains("setString:3"), setters.toString());
            assertRow(new byte[] { 9, 9 }, "plain", "l5");

            setters.clear();
            props.put("payload", null);
            props.put("notes", null);
            assertEquals(1, dao.update(props, 1L));
            assertFalse(setters.contains("setBinaryStream:1") || setters.contains("setCharacterStream:2"), setters.toString());
            assertRow(null, null, "l5");
        }

        private DataSource recordingSettersDataSource() {
            final ClassLoader cl = getClass().getClassLoader();

            return (DataSource) Proxy.newProxyInstance(cl, new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
                final Object result = invokeUnwrapped(ds, dsMethod, dsArgs);

                if (!(result instanceof final Connection conn)) {
                    return result;
                }

                return Proxy.newProxyInstance(cl, new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                    final Object connResult = invokeUnwrapped(conn, connMethod, connArgs);

                    if (!(connResult instanceof final PreparedStatement stmt) || !connMethod.getName().equals("prepareStatement")) {
                        return connResult;
                    }

                    return Proxy.newProxyInstance(cl, new Class<?>[] { PreparedStatement.class }, (stProxy, stMethod, stArgs) -> {
                        if (stMethod.getName().startsWith("set") && stArgs != null && stArgs.length >= 2 && stArgs[0] instanceof Integer) {
                            setters.add(stMethod.getName() + ":" + stArgs[0]);
                        }

                        return invokeUnwrapped(stmt, stMethod, stArgs);
                    });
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
    }

    // ---- Map update write target validation ----

    @Table("mw_item")
    public static class MwItem {
        @Id
        private long id;
        private String firstName;
        @Transient
        private String scratch;
        @Column("lbl")
        private String label;
        @JoinedBy("id=itemId")
        private List<MwPart> parts;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }

        public String getScratch() {
            return scratch;
        }

        public void setScratch(final String scratch) {
            this.scratch = scratch;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }

        public List<MwPart> getParts() {
            return parts;
        }

        public void setParts(final List<MwPart> parts) {
            this.parts = parts;
        }
    }

    @Table("mw_part")
    public static class MwPart {
        @Id
        private long id;
        private long itemId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public long getItemId() {
            return itemId;
        }

        public void setItemId(final long itemId) {
            this.itemId = itemId;
        }
    }

    public interface MwItemDao extends CrudDao<MwItem, Long, MwItemDao> {
    }

    public interface UncheckedMwItemDao extends UncheckedCrudDao<MwItem, Long, UncheckedMwItemDao> {
    }

    @Nested
    @Tag("integration")
    class MapUpdateWriteTargetTests {
        private JdbcDataSource ds;

        @BeforeEach
        void setUp() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:map_update_write_target_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE mw_item (id BIGINT PRIMARY KEY, first_name VARCHAR(50), lbl VARCHAR(50), scratch VARCHAR(50),"
                        + " parts VARCHAR(50), extra_col VARCHAR(50))");
                st.execute("INSERT INTO mw_item (id, first_name, lbl, scratch, parts, extra_col) VALUES (1, 'f', 'l', 's', 'p', 'e')");
            }
        }

        @AfterEach
        void tearDown() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        private String column(final String name) throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT " + name + " FROM mw_item WHERE id = 1")) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }

        @Test
        void updateMap_rejectsTransientAndJoinedByProperties() throws SQLException {
            final MwItemDao dao = JdbcUtil.createDao(MwItemDao.class, ds);

            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), Filters.eq("id", 1L)));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), 1L));
            assertThrows(IllegalArgumentException.class, () -> dao.update("scratch", "x", Filters.eq("id", 1L)));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("parts", "x"), 1L));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("SCRATCH", "x"), 1L));

            assertEquals("s", column("scratch"));
            assertEquals("p", column("parts"));

            final MwItem item = dao.get(1L).orElseThrow();
            assertThrows(IllegalArgumentException.class, () -> dao.update(item, List.of("scratch")));
        }

        @Test
        void uncheckedUpdateMap_rejectsTransientProperty() throws SQLException {
            final UncheckedMwItemDao dao = JdbcUtil.createDao(UncheckedMwItemDao.class, ds);

            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), Filters.eq("id", 1L)));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), 1L));
            assertEquals("s", column("scratch"));
        }

        @Test
        void updateMap_stillWritesMappedPropertiesAndUnknownColumns() throws SQLException {
            final MwItemDao dao = JdbcUtil.createDao(MwItemDao.class, ds);

            assertEquals(1, dao.update(Map.of("firstName", "f2", "label", "l2"), 1L));
            assertEquals(1, dao.update(Map.of("extra_col", "e2"), Filters.eq("id", 1L)));

            assertEquals("f2", column("first_name"));
            assertEquals("l2", column("lbl"));
            assertEquals("e2", column("extra_col"));
        }
    }

    // ---- Object-typed stream property binding, write-target validation, and Void return type ----

    @Table("wb_payload")
    public static class PayloadEntity {
        @Id
        private long id;
        private Object payload;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }
    }

    public interface PayloadDao extends UncheckedCrudDao<PayloadEntity, Long, PayloadDao> {
    }

    @Table("wb_target_item")
    public static class WriteTargetItem {
        @Id
        private Long id;
        private String name;
        private String code;
        @ReadOnly
        private String note;
        @Transient
        private String transientNote;
        @JoinedBy("id=itemId")
        private List<String> children;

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

        public String getNote() {
            return note;
        }

        public void setNote(final String note) {
            this.note = note;
        }

        public String getTransientNote() {
            return transientNote;
        }

        public void setTransientNote(final String transientNote) {
            this.transientNote = transientNote;
        }

        public List<String> getChildren() {
            return children;
        }

        public void setChildren(final List<String> children) {
            this.children = children;
        }
    }

    @Table("wb_quoted_cols")
    public static class QuotedCaseEntity {
        @Id
        private Long id;
        @Column("\"Val\"")
        private String valUpper;
        @Column("\"val\"")
        private String valLower;
        private String note;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getValUpper() {
            return valUpper;
        }

        public void setValUpper(final String valUpper) {
            this.valUpper = valUpper;
        }

        public String getValLower() {
            return valLower;
        }

        public void setValLower(final String valLower) {
            this.valLower = valLower;
        }

        public String getNote() {
            return note;
        }

        public void setNote(final String note) {
            this.note = note;
        }
    }

    @Table("wb_no_id")
    public static class NoIdEntity {
        private String val;

        public String getVal() {
            return val;
        }

        public void setVal(final String val) {
            this.val = val;
        }
    }

    public interface WriteTargetItemDao extends CrudDao<WriteTargetItem, Long, WriteTargetItemDao> {
    }

    public interface QuotedCaseDao extends CrudDao<QuotedCaseEntity, Long, QuotedCaseDao> {
    }

    public interface NoIdVoidInsertDao extends Dao<NoIdEntity, NoIdVoidInsertDao> {
        @Query("INSERT INTO wb_no_id (val) VALUES (:val)")
        Void insertNoId(NoIdEntity entity) throws SQLException;
    }

    public interface GenericVoidBase<R> {
        @Query("UPDATE wb_target_item SET name = :name WHERE id = :id")
        R updateName(@Bind("name") String name, @Bind("id") long id) throws SQLException;
    }

    public interface VoidReturnDao extends CrudDao<WriteTargetItem, Long, VoidReturnDao>, GenericVoidBase<Void> {
        @Query("INSERT INTO wb_target_item (id, name, code) VALUES (:id, :name, :code)")
        Void insertOne(WriteTargetItem entity) throws SQLException;

        @Query(value = "INSERT INTO wb_target_item (id, name, code) VALUES (:id, :name, :code)", batch = true)
        Void insertBatch(List<WriteTargetItem> entities) throws SQLException;

        @Query(value = "{call do_work()}", procedure = true)
        Void runProcedure() throws SQLException;
    }

    @Nested
    @Tag("integration")
    class WriteTargetAndVoidReturnTests {
        private JdbcDataSource h2;
        private Connection keeper;

        @BeforeEach
        void setUp() throws SQLException {
            h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:wb_target_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = h2.getConnection();
            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE wb_payload (id BIGINT PRIMARY KEY, payload VARBINARY(64))");
                st.execute(
                        "CREATE TABLE wb_target_item (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64), code VARCHAR(64), note VARCHAR(64))");
                st.execute("CREATE TABLE wb_quoted_cols (id BIGINT PRIMARY KEY, \"Val\" VARCHAR(64), \"val\" VARCHAR(64), note VARCHAR(64))");
                st.execute("CREATE TABLE wb_no_id (val VARCHAR(64))");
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

        private DataSource recordingSettersDataSource(final List<String> setters) {
            return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
                final Object result = invokeUnwrapped(h2, dsMethod, dsArgs);
                if (!(result instanceof final Connection conn)) {
                    return result;
                }
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                    final Object connResult = invokeUnwrapped(conn, connMethod, connArgs);
                    if (!(connResult instanceof final PreparedStatement stmt) || !connMethod.getName().equals("prepareStatement")) {
                        return connResult;
                    }
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { PreparedStatement.class }, (stProxy, stMethod, stArgs) -> {
                        if (stMethod.getName().startsWith("set") && stArgs != null && stArgs.length >= 2 && stArgs[0] instanceof Integer) {
                            setters.add(stMethod.getName() + ":" + stArgs[0]);
                        }
                        return invokeUnwrapped(stmt, stMethod, stArgs);
                    });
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

        private WriteTargetItem item(final Long id, final String name, final String code) {
            final WriteTargetItem item = new WriteTargetItem();
            item.setId(id);
            item.setName(name);
            item.setCode(code);
            return item;
        }

        @Test
        void updateWithPropNamesBindsStreamOfObjectTypedPropertyAsStream() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO wb_payload (id, payload) VALUES (1, NULL)");
            }

            final List<String> setters = new CopyOnWriteArrayList<>();
            final PayloadDao dao = JdbcUtil.createDao(PayloadDao.class, recordingSettersDataSource(setters));

            final PayloadEntity entity = new PayloadEntity();
            entity.setId(1L);
            entity.setPayload(new ByteArrayInputStream(new byte[] { 1, 2, 3 }));

            assertEquals(1, dao.update(entity, List.of("payload"), Filters.eq("id", 1L)));
            assertTrue(setters.contains("setBinaryStream:1"), "bound as a stream: " + setters);
            assertFalse(setters.contains("setObject:1"), "not bound with setObject: " + setters);

            try (Statement st = keeper.createStatement();
                 ResultSet rs = st.executeQuery("SELECT payload FROM wb_payload WHERE id = 1")) {
                assertTrue(rs.next());
                assertArrayEquals(new byte[] { 1, 2, 3 }, rs.getBytes(1));
            }

            setters.clear();
            entity.setPayload(new byte[] { 4, 5 });
            assertEquals(1, dao.update(entity, List.of("payload"), Filters.eq("id", 1L)));
            assertFalse(setters.contains("setBinaryStream:1"), setters.toString());
        }

        @Test
        void writeTarget_rejectsTransientAndJoinedByAndAllowsMappedReadOnly() throws SQLException {
            final WriteTargetItemDao dao = JdbcUtil.createDao(WriteTargetItemDao.class, h2);
            final WriteTargetItem target = item(1L, "a", "A");

            assertThrows(IllegalArgumentException.class, () -> dao.insert(target, List.of("transientNote")));
            assertThrows(IllegalArgumentException.class, () -> dao.save(target, List.of("children")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(List.of(), List.of("transientNote")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(List.of(), List.of("children")));
            assertThrows(IllegalArgumentException.class, () -> dao.update(target, List.of("transientNote")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("children")));

            final WriteTargetItem withNote = item(null, "a", "A");
            withNote.setNote("explicit");
            final Long id = dao.insert(withNote, List.of("name", "note"));
            assertEquals("explicit", dao.get(id).get().getNote());

            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("code = 'x'", "CODE = 'y'")));

            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO wb_quoted_cols (id, \"Val\", \"val\", note) VALUES (1, 'U1', 'L1', 'init')");
            }
            final QuotedCaseDao quotedDao = JdbcUtil.createDao(QuotedCaseDao.class, h2);
            final QuotedCaseEntity qEntity = new QuotedCaseEntity();
            qEntity.setId(1L);
            qEntity.setValUpper("U2");
            qEntity.setValLower("L2");
            assertEquals(1, quotedDao.update(qEntity, List.of("valUpper", "valLower", "note = 'ok'")));
            try (Statement st = keeper.createStatement();
                 ResultSet rs = st.executeQuery("SELECT \"Val\", \"val\", note FROM wb_quoted_cols WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals("U2", rs.getString(1));
                assertEquals("L2", rs.getString(2));
                assertEquals("ok", rs.getString(3));
            }
            assertThrows(IllegalArgumentException.class, () -> quotedDao.update(qEntity, List.of("valUpper", "valUpper = 'dup'")));

            for (final String degenerate : List.of("=", " = ", "= 1", "a =", "   =   ")) {
                assertFalse(DaoImpl.isRawSetExpression(degenerate), degenerate);
            }
        }

        @Test
        void voidWrapperReturnType_supportedForCustomInsertBatchInsertUpdateAndProcedure() throws SQLException {
            final VoidReturnDao dao = JdbcUtil.createDao(VoidReturnDao.class, h2);

            assertNull(dao.insertOne(item(1L, "a", "A")));
            assertNull(dao.insertBatch(List.of(item(2L, "b", "B"), item(3L, "c", "C"))));
            assertNull(dao.insertBatch(List.of()));
            assertNull(dao.updateName("a2", 1L));
            assertEquals("a2", dao.get(1L).get().getName());
            assertEquals(3, dao.count(Filters.alwaysTrue()));

            final NoIdVoidInsertDao noIdDao = JdbcUtil.createDao(NoIdVoidInsertDao.class, h2);
            final NoIdEntity noIdEntity = new NoIdEntity();
            noIdEntity.setVal("saved-no-id");
            assertNull(noIdDao.insertNoId(noIdEntity));
            try (Statement st = keeper.createStatement();
                 ResultSet rs = st.executeQuery("SELECT val FROM wb_no_id")) {
                assertTrue(rs.next());
                assertEquals("saved-no-id", rs.getString(1));
            }

            final DataSource mockDs = mock(DataSource.class);
            final Connection mockConn = mock(Connection.class);
            final CallableStatement mockCs = mock(CallableStatement.class);
            when(mockDs.getConnection()).thenReturn(mockConn);
            when(mockConn.prepareCall(anyString())).thenReturn(mockCs);
            when(mockCs.getConnection()).thenReturn(mockConn);
            when(mockCs.executeUpdate()).thenReturn(1);
            final VoidReturnDao procDao = JdbcUtil.createDao(VoidReturnDao.class, mockDs);
            assertNull(procDao.runProcedure());
            verify(mockCs).executeUpdate();
        }
    }

    // ---- Routed update, QueryInfo.timeParametersFor, and custom write/procedure validation branch coverage ----

    private static final ThreadLocal<DataSource> WRITE_ROUTED_DS = new ThreadLocal<>();

    public interface RoutedUpdateRecordDao extends CrudDao<Record, Long, RoutedUpdateRecordDao> {
        @Override
        default DataSource dataSource() {
            return WRITE_ROUTED_DS.get();
        }
    }

    public record CompRecordId(long partA, String partB) {
    }

    @Table("wb_comp_rec")
    public static class CompRecordEntity {
        @Id
        private long partA;
        @Id
        private String partB;
        private String name;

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

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface CompRecordIdCrudDao extends CrudDao<CompRecordEntity, CompRecordId, CompRecordIdCrudDao> {
    }

    public interface TimeParamAndWriteVariantsDao extends CrudDao<Record, Long, TimeParamAndWriteVariantsDao> {
        @Query(value = "UPDATE coverage_record SET name = :name, last_editor = {frag} WHERE id = :id", injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        int updateWithNamedFragmentTime(@Bind("name") String name, @com.landawn.abacus.jdbc.annotation.SqlFragment("{frag}") String frag, @Bind("id") long id)
                throws SQLException;

        @Query(value = "UPDATE coverage_record SET name = :name, last_editor = :now WHERE id = :id {frag}", injectCurrentTimeParameters = true)
        int updateWithNonNamedFragmentTime(@Bind("name") String name, @Bind("id") long id,
                @com.landawn.abacus.jdbc.annotation.SqlFragment("{frag}") String frag) throws SQLException;

        @Query(value = "UPDATE coverage_record SET name = :name, last_editor = :now WHERE id = :id {frag}", batch = true, injectCurrentTimeParameters = true)
        int batchUpdateWithFragmentTime(List<Record> rows, @com.landawn.abacus.jdbc.annotation.SqlFragment("{frag}") String frag) throws SQLException;

        @Query(value = "UPDATE coverage_record SET name = ? WHERE id = ?", injectCurrentTimeParameters = true)
        int updatePositionalWithInjectTime(String name, long id) throws SQLException;

        @Query(value = "UPDATE coverage_record SET name = :name WHERE id = :id", op = QueryOperation.update)
        long updateLongWithExplicitUpdateOp(@Bind("name") String name, @Bind("id") long id) throws SQLException;

        @Query(value = "UPDATE coverage_record SET name = :name WHERE id = :id", op = QueryOperation.largeUpdate)
        long updateLongWithLargeUpdateOp(@Bind("name") String name, @Bind("id") long id) throws SQLException;

        @Query(value = "INSERT INTO coverage_record (name) VALUES (:name)", collectionAsSingleParameter = true)
        void insertSingleParamEntity(Record row) throws SQLException;

        @Query("INSERT INTO coverage_record (name) VALUES (:r)")
        void insertNamedBindEntity(@Bind("r") Record row) throws SQLException;

        @Query("INSERT INTO coverage_record (name, last_editor) VALUES (:a, :b)")
        void insertTwoNamedParams(@Bind("a") String a, @Bind("b") String b) throws SQLException;

        @Query(value = "{call proc_scalar(:flag)}", procedure = true)
        void callNamedProcedureWithScalarAccessor(java.util.concurrent.atomic.AtomicBoolean flag) throws SQLException;
    }

    public interface InvalidSingleParamBatchNonIntSecondArgDao extends CrudDao<Record, Long, InvalidSingleParamBatchNonIntSecondArgDao> {
        @Query(value = "UPDATE coverage_record SET name = ?", batch = true, collectionAsSingleParameter = true)
        int badBatch(List<String> names, String notBatchSize) throws SQLException;
    }

    public interface InvalidUpdateNonUpdateReturnDao extends CrudDao<Record, Long, InvalidUpdateNonUpdateReturnDao> {
        @Query("UPDATE coverage_record SET name = ? WHERE id = ?")
        String badUpdateReturn(String name, long id) throws SQLException;
    }

    public interface InvalidPositionalRecordProcDao extends CrudDao<Record, Long, InvalidPositionalRecordProcDao> {
        @Query(value = "{call proc_rec(?)}", procedure = true)
        void badPositionalRecord(CompRecordId rec) throws SQLException;
    }

    public interface InvalidNamedRecordProcDao extends CrudDao<Record, Long, InvalidNamedRecordProcDao> {
        @Query(value = "{call proc_rec(:partA, :partB)}", procedure = true)
        void badNamedRecord(CompRecordId rec) throws SQLException;
    }

    @Test
    void routedUpdate_discoversDialectAndPinsRouteForNamedUpdate() throws SQLException {
        final java.sql.DatabaseMetaData dbmd = mock(java.sql.DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn("H2");
        when(dbmd.getDatabaseProductVersion()).thenReturn("2");
        when(statement.executeUpdate()).thenReturn(1);

        WRITE_ROUTED_DS.set(source);
        try {
            final RoutedUpdateRecordDao dao = JdbcUtil.createDao(RoutedUpdateRecordDao.class, source);
            final Record entity = new Record();
            entity.setId(7L);
            entity.setName("routed");
            // Raw expression containing a literal triggers dialect discovery and pins route.value()
            assertEquals(1, dao.update(entity, List.of("name", "score = score + 1")));
            verify(statement).executeUpdate();
        } finally {
            WRITE_ROUTED_DS.remove();
        }
    }

    @Test
    void timeParametersFor_andWriteValidationVariants_coverAllBranches() throws SQLException {
        final CompRecordIdCrudDao recDao = JdbcUtil.createDao(CompRecordIdCrudDao.class, source);
        assertTrue(recDao != null);

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidSingleParamBatchNonIntSecondArgDao.class, source));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidUpdateNonUpdateReturnDao.class, source));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidPositionalRecordProcDao.class, source));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNamedRecordProcDao.class, source));

        when(statement.executeUpdate()).thenReturn(1);
        when(statement.executeLargeUpdate()).thenReturn(2L);
        when(statement.executeBatch()).thenReturn(new int[] { 1 });

        final TimeParamAndWriteVariantsDao dao = JdbcUtil.createDao(TimeParamAndWriteVariantsDao.class, source);
        assertEquals(1, dao.updateWithNamedFragmentTime("n1", ":sysTime", 1L));
        assertEquals(1, dao.updateWithNonNamedFragmentTime("n2", 2L, "AND 1 = 1"));
        final Record rec = new Record();
        rec.setId(3L);
        rec.setName("n3");
        assertEquals(1, dao.batchUpdateWithFragmentTime(List.of(rec), "AND 1 = 1"));
        assertEquals(1, dao.updatePositionalWithInjectTime("n4", 4L));
        assertEquals(1L, dao.updateLongWithExplicitUpdateOp("n5", 5L));
        assertEquals(2L, dao.updateLongWithLargeUpdateOp("n6", 6L));
    }
}
