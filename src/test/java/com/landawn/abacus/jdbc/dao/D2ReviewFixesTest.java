package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import org.mockito.ArgumentMatchers;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.AbstractCollection;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u.Optional;

public class D2ReviewFixesTest extends TestBase {

    private static JdbcDataSource newH2DataSource(final String name) {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }

    // ==================== F018: ReadOnly*JoinEntityHelper on NonUpdate* and Dao ====================

    @Table(name = "d2_parent")
    public static class ParentEntity {
        @Id
        public Long id;
        public String name;
        @JoinedBy("id=parentId")
        public List<ChildEntity> children;

        public ParentEntity() {
        }

        public ParentEntity(final Long id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    @Table(name = "d2_child")
    public static class ChildEntity {
        @Id
        public Long id;
        public Long parentId;
        public String label;

        public ChildEntity() {
        }

        public ChildEntity(final Long id, final Long parentId, final String label) {
            this.id = id;
            this.parentId = parentId;
            this.label = label;
        }
    }

    public interface NonUpdateParentDao extends NonUpdateDao<ParentEntity, NonUpdateParentDao>, ReadOnlyJoinEntityHelper<ParentEntity, NonUpdateParentDao> {
    }

    public interface NonUpdateCrudParentDao
            extends NonUpdateCrudDao<ParentEntity, Long, NonUpdateCrudParentDao>, ReadOnlyCrudJoinEntityHelper<ParentEntity, Long, NonUpdateCrudParentDao> {
    }

    public interface UncheckedNonUpdateParentDao extends UncheckedNonUpdateDao<ParentEntity, UncheckedNonUpdateParentDao>,
            UncheckedReadOnlyJoinEntityHelper<ParentEntity, UncheckedNonUpdateParentDao> {
    }

    public interface UncheckedNonUpdateCrudParentDao extends UncheckedNonUpdateCrudDao<ParentEntity, Long, UncheckedNonUpdateCrudParentDao>,
            UncheckedReadOnlyCrudJoinEntityHelper<ParentEntity, Long, UncheckedNonUpdateCrudParentDao> {
    }

    public interface FullDaoReadOnlyJoin extends Dao<ParentEntity, FullDaoReadOnlyJoin>, ReadOnlyJoinEntityHelper<ParentEntity, FullDaoReadOnlyJoin> {
    }

    public interface InvalidNonUpdateWithCrudJoin
            extends NonUpdateDao<ParentEntity, InvalidNonUpdateWithCrudJoin>, ReadOnlyCrudJoinEntityHelper<ParentEntity, Long, InvalidNonUpdateWithCrudJoin> {
    }

    @Test
    public void testReadOnlyJoinEntityHelpers_AllowedOnNonUpdateAndFullDaos() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f018");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d2_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            stmt.execute("CREATE TABLE d2_child (id BIGINT PRIMARY KEY, parent_id BIGINT, label VARCHAR(64))");
            stmt.execute("INSERT INTO d2_child VALUES (10, 1, 'c1'), (11, 2, 'c2')");
        }

        final NonUpdateParentDao appendDao = JdbcUtil.createDao(NonUpdateParentDao.class, ds);
        final ParentEntity p1 = new ParentEntity(1L, "p1");
        appendDao.save(p1);
        appendDao.loadJoinEntities(p1, ChildEntity.class);
        assertEquals(1, p1.children.size());

        final NonUpdateCrudParentDao appendCrudDao = JdbcUtil.createDao(NonUpdateCrudParentDao.class, ds);
        final ParentEntity p2 = new ParentEntity(2L, "p2");
        appendCrudDao.insert(p2);
        final ParentEntity loaded2 = appendCrudDao.get(2L, ChildEntity.class).orElseThrow();
        assertEquals(1, loaded2.children.size());

        final UncheckedNonUpdateParentDao uncheckedAppend = JdbcUtil.createDao(UncheckedNonUpdateParentDao.class, ds);
        final ParentEntity p3 = new ParentEntity(3L, "p3");
        uncheckedAppend.save(p3);
        uncheckedAppend.loadJoinEntities(p3, ChildEntity.class);
        assertEquals(0, p3.children.size());

        final UncheckedNonUpdateCrudParentDao uncheckedAppendCrud = JdbcUtil.createDao(UncheckedNonUpdateCrudParentDao.class, ds);
        final ParentEntity loaded1 = uncheckedAppendCrud.get(1L, ChildEntity.class).orElseThrow();
        assertEquals(1, loaded1.children.size());

        final FullDaoReadOnlyJoin fullDao = JdbcUtil.createDao(FullDaoReadOnlyJoin.class, ds);
        final ParentEntity found = fullDao.findFirst(Filters.eq("id", 1L)).orElseThrow();
        fullDao.loadJoinEntities(found, ChildEntity.class);
        assertEquals(1, found.children.size());

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(InvalidNonUpdateWithCrudJoin.class, ds));
    }

    // ==================== F021: prepare* pre-validation before dataSource() ====================

    interface PlainCheckedDao extends Dao<ParentEntity, PlainCheckedDao> {
    }

    interface PlainUncheckedDao extends UncheckedDao<ParentEntity, PlainUncheckedDao> {
    }

    @Test
    public void testPrepareOverloadsValidateBeforeCallingDataSource() {
        final PlainCheckedDao dao = mock(PlainCheckedDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("dataSource() must not be invoked on invalid arguments");
        }).when(dao).dataSource();

        final ParsedSql parsed = ParsedSql.parse("SELECT 1");

        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery(""));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQueryForLargeResult((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQueryForLargeResult(""));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("   "));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery((ParsedSql) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQueryForLargeResult((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQueryForLargeResult("   "));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQueryForLargeResult((ParsedSql) null));

        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("", true));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", (int[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", new int[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", (String[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", new String[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("   ", true));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", (int[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", new int[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", (String[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", new String[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery((ParsedSql) null, true));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, (int[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, new int[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, (String[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, new String[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("   ", (c, s) -> null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareCallableQuery(""));

        final PlainUncheckedDao uDao = mock(PlainUncheckedDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("dataSource() must not be invoked on invalid arguments");
        }).when(uDao).dataSource();
        assertThrows(IllegalArgumentException.class, () -> uDao.prepareNamedQuery("   "));
        assertThrows(IllegalArgumentException.class, () -> uDao.prepareQuery("SELECT 1", new int[0]));
        assertThrows(IllegalArgumentException.class, () -> uDao.prepareNamedQuery("   ", (c, s) -> null));
    }

    // ==================== F024..F028: BatchUpsert fixes ====================

    public static class UpsertItem {
        @Id
        public Long id;
        public String code;
        public String name;

        public UpsertItem() {
        }

        public UpsertItem(final Long id, final String code, final String name) {
            this.id = id;
            this.code = code;
            this.name = name;
        }
    }

    public static class UpsertSubItem extends UpsertItem {
        private String extra;

        public UpsertSubItem() {
        }

        public UpsertSubItem(final Long id, final String code, final String name, final String extra) {
            super(id, code, name);
            this.extra = extra;
        }

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    public static class ReadOnlySubItem extends UpsertItem {
        public ReadOnlySubItem() {
        }

        public ReadOnlySubItem(final Long id, final String code, final String name) {
            super(id, code, name);
        }

        public String getComputed() {
            return code + ":" + name;
        }
    }

    interface UpsertItemDao extends CrudDao<UpsertItem, Long, UpsertItemDao> {
    }

    // F024: Oversized batch with non-colliding hints still triggers findOnlyOne verification.
    @Test
    @SuppressWarnings("deprecation")
    public void testBatchUpsert_OversizedBatchRejectsAmbiguousMatch() throws SQLException {
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(UpsertItem.class).when(dao).targetEntityClass();
        doReturn(null).when(dao).dataSource();

        final UpsertItem r1 = new UpsertItem(1L, "alpha", "old1");
        final UpsertItem r2 = new UpsertItem(2L, "beta", "old2");
        doReturn(List.of(r1, r2)).when(dao).list(any(Condition.class));
        doAnswer(inv -> {
            throw new DuplicateResultException("Ambiguous match");
        }).when(dao).findOnlyOne(any(Condition.class));

        final UpsertItem i1 = new UpsertItem(null, "alpha", "new1");
        final UpsertItem i2 = new UpsertItem(null, "beta", "new2");

        // Use single-item list via ValidatedBatchList? No, batchSize=1 gives 2 keys so use H2? Wait:
        // executeUpsert rejects null DataSource for >1 rows, so give a real H2 DataSource.
        final JdbcDataSource ds = newH2DataSource("f024");
        doReturn(ds).when(dao).dataSource();

        assertThrows(DuplicateResultException.class, () -> BatchUpsert.execute(dao, List.of(i1, i2), List.of("code"), 1));
        verify(dao, never()).batchUpdate(anyCollection(), anyInt());
        verify(dao, never()).batchInsert(anyCollection(), anyInt());
    }

    // F025: Merge happens before batchInsert so a merge error issues no DML.
    @Test
    @SuppressWarnings("deprecation")
    public void testBatchUpsert_MergeErrorFailsBeforeBatchInsert() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f025");
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(UpsertItem.class).when(dao).targetEntityClass();
        doReturn(ds).when(dao).dataSource();

        doReturn(List.of(new UpsertItem(1L, "existing", "old"))).when(dao).list(any(Condition.class));
        doReturn(false).when(dao).exists(any(Condition.class));
        doReturn(Optional.empty()).when(dao).findOnlyOne(any(Condition.class));

        final UpsertItem newItem = new UpsertItem(null, "new", "fresh");
        final UpsertSubItem badUpdate = new UpsertSubItem(null, "existing", "updated", "extraVal");

        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(dao, List.of(newItem, badUpdate), List.of("code"), 10));
        verify(dao, never()).batchInsert(anyCollection(), anyInt());
        verify(dao, never()).batchUpdate(anyCollection(), anyInt());
    }

    // F026: ValidatedBatchList stays unmodified on no-op bulk ops and failed bounds/null checks.
    @Test
    public void testValidatedBatchList_NoOpsAndFailedChecksKeepUnmodified() {
        final BatchUpsert.ValidatedBatchList<Integer> list = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(1, 2, 3));
        assertTrue(list.isUnmodified());
        assertFalse(list.addAll(1, List.of()));
        assertFalse(list.removeAll(List.of()));
        list.subList(1, 1).clear();
        assertThrows(IndexOutOfBoundsException.class, () -> list.set(99, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> list.add(99, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> list.remove(99));
        assertThrows(IndexOutOfBoundsException.class, () -> list.removeRange(2, 1));
        assertThrows(NullPointerException.class, () -> list.addAll(0, null));
        assertThrows(NullPointerException.class, () -> list.removeAll(null));
        assertThrows(NullPointerException.class, () -> list.retainAll(null));
        assertThrows(NullPointerException.class, () -> list.removeIf(null));
        assertTrue(list.isUnmodified());

        final BatchUpsert.ValidatedBatchList<Integer> empty = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of());
        assertFalse(empty.retainAll(List.of(1)));
        assertFalse(empty.removeIf(x -> true));
        assertTrue(empty.isUnmodified());
    }

    // F027: execute validates matchPropNames and batchSize before copying/iterating entities.
    @Test
    @SuppressWarnings("deprecation")
    public void testBatchUpsert_ValidatesBeforeIteratingEntities() {
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(UpsertItem.class).when(dao).targetEntityClass();

        final BatchUpsert.ValidatedBatchList<UpsertItem> validated = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(new UpsertItem(1L, "a", "x")));
        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(dao, validated, List.of("code"), 0));
        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(dao, validated, List.of(), 10));
        assertTrue(validated.isUnmodified());

        final Collection<UpsertItem> failOnIterate = new AbstractCollection<>() {
            @Override
            public Iterator<UpsertItem> iterator() {
                throw new AssertionError("iterator() must not be called");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(dao, failOnIterate, List.of("code"), 0));
    }

    // F028: Polymorphic rows recompute mergeIgnoredPropNames per runtime class.
    @Test
    @SuppressWarnings("deprecation")
    public void testBatchUpsert_PolymorphicRowsWithReadOnlyGetterMergeCleanly() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f028");
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(UpsertItem.class).when(dao).targetEntityClass();
        doReturn(ds).when(dao).dataSource();

        final UpsertItem existing1 = new UpsertItem(1L, "a", "old1");
        final ReadOnlySubItem existing2 = new ReadOnlySubItem(2L, "b", "old2");
        doReturn(List.of(existing1, existing2)).when(dao).list(any(Condition.class));
        doReturn(2).when(dao).batchUpdate(anyCollection(), anyInt());

        final List<UpsertItem> result = BatchUpsert.execute(dao, List.of(new UpsertItem(null, "a", "new1"), new ReadOnlySubItem(null, "b", "new2")),
                List.of("code"), 10);

        assertEquals(2, result.size());
        assertEquals("new1", existing1.name);
        assertEquals("new2", existing2.name);
    }

    // ==================== F032 & F033: ReadOps.paginate contravariance and eager dialect error ====================

    @Test
    public void testReadOpsPaginate_ContravariantSetterAndEagerDialectDetection() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f032");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d2_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            stmt.execute("INSERT INTO d2_parent VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        }
        final PlainCheckedDao dao = JdbcUtil.createDao(PlainCheckedDao.class, ds);

        final Jdbc.BiParametersSetter<PreparedQuery, Object> objectSetter = (q, prev) -> {
            final long cursor = prev instanceof final Dataset d ? d.<Number> get(d.size() - 1, 0).longValue() : 0L;
            q.setLong(1, cursor);
        };
        try (Stream<Dataset> s1 = dao.paginate(Filters.expr("id > ? ORDER BY id"), 2, objectSetter);
             Stream<Dataset> s2 = dao.paginate(List.of("id", "name"), Filters.expr("id > ? ORDER BY id"), 2, objectSetter)) {
            assertEquals(2, s1.toList().size());
            assertEquals(2, s2.toList().size());
        }

        final Jdbc.BiParametersSetter<PreparedQuery, Collection<String>> collectionSetter = (q, prev) -> q.setLong(1, prev == null ? 0L : 999L);
        try (Stream<List<String>> s3 = dao.paginate(Filters.expr("id > ? ORDER BY id"), 2, collectionSetter,
                Jdbc.ResultExtractor.toList(rs -> rs.getString("name")));
             Stream<List<String>> s4 = dao.paginate(Filters.expr("id > ? ORDER BY id"), 2, collectionSetter,
                     (rs, labels) -> rs.next() ? List.of(rs.getString(labels.get(1))) : List.of())) {
            assertEquals(1, s3.toList().size());
            assertEquals(1, s4.toList().size());
        }

        // F033: Eager dialect detection surfaces connection failure (CannotGetJdbcConnectionException with Spring on
        // classpath) and SQL metadata failure (UncheckedSQLException) before stream consumption.
        final DataSource failingDs = mock(DataSource.class);
        doAnswer(inv -> {
            throw new SQLException("boom");
        }).when(failingDs).getConnection();
        final PlainCheckedDao failingDao = JdbcUtil.createDao(PlainCheckedDao.class, failingDs);
        final Jdbc.BiParametersSetter<PreparedQuery, Dataset> noop = (q, prev) -> {
        };
        assertThrows(CannotGetJdbcConnectionException.class, () -> failingDao.paginate(Filters.expr("id > 0 // note\n ORDER BY id"), 10, noop));
        assertThrows(CannotGetJdbcConnectionException.class, () -> failingDao.paginate(List.of("id // note"), Filters.orderBy("id"), 10, noop));

        final DataSource badMetaDs = mock(DataSource.class);
        final Connection badMetaConn = mock(Connection.class);
        doReturn(badMetaConn).when(badMetaDs).getConnection();
        doAnswer(inv -> {
            throw new SQLException("meta-boom");
        }).when(badMetaConn).getMetaData();
        final PlainCheckedDao badMetaDao = JdbcUtil.createDao(PlainCheckedDao.class, badMetaDs);
        assertThrows(UncheckedSQLException.class, () -> badMetaDao.paginate(Filters.expr("id > 0 // note\n ORDER BY id"), 10, noop));
        assertThrows(UncheckedSQLException.class, () -> badMetaDao.paginate(List.of("id // note"), Filters.orderBy("id"), 10, noop));
    }

    // ==================== F035 & F057: rowIdKey == mappedIdKey cross-batch dedup ====================

    public static class CompositeKeyRow {
        @Id
        public String code;
        @Id
        public int line;
        public Blob payload;

        public CompositeKeyRow() {
        }

        public CompositeKeyRow(final String code, final int line, final Blob payload) {
            this.code = code;
            this.line = line;
            this.payload = payload;
        }
    }

    public static class StringBuilderIdRow {
        @Id
        public StringBuilder id;
        public String name;

        public StringBuilderIdRow() {
        }

        public StringBuilderIdRow(final StringBuilder id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    public static class AtomicIntIdRow {
        @Id
        public AtomicInteger id;
        public String name;
    }

    public static class AtomicLongIdRow {
        @Id
        public AtomicLong id;
        public String name;
    }

    public static class AtomicBoolIdRow {
        @Id
        public AtomicBoolean id;
        public String name;
    }

    public static class ByteArrayIdRow {
        @Id
        public byte[] id;
        public String name;
    }

    @Test
    public void testRowIdKeyMatchesMappedIdKeyForAllIdTypes() {
        final BeanInfo compInfo = ParserUtil.getBeanInfo(CompositeKeyRow.class);
        final PropInfo[] compProps = { compInfo.getPropInfo("code"), compInfo.getPropInfo("line") };
        final CompositeKeyRow compRow = new CompositeKeyRow("abc", 2, null);
        final Object rkComp = DaoUtil.rowIdKey(compRow, compProps);
        final Object mkComp = DaoUtil.mappedIdKey(new Object[] { "abc", 2 });
        assertEquals(rkComp, mkComp);
        assertEquals(rkComp.hashCode(), mkComp.hashCode());

        final BeanInfo sbInfo = ParserUtil.getBeanInfo(StringBuilderIdRow.class);
        final StringBuilderIdRow sbRow = new StringBuilderIdRow(new StringBuilder("abc"), "x");
        final Object rkSb = DaoUtil.rowIdKey(sbRow, new PropInfo[] { sbInfo.getPropInfo("id") });
        final Object mkSb = DaoUtil.mappedIdKey(new Object[] { "abc" });
        assertEquals(rkSb, mkSb);
        assertEquals(rkSb.hashCode(), mkSb.hashCode());

        final BeanInfo aiInfo = ParserUtil.getBeanInfo(AtomicIntIdRow.class);
        final AtomicIntIdRow aiRow = new AtomicIntIdRow();
        aiRow.id = new AtomicInteger(42);
        assertEquals(DaoUtil.rowIdKey(aiRow, new PropInfo[] { aiInfo.getPropInfo("id") }), DaoUtil.mappedIdKey(new Object[] { 42 }));

        final BeanInfo alInfo = ParserUtil.getBeanInfo(AtomicLongIdRow.class);
        final AtomicLongIdRow alRow = new AtomicLongIdRow();
        alRow.id = new AtomicLong(99L);
        assertEquals(DaoUtil.rowIdKey(alRow, new PropInfo[] { alInfo.getPropInfo("id") }), DaoUtil.mappedIdKey(new Object[] { 99L }));

        final BeanInfo abInfo = ParserUtil.getBeanInfo(AtomicBoolIdRow.class);
        final AtomicBoolIdRow abRow = new AtomicBoolIdRow();
        abRow.id = new AtomicBoolean(true);
        assertEquals(DaoUtil.rowIdKey(abRow, new PropInfo[] { abInfo.getPropInfo("id") }), DaoUtil.mappedIdKey(new Object[] { true }));

        final BeanInfo baInfo = ParserUtil.getBeanInfo(ByteArrayIdRow.class);
        final ByteArrayIdRow baRow = new ByteArrayIdRow();
        baRow.id = new byte[] { 1, 2, 3 };
        final Object rkBa = DaoUtil.rowIdKey(baRow, new PropInfo[] { baInfo.getPropInfo("id") });
        final Object mkBa = DaoUtil.mappedIdKey(new Object[] { new byte[] { 1, 2, 3 } });
        assertEquals(rkBa, mkBa);
        assertEquals(rkBa.hashCode(), mkBa.hashCode());
    }

    @Table(name = "d2_comp_blob")
    public static class CompBlobRow {
        @Id
        public String code;
        @Id
        public int line;
        public String name;
        public Blob payload;
    }

    public static class TogglePayloadHandler implements Jdbc.Handler<DaoBase<?, ?>> {
        static final AtomicInteger CALL = new AtomicInteger();

        @Override
        public void beforeInvoke(final DaoBase<?, ?> dao, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (signature._1.getName().equals("list") && args.length == 2) {
                args[0] = CALL.getAndIncrement() == 0 ? List.of("code", "line", "name") : List.of("code", "line", "name", "payload");
            }
        }
    }

    @Handler(impl = TogglePayloadHandler.class, filter = "list")
    public interface CompBlobDao extends CrudDao<CompBlobRow, EntityId, CompBlobDao> {
    }

    @Test
    void batchRefreshDeliversTheSameLiveBlobToBothOwnersOfOneKey() throws SQLException {
        final CompBlobDao dao = mock(CompBlobDao.class, CALLS_REAL_METHODS);
        doReturn(CompBlobRow.class).when(dao).targetEntityClass();
        final CompBlobRow loaded = new CompBlobRow();
        loaded.code = "A";
        loaded.line = 7;
        loaded.payload = mock(Blob.class);
        doReturn(List.of(loaded)).when(dao).list(anyCollection(), any(Condition.class));

        final CompBlobRow first = new CompBlobRow();
        final CompBlobRow second = new CompBlobRow();
        for (final CompBlobRow target : List.of(first, second)) {
            target.code = loaded.code;
            target.line = loaded.line;
        }

        assertEquals(2, dao.batchRefresh(List.of(first, second), List.of("payload"), 10));
        verify(dao).list(anyCollection(), any(Condition.class));
        assertSame(loaded.payload, first.payload);
        assertSame(loaded.payload, second.payload);
        verify(loaded.payload, never()).free();
    }

    @Test
    public void testBatchGet_CrossBatchDedupWhenHandlerTogglesBlobColumn() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f035");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d2_comp_blob (code VARCHAR_IGNORECASE(32), line INT, name VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO d2_comp_blob VALUES ('abc', 0, 'row1', X'010203')");
        }
        TogglePayloadHandler.CALL.set(0);
        final CompBlobDao dao = JdbcUtil.createDao(CompBlobDao.class, ds);
        final EntityId k1 = EntityId.of("code", "abc", "line", 0);
        final EntityId k2 = EntityId.of("code", "ABC", "line", 0);

        final List<CompBlobRow> rows = dao.batchGet(List.of(k1, k2), List.of("code", "line", "name"), 1);
        assertEquals(1, rows.size());
        assertEquals("abc", rows.getFirst().code);
    }

    // ==================== F036: ID-less initial selection still observes handler / override ====================

    public static class AddIdsHandler implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> dao, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (signature._1.getName().equals("list") && args.length == 2) {
                args[0] = List.of("code", "line", "name");
            }
        }
    }

    @Handler(impl = AddIdsHandler.class, filter = "list")
    public interface AddIdsDao extends CrudDao<CompBlobRow, EntityId, AddIdsDao> {
    }

    public interface DelegatingCompDao extends CrudDao<CompBlobRow, EntityId, DelegatingCompDao> {
        @Override
        default List<CompBlobRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            return list(cond);
        }
    }

    @Test
    public void testBatchGet_InitialSelectionWithoutIdsStillDeduplicates() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f036");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d2_comp_blob (code VARCHAR_IGNORECASE(32), line INT, name VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO d2_comp_blob VALUES ('abc', 0, 'row1', NULL)");
        }
        final EntityId k1 = EntityId.of("code", "abc", "line", 0);
        final EntityId k2 = EntityId.of("code", "ABC", "line", 0);

        final AddIdsDao addIdsDao = JdbcUtil.createDao(AddIdsDao.class, ds);
        assertEquals(1, addIdsDao.batchGet(List.of(k1, k2), List.of("name"), 1).size());

        final DelegatingCompDao delegatingDao = JdbcUtil.createDao(DelegatingCompDao.class, ds);
        assertEquals(1, delegatingDao.batchGet(List.of(k1, k2), List.of("name"), 1).size());
    }

    // ==================== F037: refresh & batchRefresh pass defensive selection copies ====================

    @Test
    @SuppressWarnings("deprecation")
    public void testRefreshAndBatchRefresh_DefensiveSelectionCopies() throws SQLException {
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(UpsertItem.class).when(dao).targetEntityClass();

        doAnswer(inv -> {
            final Collection<String> sel = inv.getArgument(1);
            sel.clear();
            return new UpsertItem(1L, "c1", "fresh");
        }).when(dao).getOrNull(any(Long.class), anyCollection());

        final UpsertItem target = new UpsertItem(1L, "oldCode", "oldName");
        assertTrue(dao.refresh(target, List.of("name")));
        assertEquals("fresh", target.name);
        assertEquals("oldCode", target.code);

        final List<List<String>> seen = new ArrayList<>();
        doAnswer(inv -> {
            final Collection<String> sel = inv.getArgument(0);
            seen.add(new ArrayList<>(sel));
            sel.clear();
            return List.of(new UpsertItem(1L, "c1", "r1"));
        }).when(dao).list(anyCollection(), any(Condition.class));

        final UpsertItem b1 = new UpsertItem(1L, "keep1", "old1");
        final UpsertItem b2 = new UpsertItem(2L, "keep2", "old2");
        assertEquals(1, dao.batchRefresh(List.of(b1, b2), List.of("id", "name"), 1));
        assertEquals(List.of(List.of("id", "name"), List.of("id", "name")), seen);
        assertEquals("r1", b1.name);
        assertEquals("keep1", b1.code);
    }

    // ==================== F038: batchRefresh(Collection[, int]) snapshots before targetEntityClass() ====================

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchRefresh_OneAndTwoArgSnapshotBeforeEntityClassCallback() throws SQLException {
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        final List<UpsertItem> live = new ArrayList<>(List.of(new UpsertItem(1L, "c1", "old")));
        doAnswer(inv -> {
            live.clear();
            return UpsertItem.class;
        }).when(dao).targetEntityClass();
        doReturn(List.of(new UpsertItem(1L, "c1", "fresh"))).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(1, dao.batchRefresh(live));
        live.add(new UpsertItem(1L, "c1", "old2"));
        assertEquals(1, dao.batchRefresh(live, 5));

        final AtomicInteger iterCount = new AtomicInteger();
        final Collection<UpsertItem> singleTraversal = new AbstractCollection<>() {
            @Override
            public Iterator<UpsertItem> iterator() {
                if (iterCount.incrementAndGet() > 1) {
                    throw new AssertionError("Should traverse entities only once");
                }
                return List.of(new UpsertItem(1L, "c1", "old")).iterator();
            }

            @Override
            public int size() {
                return 1;
            }
        };
        doReturn(UpsertItem.class).when(dao).targetEntityClass();
        assertEquals(1, dao.batchRefresh(singleTraversal, 5));
        assertEquals(1, iterCount.get());
    }

    // ==================== F039: batchGet and count snapshot ids before targetEntityClass() ====================

    @Test
    @SuppressWarnings("deprecation")
    public void testBatchGetAndCount_SnapshotIdsBeforeEntityClassCallback() throws SQLException {
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        final List<Long> liveIds = new ArrayList<>(List.of(1L, 2L));
        doAnswer(inv -> {
            liveIds.clear();
            return UpsertItem.class;
        }).when(dao).targetEntityClass();
        doReturn(List.of(new UpsertItem(1L, "a", "x"), new UpsertItem(2L, "b", "y"))).when(dao).list(anyCollection(), any(Condition.class));
        doReturn(2).when(dao).count(any(Condition.class));

        assertEquals(2, dao.batchGet(liveIds, List.of("id"), 10).size());

        liveIds.add(1L);
        liveIds.add(2L);
        assertEquals(2, dao.count(liveIds, 10));
    }

    // ==================== F040: single-batch DuplicateResultException and ID-less multi-batch handle leaks ====================

    @Table(name = "d2_blob_dup")
    public static class BlobDupRow {
        @Id
        public String id;
        public Blob payload;
    }

    public interface BlobDupDao extends CrudDao<BlobDupRow, String, BlobDupDao> {
    }

    @CacheResult(filter = "batchGet")
    public interface CachedBlobDao extends NonUpdateCrudDao<BlobDupRow, String, CachedBlobDao> {
    }

    public static class RejectDelivery implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> dao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (result != null) {
                if (result instanceof final List<?> rows) {
                    rows.clear(); // Failure cleanup must already have captured the original identities.
                }
                throw new IllegalStateException("Rejected " + signature._1.getName());
            }
        }
    }

    @Handler(impl = RejectDelivery.class, filter = { "list", "getOrNull", "queryForSingleNonNull", "queryForUniqueNonNull" })
    public interface RejectReadDao extends CrudDao<BlobDupRow, String, RejectReadDao> {
    }

    @Handler(impl = RejectDelivery.class, filter = "batchGet", externalCallsOnly = true)
    public interface RejectBatchDao extends CrudDao<BlobDupRow, String, RejectBatchDao> {
    }

    private static DataSource singleBlobSource(final List<AtomicInteger> frees) throws SQLException {
        final JdbcDataSource ds = newH2DataSource("blob_delivery");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d2_blob_dup (id VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO d2_blob_dup VALUES ('abc', X'010203')");
        }
        return trackBlobFrees(ds, frees);
    }

    @Test
    public void completedBatchesWithLocatorsBypassBothResultCaches() throws SQLException {
        final List<AtomicInteger> frees = new ArrayList<>();
        final DataSource ds = singleBlobSource(frees);
        final CachedBlobDao cached = JdbcUtil.createDao(CachedBlobDao.class, ds);
        final List<String> ids = List.of("abc");
        final Blob first = cached.batchGet(ids).getFirst().payload;
        first.free();
        final Blob second = cached.batchGet(ids).getFirst().payload;
        assertNotSame(first, second);
        second.free();

        final BlobDupDao scoped = JdbcUtil.createDao(BlobDupDao.class, ds);
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            final Blob a = scoped.batchGet(ids).getFirst().payload;
            a.free();
            final Blob b = scoped.batchGet(ids).getFirst().payload;
            assertNotSame(a, b);
            b.free();
        }
        assertEquals(List.of(1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());
    }

    @Test
    public void failedScalarDeliveryReleasesOnlyOwnedMappersAndClassReads() throws SQLException {
        final List<AtomicInteger> frees = new ArrayList<>();
        final RejectReadDao dao = JdbcUtil.createDao(RejectReadDao.class, singleBlobSource(frees));
        assertThrows(IllegalStateException.class, () -> dao.queryForSingleNonNull("payload", "abc", Jdbc.Columns.ColumnOne.GET_BLOB));
        assertThrows(IllegalStateException.class, () -> dao.queryForUniqueNonNull("payload", "abc", Jdbc.Columns.ColumnOne.GET_BLOB));
        assertThrows(IllegalStateException.class, () -> dao.queryForSingleNonNull("payload", Filters.eq("id", "abc"), Blob.class));
        assertThrows(IllegalStateException.class, () -> dao.queryForUniqueNonNull("payload", Filters.eq("id", "abc"), Blob.class));
        assertEquals(List.of(1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());

        final Blob loan = mock(Blob.class);
        assertThrows(IllegalStateException.class, () -> dao.queryForSingleNonNull("payload", "abc", rs -> loan));
        verify(loan, never()).free();
    }

    @Test
    public void failedInnerAndOuterBatchDeliveryReleaseMappedLocatorsOnce() throws SQLException {
        final List<AtomicInteger> frees = new ArrayList<>();
        final DataSource ds = singleBlobSource(frees);
        final RejectReadDao dao = JdbcUtil.createDao(RejectReadDao.class, ds);
        final BlobDupRow target = new BlobDupRow();
        target.id = "abc";
        assertThrows(IllegalStateException.class, () -> dao.batchGet(List.of("abc")));
        assertThrows(IllegalStateException.class, () -> dao.batchRefresh(List.of(target), List.of("payload"), 100));
        assertThrows(IllegalStateException.class, () -> dao.refresh(target, List.of("payload")));
        final RejectBatchDao outer = JdbcUtil.createDao(RejectBatchDao.class, ds);
        assertThrows(IllegalStateException.class, () -> outer.batchGet(List.of("abc")));
        assertEquals(List.of(1, 1, 1, 1), frees.stream().map(AtomicInteger::get).toList());
    }

    private static DataSource trackBlobFrees(final DataSource delegate, final List<AtomicInteger> freeCounts) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
            final Object result = invokeUnwrapping(delegate, method, args);
            if ("getConnection".equals(method.getName()) && result instanceof final Connection conn) {
                return wrapConnection(conn, freeCounts);
            }
            return result;
        });
    }

    private static Connection wrapConnection(final Connection delegate, final List<AtomicInteger> freeCounts) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
            final Object result = invokeUnwrapping(delegate, method, args);
            if (result instanceof final PreparedStatement ps) {
                return wrapPreparedStatement(ps, freeCounts);
            }
            return result;
        });
    }

    private static PreparedStatement wrapPreparedStatement(final PreparedStatement delegate, final List<AtomicInteger> freeCounts) {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    final Object result = invokeUnwrapping(delegate, method, args);
                    if (result instanceof final ResultSet rs) {
                        return wrapResultSet(rs, freeCounts);
                    }
                    return result;
                });
    }

    private static ResultSet wrapResultSet(final ResultSet delegate, final List<AtomicInteger> freeCounts) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
            final Object result = invokeUnwrapping(delegate, method, args);
            if (result instanceof final Blob blob) {
                final AtomicInteger frees = new AtomicInteger();
                freeCounts.add(frees);
                return wrapBlob(blob, frees);
            }
            return result;
        });
    }

    private static Blob wrapBlob(final Blob delegate, final AtomicInteger frees) {
        return (Blob) Proxy.newProxyInstance(Blob.class.getClassLoader(), new Class<?>[] { Blob.class }, (proxy, method, args) -> {
            if ("free".equals(method.getName()) && (args == null || args.length == 0)) {
                frees.incrementAndGet();
            }
            return invokeUnwrapping(delegate, method, args);
        });
    }

    private static Object invokeUnwrapping(final Object target, final Method method, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    @Test
    public void testBatchGet_FreesOwnedBlobsOnSingleBatchDuplicateAndIdLessMultiBatchFailure() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f040");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d2_blob_dup (id VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO d2_blob_dup VALUES ('abc', X'010203'), ('abc', X'040506')");
        }
        final List<AtomicInteger> singleBatchFrees = new ArrayList<>();
        final BlobDupDao dao = JdbcUtil.createDao(BlobDupDao.class, trackBlobFrees(ds, singleBatchFrees));

        // Single-batch DuplicateResultException must explicitly invoke Blob.free() on every fetched Blob.
        assertThrows(DuplicateResultException.class, () -> dao.batchGet(List.of("abc")));
        assertEquals(2, singleBatchFrees.size());
        for (final AtomicInteger frees : singleBatchFrees) {
            assertEquals(1, frees.get(), "Expected Blob.free() to be called explicitly on single-batch DuplicateResultException");
        }

        // Multi-batch ID-less selection failing on batch 2 must explicitly invoke Blob.free() on batch 1's and batch 2's Blobs.
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM d2_blob_dup");
            stmt.execute("INSERT INTO d2_blob_dup VALUES ('a', X'0102'), ('b', X'0304'), ('b', X'0506')");
        }
        final List<AtomicInteger> multiBatchFrees = new ArrayList<>();
        final DataSource trackedDs = trackBlobFrees(ds, multiBatchFrees);
        final BlobDupDao realDao = JdbcUtil.createDao(BlobDupDao.class, trackedDs);
        final BlobDupDao spyingDao = mock(BlobDupDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            final Collection<String> sel = inv.getArgument(0);
            final Condition cond = inv.getArgument(1);
            return realDao.list(sel, cond);
        }).when(spyingDao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));
        doReturn(BlobDupRow.class).when(spyingDao).targetEntityClass();
        doReturn(trackedDs).when(spyingDao).dataSource();

        assertThrows(DuplicateResultException.class, () -> spyingDao.batchGet(List.of("a", "b"), List.of("payload"), 1));
        assertEquals(3, multiBatchFrees.size());
        for (final AtomicInteger frees : multiBatchFrees) {
            assertEquals(1, frees.get(), "Expected Blob.free() to be called explicitly on multi-batch ID-less failure");
        }
    }

    // ==================== F041 & F042: refresh/batchRefresh probe projection & handle cleanup ====================

    public record ImmutableBlobRecord(@Id String id, Blob payload) {
    }

    public interface ImmutableBlobDao extends CrudDao<ImmutableBlobRecord, String, ImmutableBlobDao> {
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testRefreshImmutableRecordFreesBlobAndBatchRefreshFreesFailedBatchBlobs() throws SQLException {
        final JdbcDataSource ds = newH2DataSource("f041");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d2_blob_dup (id VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO d2_blob_dup VALUES ('a', X'0102'), ('b', X'0304'), ('b', X'0506')");
            stmt.execute("CREATE TABLE immutable_blob_record (id VARCHAR(32), payload BLOB)");
            stmt.execute("INSERT INTO immutable_blob_record VALUES ('r1', X'0A0B')");
        }

        // refresh on immutable record must explicitly invoke Blob.free() before throwing UnsupportedOperationException.
        final List<AtomicInteger> refreshFrees = new ArrayList<>();
        final ImmutableBlobDao realImm = JdbcUtil.createDao(ImmutableBlobDao.class, trackBlobFrees(ds, refreshFrees));
        final ImmutableBlobDao spyImm = mock(ImmutableBlobDao.class, CALLS_REAL_METHODS);
        doReturn(ImmutableBlobRecord.class).when(spyImm).targetEntityClass();
        doAnswer(inv -> realImm.getOrNull(inv.getArgument(0), inv.getArgument(1))).when(spyImm).getOrNull(any(String.class), anyCollection());

        assertThrows(UnsupportedOperationException.class, () -> spyImm.refresh(new ImmutableBlobRecord("r1", null)));
        assertEquals(1, refreshFrees.size());
        assertEquals(1, refreshFrees.getFirst().get(), "Expected Blob.free() to be called explicitly on immutable record refresh");

        // batchRefresh must explicitly invoke Blob.free() on batch 1's and batch 2's Blobs when batch 2 throws DuplicateResultException.
        final List<AtomicInteger> batchRefreshFrees = new ArrayList<>();
        final DataSource trackedDs = trackBlobFrees(ds, batchRefreshFrees);
        final BlobDupDao realDup = JdbcUtil.createDao(BlobDupDao.class, trackedDs);
        final BlobDupDao spyDup = mock(BlobDupDao.class, CALLS_REAL_METHODS);
        doReturn(BlobDupRow.class).when(spyDup).targetEntityClass();
        doReturn(trackedDs).when(spyDup).dataSource();
        doAnswer(inv -> {
            final Collection<String> sel = inv.getArgument(0);
            final Condition cond = inv.getArgument(1);
            return realDup.list(sel, cond);
        }).when(spyDup).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final BlobDupRow rA = new BlobDupRow();
        rA.id = "a";
        final BlobDupRow rB = new BlobDupRow();
        rB.id = "b";
        assertThrows(DuplicateResultException.class, () -> spyDup.batchRefresh(List.of(rA, rB), List.of("id", "payload"), 1));
        assertEquals(3, batchRefreshFrees.size());
        for (final AtomicInteger frees : batchRefreshFrees) {
            assertEquals(1, frees.get(), "Expected Blob.free() to be called explicitly on failed batchRefresh");
        }
    }

    // F042: verifyMissingKeys probe selects only ID columns.
    @Test
    @SuppressWarnings("deprecation")
    public void testBatchRefresh_VerifyMissingKeysProbesSelectOnlyIdColumns() throws SQLException {
        final UpsertItemDao dao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(UpsertItem.class).when(dao).targetEntityClass();
        doReturn(null).when(dao).dataSource();

        final List<List<String>> selections = new ArrayList<>();
        final AtomicInteger call = new AtomicInteger();
        doAnswer(inv -> {
            final List<String> sel = new ArrayList<>(inv.getArgument(0));
            selections.add(sel);
            if (call.getAndIncrement() == 0) {
                // Return a row whose key is outside the hint of id 1 and id 2 to force verifyAll.
                return List.of(new UpsertItem(99L, "other", "payload"));
            }
            return List.of();
        }).when(dao).list(anyCollection(), any(Condition.class));

        // Use String-keyed entity so checkAliases & checkMisses are both true.
        final CompBlobDao strDao = mock(CompBlobDao.class, CALLS_REAL_METHODS);
        doReturn(CompBlobRow.class).when(strDao).targetEntityClass();
        doReturn(null).when(strDao).dataSource();
        final List<List<String>> strSelections = new ArrayList<>();
        final AtomicInteger strCall = new AtomicInteger();
        doAnswer(inv -> {
            final List<String> sel = new ArrayList<>(inv.getArgument(0));
            strSelections.add(sel);
            if (strCall.getAndIncrement() == 0) {
                final CompBlobRow row = new CompBlobRow();
                row.code = "completely_different";
                row.line = 9;
                row.name = "x";
                return List.of(row);
            }
            return List.of();
        }).when(strDao).list(anyCollection(), any(Condition.class));

        final CompBlobRow a = new CompBlobRow();
        a.code = "a";
        a.line = 1;
        final CompBlobRow b = new CompBlobRow();
        b.code = "b";
        b.line = 2;
        final CompBlobRow c = new CompBlobRow();
        c.code = "c";
        c.line = 3;
        final CompBlobRow d = new CompBlobRow();
        d.code = "d";
        d.line = 4;
        // 4 IDs cause verifyMissingKeys to split and invoke the group probe (group.size() < ids.size()).
        strDao.batchRefresh(List.of(a, b, c, d), List.of("code", "line", "name"), 10);

        // At least one probe call should select only ID columns [code, line].
        assertTrue(strSelections.stream().anyMatch(sel -> sel.equals(List.of("code", "line"))), () -> "Expected ID-only probe in: " + strSelections);
    }

    // ==================== F043: JoinTasks inline interruption clearing ====================

    @Test
    public void testJoinTasks_InlineInterruptionDoesNotHijackEarlierBackgroundFailure() throws Exception {
        final FullJoinDao dao = mock(FullJoinDao.class);
        doReturn(newH2DataSource("f043")).when(dao).dataSource();
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            final CountDownLatch task0Started = new CountDownLatch(1);
            final CountDownLatch releaseTask0 = new CountDownLatch(1);
            final SQLException sqlFailure = new SQLException("bg-sql-fail");
            final UncheckedInterruptedException inlineInterrupt = new UncheckedInterruptedException(new InterruptedException("inline"));
            final AtomicInteger idx = new AtomicInteger();

            final Executor hybrid = cmd -> {
                if (idx.getAndIncrement() == 0) {
                    worker.execute(() -> {
                        task0Started.countDown();
                        try {
                            releaseTask0.await();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        cmd.run();
                    });
                } else {
                    try {
                        task0Started.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    cmd.run();
                    releaseTask0.countDown();
                }
            };

            try {
                final SQLException thrown = assertThrows(SQLException.class, () -> JoinTasks.load(dao, List.of("orders", "addresses"), hybrid, name -> {
                    if ("orders".equals(name)) {
                        throw sqlFailure;
                    }
                    Thread.currentThread().interrupt();
                    throw inlineInterrupt;
                }));
                assertSame(sqlFailure, thrown);
                assertEquals(1, thrown.getSuppressed().length);
                assertSame(inlineInterrupt, thrown.getSuppressed()[0]);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }

            // When task 0 succeeds, inline task's exact UncheckedInterruptedException is thrown with no suppressed wait interrupt.
            idx.set(0);
            final CountDownLatch t0Started2 = new CountDownLatch(1);
            final CountDownLatch releaseT0_2 = new CountDownLatch(1);
            final Executor hybrid2 = cmd -> {
                if (idx.getAndIncrement() == 0) {
                    worker.execute(() -> {
                        t0Started2.countDown();
                        try {
                            releaseT0_2.await();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        cmd.run();
                    });
                } else {
                    try {
                        t0Started2.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    cmd.run();
                    releaseT0_2.countDown();
                }
            };
            try {
                final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class,
                        () -> JoinTasks.load(dao, List.of("orders", "addresses"), hybrid2, name -> {
                            if ("addresses".equals(name)) {
                                Thread.currentThread().interrupt();
                                throw inlineInterrupt;
                            }
                        }));
                assertSame(inlineInterrupt, thrown);
                assertEquals(0, thrown.getSuppressed().length);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    // ==================== F044 & F046: JoinEntityDeleteOps ====================

    interface FullJoinDao extends Dao<ParentEntity, FullJoinDao>, JoinEntityHelper<ParentEntity, FullJoinDao> {
    }

    interface UncheckedFullJoinDao extends UncheckedDao<ParentEntity, UncheckedFullJoinDao>, UncheckedJoinEntityHelper<ParentEntity, UncheckedFullJoinDao> {
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testDeleteJoinEntities_NullFirstDataSourceInvokedOnlyOnce() {
        final JdbcDataSource realDs = newH2DataSource("f044");
        final FullJoinDao dao = mock(FullJoinDao.class, CALLS_REAL_METHODS);
        final AtomicInteger dsCalls = new AtomicInteger();
        doAnswer(inv -> dsCalls.getAndIncrement() == 0 ? null : realDs).when(dao).dataSource();
        doReturn(FullJoinDao.class).when(dao).targetDaoInterface();
        doReturn(ParentEntityWithTwoJoins.class).when(dao).targetEntityClass();
        doReturn("d2_parent").when(dao).targetTableName();

        final ParentEntityWithTwoJoins p = new ParentEntityWithTwoJoins(1L);
        final TwoJoinDao jDao = mock(TwoJoinDao.class, CALLS_REAL_METHODS);
        final AtomicInteger jDsCalls = new AtomicInteger();
        doAnswer(inv -> jDsCalls.getAndIncrement() == 0 ? null : realDs).when(jDao).dataSource();
        doReturn(TwoJoinDao.class).when(jDao).targetDaoInterface();
        doReturn(ParentEntityWithTwoJoins.class).when(jDao).targetEntityClass();
        doReturn("d2_parent").when(jDao).targetTableName();

        assertThrows(IllegalStateException.class, () -> jDao.deleteJoinEntities(p, List.of("children1", "children2"), Runnable::run));
        assertEquals(1, jDsCalls.get());

        jDsCalls.set(0);
        assertThrows(IllegalStateException.class, () -> jDao.deleteJoinEntities(List.of(p), List.of("children1", "children2"), Runnable::run));
        assertEquals(1, jDsCalls.get());
    }

    @Table(name = "d2_parent")
    public static class ParentEntityWithTwoJoins {
        @Id
        public Long id;
        @JoinedBy("id=parentId")
        public List<ChildEntity> children1;
        @JoinedBy("id=parentId")
        public List<ChildEntity> children2;

        public ParentEntityWithTwoJoins() {
        }

        public ParentEntityWithTwoJoins(final Long id) {
            this.id = id;
        }
    }

    interface TwoJoinDao extends Dao<ParentEntityWithTwoJoins, TwoJoinDao>, JoinEntityHelper<ParentEntityWithTwoJoins, TwoJoinDao> {
    }

    interface UncheckedTwoJoinDao
            extends UncheckedDao<ParentEntityWithTwoJoins, UncheckedTwoJoinDao>, UncheckedJoinEntityHelper<ParentEntityWithTwoJoins, UncheckedTwoJoinDao> {
    }

    // F046 & F050: Null entity with inParallel=true must not call executor().
    @Test
    @SuppressWarnings("deprecation")
    public void testInParallelNullEntityAndEmptyPropNamesDoNotInvokeExecutor() {
        final FullJoinDao dao = mock(FullJoinDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("executor() must not be called");
        }).when(dao).executor();

        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities((ParentEntity) null, List.of("children"), true));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities((ParentEntity) null, true));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities((ParentEntity) null, List.of("children"), true));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities((ParentEntity) null, true));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent((ParentEntity) null, List.of("children"), true));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent((ParentEntity) null, true));

        final UncheckedFullJoinDao uDao = mock(UncheckedFullJoinDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("executor() must not be called");
        }).when(uDao).executor();

        assertThrows(IllegalArgumentException.class, () -> uDao.deleteJoinEntities((ParentEntity) null, List.of("children"), true));
        assertThrows(IllegalArgumentException.class, () -> uDao.deleteAllJoinEntities((ParentEntity) null, true));
        assertThrows(IllegalArgumentException.class, () -> uDao.loadJoinEntities((ParentEntity) null, List.of("children"), true));
        assertThrows(IllegalArgumentException.class, () -> uDao.loadAllJoinEntities((ParentEntity) null, true));
        assertThrows(IllegalArgumentException.class, () -> uDao.loadJoinEntitiesIfAbsent((ParentEntity) null, List.of("children"), true));
        assertThrows(IllegalArgumentException.class, () -> uDao.loadAllJoinEntitiesIfAbsent((ParentEntity) null, true));

        // Collection inParallel=true with empty propNames must not copy entities via toArray() or invoke executor().
        final Collection<ParentEntity> noToArray = new ArrayList<>(List.of(new ParentEntity(1L, "p1"))) {
            @Override
            public Object[] toArray() {
                throw new AssertionError("toArray() must not be called");
            }
        };
        assertDoesNotThrow(() -> dao.loadJoinEntities(noToArray, List.of(), true));
        assertDoesNotThrow(() -> dao.loadJoinEntitiesIfAbsent(noToArray, List.of(), true));
        assertDoesNotThrow(() -> uDao.loadJoinEntities(noToArray, List.of(), true));
        assertDoesNotThrow(() -> uDao.loadJoinEntitiesIfAbsent(noToArray, List.of(), true));
    }

    // ==================== F047: CrudJoinEntityReadOps.batchGet checks capability on empty ids ====================

    interface OnlyCrudJoinHelper extends CrudJoinEntityHelper<ParentEntity, Long, FullCrudJoinDao> {
    }

    interface FullCrudJoinDao extends CrudDao<ParentEntity, Long, FullCrudJoinDao>, CrudJoinEntityHelper<ParentEntity, Long, FullCrudJoinDao> {
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testCrudJoinEntityReadOps_BatchGetChecksCrudReadOpsOnEmptyIds() {
        final OnlyCrudJoinHelper helper = mock(OnlyCrudJoinHelper.class, CALLS_REAL_METHODS);
        doReturn(OnlyCrudJoinHelper.class).when(helper).targetDaoInterface();
        doReturn(ParentEntity.class).when(helper).targetEntityClass();
        doReturn("d2_parent").when(helper).targetTableName();

        assertThrows(UnsupportedOperationException.class, () -> helper.batchGet(List.of(), ChildEntity.class));
        assertThrows(UnsupportedOperationException.class, () -> helper.batchGet(List.of(), null, List.of(ChildEntity.class)));
        assertThrows(UnsupportedOperationException.class, () -> helper.batchGet(List.of(), false));
    }

    // ==================== F051, F052, F053: JoinEntityReadOps snapshot & single-pass checks ====================

    @Test
    public void testSnapshotJoinEntityPropNames_ReusesDistinctSet() {
        final Collection<String> first = JoinEntityReadOps.snapshotJoinEntityPropNames(List.of("a", "b", "a"));
        assertTrue(first instanceof Set<?>);
        assertEquals(List.of("a", "b"), new ArrayList<>(first));
        assertSame(first, JoinEntityReadOps.snapshotJoinEntityPropNames(first));

        final Collection<Class<?>> classes = JoinEntityReadOps.distinctJoinEntityClasses(List.of(ChildEntity.class, ParentEntity.class, ChildEntity.class));
        assertTrue(classes instanceof Set<?>);
        assertEquals(2, classes.size());
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_SnapshotsPropNamesBeforeOwners() throws SQLException {
        final FullJoinDao dao = mock(FullJoinDao.class, CALLS_REAL_METHODS);
        final Collection<String> shrinkingNames = new ArrayList<>(List.of("children")) {
            @Override
            public Object[] toArray() {
                return new Object[0];
            }
        };
        final Collection<ParentEntity> failToArrayOwners = new ArrayList<>(List.of(new ParentEntity(1L, "p1"))) {
            @Override
            public Object[] toArray() {
                throw new AssertionError("owners.toArray() must not be called when names snapshot to empty");
            }
        };
        dao.loadJoinEntitiesIfAbsent(failToArrayOwners, shrinkingNames);
        dao.loadJoinEntitiesIfAbsent(failToArrayOwners, shrinkingNames, Runnable::run);
    }

    public static class CountingParent {
        @Id
        public Long id;
        @JoinedBy("id=parentId")
        private List<ChildEntity> children;
        int getCount;

        public CountingParent(final Long id, final List<ChildEntity> children) {
            this.id = id;
            this.children = children;
        }

        public List<ChildEntity> getChildren() {
            getCount++;
            return children;
        }

        public void setChildren(final List<ChildEntity> children) {
            this.children = children;
        }
    }

    interface CountingParentDao extends Dao<CountingParent, CountingParentDao>, JoinEntityHelper<CountingParent, CountingParentDao> {
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testCheckJoinEntityPropNamesIfAbsent_CallsTargetEntityClassOnceAndSkipsNonNullPrefix() {
        final CountingParentDao dao = mock(CountingParentDao.class, CALLS_REAL_METHODS);
        final AtomicInteger classCalls = new AtomicInteger();
        doAnswer(inv -> {
            classCalls.incrementAndGet();
            return CountingParent.class;
        }).when(dao).targetEntityClass();
        doReturn(CountingParentDao.class).when(dao).targetDaoInterface();
        doReturn("counting_parent").when(dao).targetTableName();

        final CountingParent loaded0 = new CountingParent(1L, List.of());
        final CountingParent loaded1 = new CountingParent(2L, List.of());
        final CountingParent missing = new CountingParent(3L, null);
        final int[] listReads = new int[3];
        final List<CountingParent> owners = new AbstractList<>() {
            private final List<CountingParent> delegate = List.of(loaded0, loaded1, missing);

            @Override
            public CountingParent get(final int index) {
                listReads[index]++;
                return delegate.get(index);
            }

            @Override
            public int size() {
                return delegate.size();
            }
        };
        final List<String> absent = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(dao, owners, List.of("children"));
        assertEquals(List.of("children"), absent);
        assertEquals(1, classCalls.get());
        // Each leading non-null owner is visited only twice (null-check + absent scan), not re-scanned during join-key validation.
        assertEquals(2, listReads[0]);
        assertEquals(2, listReads[1]);
    }

    // ==================== F058..F066: DaoUtil fixes ====================

    public static class CustomScalarType extends AbstractType<Object> {
        public CustomScalarType() {
            super(Object.class.getName());
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public Object get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getObject(columnIndex);
        }

        @Override
        public Object get(final ResultSet rs, final String columnLabel) throws SQLException {
            return rs.getObject(columnLabel);
        }

        @Override
        public void set(final PreparedStatement stmt, final int parameterIndex, final Object x) throws SQLException {
            stmt.setObject(parameterIndex, x);
        }

        @Override
        public String stringOf(final Object x) {
            return x == null ? null : x.toString();
        }

        @Override
        public Object valueOf(final String str) {
            return str;
        }
    }

    public static class CustomTypedKeysBean {
        @Type(clazz = CustomScalarType.class)
        public int customInt;
        public int plainInt;
        @Type(clazz = CustomScalarType.class)
        public Long customLong;
        public Long plainLong;
        @Type(clazz = CustomScalarType.class)
        public UUID customUuid;
        public UUID plainUuid;
        @Type(clazz = CustomScalarType.class)
        public LocalDate customDate;
        public LocalDate plainDate;
        @Type(clazz = CustomScalarType.class)
        public BigDecimal customDecimal;
        public BigDecimal plainDecimal;
    }

    // F058: Custom @Type on exact/hint-covered scalar types returns true.
    @Test
    public void testMayHaveKeyAliasesForAndMayMatchOutsideHintFor_RespectsCustomType() {
        final BeanInfo info = ParserUtil.getBeanInfo(CustomTypedKeysBean.class);
        for (final String custom : List.of("customInt", "customLong", "customUuid", "customDate", "customDecimal")) {
            assertTrue(DaoUtil.mayHaveKeyAliasesFor(info.getPropInfo(custom)), custom);
            assertTrue(DaoUtil.mayMatchOutsideHintFor(info.getPropInfo(custom)), custom);
        }
        for (final String plain : List.of("plainInt", "plainLong", "plainUuid", "plainDate")) {
            assertFalse(DaoUtil.mayHaveKeyAliasesFor(info.getPropInfo(plain)), plain);
            assertFalse(DaoUtil.mayMatchOutsideHintFor(info.getPropInfo(plain)), plain);
        }
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(info.getPropInfo("plainDecimal")));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(info.getPropInfo("plainDecimal")));
    }

    // F059: isReadingJoinParent(null) returns false.
    @Test
    public void testIsReadingJoinParent_NullReturnsFalse() {
        assertFalse(DaoUtil.isReadingJoinParent(null));
    }

    // F060: hasApplicationListOverride detects @Query list override on sibling mixin interface.
    interface CustomListMixin<T> {
        @Query("SELECT name FROM d2_parent")
        List<T> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface MixedOverrideDao extends CrudDao<ParentEntity, Long, MixedOverrideDao>, CustomListMixin<ParentEntity> {
    }

    @Test
    public void testHasApplicationListOverride_DetectsMixinQueryOverride() {
        final MixedOverrideDao dao = mock(MixedOverrideDao.class);
        assertTrue(DaoUtil.hasApplicationListOverride(dao));
    }

    // F062: matchHintForBatch recognizes StringBuilder and StringBuffer keys.
    @Test
    public void testMatchHintForBatch_HandlesStringBuilderAndStringBuffer() {
        final var hint = DaoUtil.matchHintForBatch(List.of(new StringBuilder("ü"), new StringBuilder("y")), false);
        assertEquals(hint.apply(new StringBuilder("ü")), hint.apply(new StringBuilder("y")));

        final var bufHint = DaoUtil.matchHintForBatch(List.of(List.of(new StringBuffer("å")), List.of(new StringBuffer("aa"))), true);
        assertEquals(bufHint.apply(new StringBuffer("å")), bufHint.apply(new StringBuffer("aa")));
    }

    // F064: isJoinEntityHelperDeclaringClass includes all ReadOnly*JoinEntityHelper interfaces.
    @Test
    public void testIsJoinEntityHelperDeclaringClass_IncludesReadOnlyHelpers() {
        assertTrue(DaoUtil.isJoinEntityHelperDeclaringClass(ReadOnlyJoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityHelperDeclaringClass(UncheckedReadOnlyJoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityHelperDeclaringClass(ReadOnlyCrudJoinEntityHelper.class));
        assertTrue(DaoUtil.isJoinEntityHelperDeclaringClass(UncheckedReadOnlyCrudJoinEntityHelper.class));
    }

    // F065: withJoinDeleteObserver validates non-null arguments.
    @Test
    public void testWithJoinDeleteObserver_RejectsNullArguments() {
        final PlainCheckedDao dao = mock(PlainCheckedDao.class);
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withJoinDeleteObserver(null, (n, c, ds) -> {
        }, () -> 1));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withJoinDeleteObserver(dao, null, () -> 1));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withJoinDeleteObserver(dao, (n, c, ds) -> {
        }, null));
    }

    // F066: typedAllEqual deduplicates alternate spellings even when resolvedPropNames is null.
    public static class CountingGetterRow {
        int codeReads;
        private String value = "abc";

        public String getCode() {
            codeReads++;
            return value;
        }

        public void setCode(final String code) {
            this.value = code;
        }
    }

    @Test
    public void testTypedAllEqual_DeduplicatesAlternateSpellings() {
        final CountingGetterRow row = new CountingGetterRow();
        final Condition cond = DaoUtil.typedAllEqual(row, List.of("CODE", "code"), CountingGetterRow.class);
        assertEquals(1, row.codeReads);
        assertEquals(1, cond.parameters().size());
    }
}
